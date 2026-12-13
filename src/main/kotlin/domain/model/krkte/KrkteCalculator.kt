package domain.model.krkte

import data.parser.xdf.TableDefinition
import domain.math.map.Map3d

object KrkteCalculator {
    private const val MILLIS_PER_MINUTE = 1.6667e-5

    data class Ds1KrkteSlots(
        val gasolineSlots: List<TableDefinition>,
        val ethanolSlots: List<TableDefinition>
    ) {
        val totalCount: Int get() = gasolineSlots.size + ethanolSlots.size
        val hasSlots: Boolean get() = totalCount > 0
    }

    fun calculateKrkte(
        airDensityGramsPerDecimetersCubed: Double,
        cylinderDisplacementDecimetersCubed: Double,
        fuelInjectorSizeCubicCentimeters: Double,
        gasolineGramsPerCubicCentimeter: Double,
        stoichiometricAirFuelRatio: Double
    ): Double {
        return (airDensityGramsPerDecimetersCubed * cylinderDisplacementDecimetersCubed) /
                (100 * MILLIS_PER_MINUTE * stoichiometricAirFuelRatio * fuelInjectorSizeCubicCentimeters * gasolineGramsPerCubicCentimeter)
    }

    /**
     * Enumerates DS1 map-switched flex-fuel KRKATE scalar slots (`Gasoline 0..N` and
     * `Ethanol 0..N`) from the loaded XDF definitions for either PFI (`KRKATEPFI`) or
     * GDI (`KRKATE` excluding `KRKATEPFI`).
     */
    fun enumerateDs1Slots(
        maps: List<Pair<TableDefinition, Map3d>>,
        isGdi: Boolean
    ): Ds1KrkteSlots {
        val gasRegex = if (isGdi) {
            Regex("""\bKRKATE\s+Gasoline\s+(\d+)\b""", RegexOption.IGNORE_CASE)
        } else {
            Regex("""\bKRKATEPFI\s+Gasoline\s+(\d+)\b""", RegexOption.IGNORE_CASE)
        }
        val ethRegex = if (isGdi) {
            Regex("""\bKRKATE\s+Ethanol\s+(\d+)\b""", RegexOption.IGNORE_CASE)
        } else {
            Regex("""\bKRKATEPFI\s+Ethanol\s+(\d+)\b""", RegexOption.IGNORE_CASE)
        }
        val gas = mutableListOf<Pair<Int, TableDefinition>>()
        val eth = mutableListOf<Pair<Int, TableDefinition>>()
        val seenAddrs = HashSet<Int>()

        for ((def, _) in maps) {
            if (def.zAxis.rowCount > 1 || def.zAxis.columnCount > 1) continue
            val text = "${def.tableDescription} ${def.tableName}"
            if (isGdi && text.contains("KRKATEPFI", ignoreCase = true)) continue
            val gm = gasRegex.find(text)
            if (gm != null && seenAddrs.add(def.zAxis.address)) {
                gas.add((gm.groupValues[1].toIntOrNull() ?: 0) to def)
                continue
            }
            val em = ethRegex.find(text)
            if (em != null && seenAddrs.add(def.zAxis.address)) {
                eth.add((em.groupValues[1].toIntOrNull() ?: 0) to def)
            }
        }
        return Ds1KrkteSlots(
            gasolineSlots = gas.sortedBy { it.first }.map { it.second },
            ethanolSlots = eth.sortedBy { it.first }.map { it.second }
        )
    }
}
