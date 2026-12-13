package domain.model.presets

data class FuelPreset(val name: String, val densityGPerCc: Double, val stoichAfr: Double)

object FuelPresets {
    val E0 = FuelPreset("E0 (Gasoline)", 0.755, 14.7)
    val E85 = FuelPreset("E85", 0.78, 9.765)
    val E100 = FuelPreset("E100 (Pure Ethanol)", 0.789, 9.0)
    val RACE_GAS_100 = FuelPreset("Race Gas 100 (Leaded)", 0.74, 14.7)
    val RACE_GAS_116 = FuelPreset("Race Gas 116 (Leaded)", 0.72, 14.7)

    val all = listOf(E0, E85, E100, RACE_GAS_100, RACE_GAS_116)

    /**
     * Physical blend between [e0] and [e100] for volume-percent ethanol [ethPct] (0–100):
     * density blends by volume fraction, and stoichiometric AFR blends by mass fraction
     * (since AFR is mass air / mass fuel and ethanol is denser than gasoline).
     */
    fun blend(ethPct: Double, e0: FuelPreset = E0, e100: FuelPreset = E100): FuelPreset {
        val volEth = (ethPct / 100.0).coerceIn(0.0, 1.0)
        val volGas = 1.0 - volEth
        val density = volGas * e0.densityGPerCc + volEth * e100.densityGPerCc
        val massEth = volEth * e100.densityGPerCc
        val massGas = volGas * e0.densityGPerCc
        val totalMass = massEth + massGas
        val afr = if (totalMass > 0.0) {
            (massGas * e0.stoichAfr + massEth * e100.stoichAfr) / totalMass
        } else {
            e0.stoichAfr
        }
        return FuelPreset("E${ethPct.toInt()}", density, afr)
    }
}
