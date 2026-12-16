package ecu.shared

import domain.model.plsol.Plsol
import domain.model.rlsol.Rlsol
import domain.model.simulator.PidSimulator
import ecu.api.EcuPhysicsModel

/**
 * Reusable Bosch Motronic / ME7 / MED9 / MED17 control-law building blocks shared by
 * physically isolated `:ecu-*` modules without introducing cross-ECU dependencies.
 */
object BoschPidLaws {

    /** Audi B5 S4 01E 6-speed manual ratios (`[default, 1st..6th]`). */
    val B5_S4_01E_GEAR_RATIOS: DoubleArray = doubleArrayOf(1.23, 3.50, 1.89, 1.23, 0.97, 0.81, 0.68)

    /**
     * ME7 / Motronic velocity-form LDRPID step scaled in `%/100 hPa`:
     * - DYNAMIC: P = `(q0 - q2) * lde / 100`, D = `q2 * (lde - previousLde) * dtScale / 100`,
     *   I-delta = `q1 * previousLde * dtSteps / 100`
     * - QUASI_STATIONARY: P = `ldrq0s * lde / 100`, D = `0`,
     *   I-delta = `ldrq1st * previousLde * dtSteps / 100`
     */
    fun velocityPer100Step(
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
        val ldptv: Double
        val ldrdtv: Double
        when (mode) {
            PidSimulator.PidMode.DYNAMIC -> {
                val effectivePGain = q0 - q2
                ldptv = effectivePGain * lde / 100.0

                val dtScale = if (dtMs > 0.0) (referenceCycleMs / dtMs).coerceIn(0.1, 4.0) else 1.0
                ldrdtv = if (stepIndex > 0) {
                    q2 * (lde - previousLde) * dtScale / 100.0
                } else 0.0
            }
            PidSimulator.PidMode.QUASI_STATIONARY -> {
                ldptv = ldrq0s * lde / 100.0
                ldrdtv = 0.0
            }
        }

        val deltaLditv = if (stepIndex > 0) {
            val effectiveIGain = when (mode) {
                PidSimulator.PidMode.DYNAMIC -> q1
                PidSimulator.PidMode.QUASI_STATIONARY -> ldrq1st
            }
            val dtSteps = (dtMs / referenceCycleMs).coerceIn(0.1, 10.0)
            effectiveIGain * previousLde * dtSteps / 100.0
        } else 0.0

        return EcuPhysicsModel.PidStepResult(
            ldptv = ldptv,
            deltaLditv = deltaLditv,
            ldrdtv = ldrdtv
        )
    }

    /**
     * MED17 / MED9 parallel LDRPID step scaled in `%/1000 hPa`:
     * independent P, I, D terms where low-lde columns already encode gentle quasi-stationary gains
     * (never subtracts Q2 from Q0 as ME7 velocity form does).
     */
    fun parallelPer1000Step(
        stepIndex: Int,
        lde: Double,
        previousLde: Double,
        q0: Double,
        q1: Double,
        q2: Double,
        dtMs: Double,
        referenceCycleMs: Double
    ): EcuPhysicsModel.PidStepResult {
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

    /** Static-VE (BRLRLSOL) pressure-to-load conversion shared by ME7, MED9, and Motronic. */
    fun staticVePressureToLoad(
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

    /** Static-VE (BRLPSSOL) load-to-pressure conversion shared by ME7, MED9, and Motronic. */
    fun staticVeLoadToPressure(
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

    /**
     * Sanitizes a PID gain cell in its native Bosch map unit, preserving intentional `0.0` cells
     * while substituting [default] only when absent, non-finite, or negative.
     */
    fun normalizePidGain(
        raw: Double?,
        default: Double,
        maxGain: Double
    ): Double {
        if (raw == null || !raw.isFinite() || raw < 0.0) return default
        return raw.coerceIn(0.0, maxGain)
    }
}
