package ecu.me7

import domain.math.map.Map3d
import domain.model.plsol.Plsol
import domain.model.rlsol.Rlsol
import domain.model.simulator.PidSimulator
import ecu.api.EcuPhysicsModel
import java.util.Locale

/**
 * Bosch ME7.x physics and boost-control laws (Funktionsrahmen LDRPID 25.10, BRLPSSOL, BRLRLSOL).
 */
object Me7PhysicsModel : EcuPhysicsModel {

    override val pidControlLaw: EcuPhysicsModel.PidControlLaw =
        EcuPhysicsModel.PidControlLaw.ME7_VELOCITY_PER_100_HPA

    override val supportsMdnormScaling: Boolean = false
    override val usesAdaptiveVeModel: Boolean = false
    override val supportsNativeChecksums: Boolean = true
    override val defaultKfmiopRpmOnX: Boolean = false

    override val defaultDisplacementLiters: Double = 2.7
    override val defaultCylinders: Int = 6
    // Audi B5 S4 01E 6-speed manual ratios ([default, 1st..6th])
    override val defaultGearRatios: DoubleArray = doubleArrayOf(1.23, 3.50, 1.89, 1.23, 0.97, 0.81, 0.68)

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
        val ldptv: Double
        val ldrdtv: Double
        when (mode) {
            PidSimulator.PidMode.DYNAMIC -> {
                // ME7 FR LDRPID P-term: (LDRQ0DY / KFLDRQ0 - Q2) * lde / 100
                val effectivePGain = q0 - q2
                ldptv = effectivePGain * lde / 100.0

                // D-term scaled to 20 ms reference cycle for variable log rates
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
     * ME7 FR Finding 10 (line 144453): "KFLDRQ2: bei n < 2500/min = 0;
     * bei n > 2500 schrittweise bis auf max. 0.6 x LDRQ0DY steigern".
     */
    override fun validatePidDMap(kfldrq2: Map3d?, effectiveMaxP: Double): List<String> {
        if (kfldrq2 == null) return emptyList()
        val warnings = mutableListOf<String>()

        for (rpmIdx in kfldrq2.yAxis.indices) {
            if (rpmIdx >= kfldrq2.zAxis.size) break
            val rpm = kfldrq2.yAxis[rpmIdx]
            if (rpm < 2500) {
                for (pIdx in kfldrq2.xAxis.indices) {
                    if (pIdx >= kfldrq2.zAxis[rpmIdx].size) break
                    if (kfldrq2.zAxis[rpmIdx][pIdx] > 0.001) {
                        warnings.add(
                            "WARNING: KFLDRQ2: D-gain ${String.format(Locale.ROOT, "%.3f", kfldrq2.zAxis[rpmIdx][pIdx])} at " +
                                "${rpm.toInt()} RPM — ME7 recommends 0 below 2500 RPM (line 144453)"
                        )
                        break
                    }
                }
            }
        }

        val maxQ2 = kfldrq2.zAxis.flatMap { it.toList() }.maxOrNull() ?: 0.0
        if (maxQ2 > 0.9 * effectiveMaxP) {
            warnings.add(
                "WARNING: KFLDRQ2: max D-gain ${String.format(Locale.ROOT, "%.3f", maxQ2)} exceeds 90% of " +
                    "LDRQ0DY (${String.format(Locale.ROOT, "%.3f", effectiveMaxP)}). ME7 recommends max 0.6 x LDRQ0DY = " +
                    "${String.format(Locale.ROOT, "%.3f", 0.6 * effectiveMaxP)} (line 144453)"
            )
        }

        return warnings
    }

    override fun isPidDForbiddenAtRpm(rpm: Double): Boolean = rpm < 2500.0

    override fun enforcePidDConstraints(
        candidate: Double,
        rpm: Double,
        lde: Double,
        referencePMap: Map3d?
    ): Double {
        if (rpm < 2500.0) return 0.0
        if (referencePMap != null) {
            val pCap = referencePMap.lookup(lde, rpm) * 0.6
            if (pCap.isFinite() && pCap > 0.0) {
                return candidate.coerceAtMost(pCap)
            }
        }
        return candidate
    }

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
