package domain.model.load

/**
 * Bosch ME7 / MED17 air-mass to relative-load conversion.
 * Per Bosch Funktionsrahmen (BGSRM / BGLWM), rl = 100% is referenced to
 * standard air density ρ₀ = 1.2929 g/L (0 °C, 1013.25 hPa).
 */
object EngineLoad {
    const val BOSCH_AIR_DENSITY_G_PER_L = 1.2929

    fun getAbsoluteEngineLoad(airflow: Double, rpm: Double, displacement: Double): Double {
        val airMass = airflow / (rpm / 60.0)
        return airMass / (BOSCH_AIR_DENSITY_G_PER_L * displacement) * 2
    }

    fun getAirflow(engineLoad: Double, rpm: Double, displacement: Double): Double {
        return (engineLoad * (BOSCH_AIR_DENSITY_G_PER_L * displacement) / 2) * (rpm / 60.0)
    }
}
