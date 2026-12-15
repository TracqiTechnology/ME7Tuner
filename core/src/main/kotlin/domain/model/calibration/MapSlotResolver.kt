package domain.model.calibration

import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.project.MapAssignment
import domain.math.map.Map3d

/**
 * Pure map-slot resolution helpers decoupled from legacy `MapPreference` singletons.
 *
 * Resolves a persisted [MapAssignment] `(title, description, unit)` against a parsed BIN's
 * `(TableDefinition, Map3d)` list and selects the live variant when multiple same-titled
 * definitions exist over different storage (e.g. 8-bit vs 16-bit KFZW in 551M XDFs).
 */
object MapSlotResolver {

    /** Resolve [assignment] in [mapList], switching to [liveVariant] when its breakpoints are empty/unusable. */
    fun resolve(
        assignment: MapAssignment?,
        mapList: List<Pair<TableDefinition, Map3d>>
    ): Pair<TableDefinition, Map3d>? {
        if (assignment == null) return null
        val title = assignment.title.orEmpty()
        val description = assignment.description.orEmpty()
        val unit = assignment.unit.orEmpty()
        if (title.isEmpty() && description.isEmpty()) return null

        val named = mapList.firstOrNull { (def, _) ->
            title == def.tableName && description == def.tableDescription && unit == def.zAxis.unit
        } ?: return null
        return liveVariant(named, mapList)
    }

    /**
     * When [named]'s breakpoint axes are not usable in the parsed BIN and a same-titled table of
     * the same unit has usable ones, returns that live variant; otherwise returns [named].
     */
    fun liveVariant(
        named: Pair<TableDefinition, Map3d>,
        mapList: List<Pair<TableDefinition, Map3d>>
    ): Pair<TableDefinition, Map3d> {
        if (hasUsableBreakpoints(named)) return named
        return mapList.firstOrNull { candidate ->
            candidate !== named &&
                candidate.first.tableName == named.first.tableName &&
                candidate.first.zAxis.unit.equals(named.first.zAxis.unit, ignoreCase = true) &&
                hasUsableBreakpoints(candidate)
        } ?: named
    }

    /**
     * True when every stored breakpoint axis of [entry] parsed non-empty, finite, and monotonic
     * with a non-degenerate range (all-equal unused 0xFFFF flash returns false).
     */
    fun hasUsableBreakpoints(entry: Pair<TableDefinition, Map3d>): Boolean {
        val (def, map) = entry
        fun usable(axis: AxisDefinition?, values: Array<Double>): Boolean {
            if (axis == null || axis.address == 0 || axis.indexCount <= 1) return true
            if (values.isEmpty() || !values.all { it.isFinite() }) return false
            val nonDecreasing = (1 until values.size).all { values[it] >= values[it - 1] } && values.any { it > values[0] }
            val nonIncreasing = (1 until values.size).all { values[it] <= values[it - 1] } && values.any { it < values[0] }
            return nonDecreasing || nonIncreasing
        }
        return usable(def.xAxis, map.xAxis) && usable(def.yAxis, map.yAxis)
    }
}
