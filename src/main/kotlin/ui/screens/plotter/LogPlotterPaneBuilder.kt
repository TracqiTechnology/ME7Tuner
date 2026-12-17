package ui.screens.plotter
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import data.project.Car
import di.rememberLogPlotterViewModel
import domain.model.logplotter.*
import domain.model.optimizer.PullSegmenter.PullQuality
import ui.components.InteractiveMultiPaneChart
import ui.components.KnockRailSample
import ui.components.LocalFileChooser
import ui.components.PaneKeySpec
import ui.components.PlotBand
import ui.components.PlotPaneSpec
import ui.components.PlotTrace
import ui.components.tq.Kicker
import ui.components.tq.Plate
import ui.components.tq.PlateVariant
import ui.theme.TqColors
import ui.theme.TqFonts
import ui.theme.TqTheme
import java.util.Locale
import kotlin.math.abs

// ─────────────────────────────────────────────────────────────────────────────
// Unified Multi-Pane Plot Builders (Channels on the Panes, Families & Dash Styling)
// ─────────────────────────────────────────────────────────────────────────────

private val TRACE_DASHES: List<FloatArray?> = listOf(
    null,                           // solid
    floatArrayOf(7f, 5f),           // dashed
    floatArrayOf(2f, 5f),           // dotted
    floatArrayOf(10f, 4f, 2f, 4f),  // dash-dot
)

private val DYNO_POWER_OR_TORQUE_IDS = setOf(
    DerivedChannelIds.DYNO_WHP, DerivedChannelIds.DYNO_WKW,
    DerivedChannelIds.DYNO_WTQ_LBFT, DerivedChannelIds.DYNO_WTQ_NM,
    DerivedChannelIds.DYNO_CRANK_HP, DerivedChannelIds.DYNO_CRANK_KW,
    DerivedChannelIds.DYNO_CRANK_TQ_LBFT, DerivedChannelIds.DYNO_CRANK_TQ_NM,
)

private val IMPERIAL_POWER_IDS = setOf(DerivedChannelIds.DYNO_WHP, DerivedChannelIds.DYNO_CRANK_HP)

internal fun isKnockVisualKey(key: PaneLegendKey): Boolean {
    val fam = key.family?.lowercase(Locale.ROOT)
    val lbl = key.label.lowercase(Locale.ROOT)
    return fam == "dwkrz" || fam == "wkrv" ||
        key.channelIds.any { it == DerivedChannelIds.MAX_KNOCK_DEG } ||
        lbl.startsWith("dwkrz") || lbl.startsWith("max knock")
}

internal fun countKnockingCylinders(pull: PlotterWotPull, table: LogTable?): Int {
    if (table == null || table.knockChannelIds.isEmpty()) return 0
    return table.knockChannelIds.count { chId ->
        val ch = table.channel(chId) ?: return@count false
        pull.dyno.rowIndices.any { idx ->
            val v = ch.values.getOrNull(idx) ?: Double.NaN
            v.isFinite() && abs(v) >= 0.1
        }
    }
}

internal fun extractPullXValues(
    pull: PlotterWotPull,
    table: LogTable,
    xAxisSelection: PlotterXAxisSelection,
    isImp: Boolean,
): DoubleArray = when (xAxisSelection) {
    is PlotterXAxisSelection.Standard -> when (xAxisSelection.axis) {
        PlotterXAxis.RPM -> pull.dyno.rpm
        PlotterXAxis.PULL_TIME -> pull.dyno.pullTimeSec
        PlotterXAxis.TIME -> DoubleArray(pull.dyno.rowIndices.size) { k -> table.timeSec[pull.dyno.rowIndices[k]] }
        PlotterXAxis.SPEED -> DoubleArray(pull.dyno.speedKmh.size) { k ->
            if (isImp) pull.dyno.speedKmh[k] * VehicleDynoProfile.KMH_TO_MPH else pull.dyno.speedKmh[k]
        }
    }
    is PlotterXAxisSelection.Channel -> AggregateSetAnalyzer.pullChannelArray(pull, table, xAxisSelection.channelId) ?: pull.dyno.rpm
}

private fun buildPaneTitleAndAxes(
    paneIdx: Int,
    leftKeys: List<PaneLegendKey>,
    rightKeys: List<PaneLegendKey>,
    suffix: String = "",
): Triple<String, String, String> {
    val titleBody = buildString {
        if (leftKeys.isNotEmpty()) append(leftKeys.joinToString(", ") { it.label })
        if (rightKeys.isNotEmpty()) {
            if (isNotEmpty()) append("  ·  ")
            append(rightKeys.joinToString(", ") { it.label })
        }
        if (isEmpty()) append("Pane ${paneIdx + 1}")
        if (suffix.isNotEmpty()) append(" ($suffix)")
    }
    val leftUnit = leftKeys.map { it.unit }.filter { it.isNotBlank() }.distinct().joinToString(" / ")
    val rightUnit = rightKeys.map { it.unit }.filter { it.isNotBlank() }.distinct().joinToString(" / ")
    return Triple(titleBody, leftUnit, rightUnit)
}

internal fun buildUnifiedAggregatePlotPanes(
    paneConfigs: List<PlotPaneConfig>,
    units: PlotterUnits,
    cohorts: List<AggregatedCohortResult>,
    tablesById: Map<String, LogTable>,
    catalogById: Map<String, PlotParameterDescriptor>,
    showStdBands: Boolean,
    showIndividualPulls: Boolean,
    entityPalette: List<Color>,
    channelPalette: List<Color>,
    coral: Color,
): List<PlotPaneSpec> {
    if (cohorts.isEmpty() || paneConfigs.isEmpty()) return emptyList()
    val isImp = units == PlotterUnits.IMPERIAL
    val singleCohort = cohorts.size == 1

    return paneConfigs.mapIndexed { paneIdx, cfg ->
        val leftLegend = LogChannelCatalog.groupPaneKeys(cfg.leftChannelIds, catalogById)
        val rightLegend = LogChannelCatalog.groupPaneKeys(cfg.rightChannelIds, catalogById)
        val allKeySlots = leftLegend.map { it to false } + rightLegend.map { it to true }

        val traces = mutableListOf<PlotTrace>()
        val bands = mutableListOf<PlotBand>()
        val leftKeySpecs = mutableListOf<PaneKeySpec>()
        val rightKeySpecs = mutableListOf<PaneKeySpec>()

        var colorSlot = 0
        allKeySlots.forEachIndexed { keyIdx, (key, isRight) ->
            val isFamily = key.family != null && key.channelIds.size >= 3
            val keyColor = when {
                isKnockVisualKey(key) -> coral
                singleCohort -> channelPalette[(colorSlot++) % channelPalette.size]
                else -> Color(0xFFB4ADC6) // neutral dash legend in multi-set mode (entity squares show color)
            }
            val keyDash = if (isFamily) null else TRACE_DASHES[keyIdx % TRACE_DASHES.size]
            val spec = PaneKeySpec(
                keyId = key.keyId,
                label = key.label,
                unit = key.unit,
                lineColor = keyColor,
                dashIntervals = keyDash,
                isFamily = isFamily,
                channelIds = key.channelIds,
                decimals = key.decimals,
            )
            if (isRight) rightKeySpecs += spec else leftKeySpecs += spec

            val isPrimaryKeyOnLeft = !isRight && keyIdx == 0
            key.channelIds.forEachIndexed { memIdx, chId ->
                val desc = catalogById[chId]
                val chLabel = desc?.shortLabel ?: chId
                val chUnit = desc?.unit.orEmpty()
                val forceZeroBand = chId in DYNO_POWER_OR_TORQUE_IDS || chId == DerivedChannelIds.MAX_KNOCK_DEG

                cohorts.forEach { cohort ->
                    val entityCol = entityPalette[cohort.colorIndex % entityPalette.size]
                    val traceColor = if (singleCohort) keyColor else entityCol

                    // Optional faint individual raw pulls behind the primary left channel
                    if (showIndividualPulls && isPrimaryKeyOnLeft && memIdx == 0) {
                        cohort.pulls.take(25).forEachIndexed { pIdx, pull ->
                            val ys = AggregateSetAnalyzer.pullChannelArray(pull, tablesById[pull.logId], chId) ?: return@forEachIndexed
                            val pts = pull.dyno.rpm.indices.mapNotNull { i ->
                                val x = pull.dyno.rpm[i]
                                val y = ys.getOrNull(i) ?: Double.NaN
                                if (x.isFinite() && y.isFinite()) x to y else null
                            }.sortedBy { it.first }
                            if (pts.size >= 2) {
                                traces += PlotTrace(
                                    id = "${cohort.cohortId}-raw-$chId-$pIdx",
                                    label = "",
                                    color = entityCol.copy(alpha = 0.24f),
                                    points = pts,
                                    strokeWidth = 1.1f,
                                    useRightAxis = false,
                                    isBackgroundRaw = true,
                                )
                            }
                        }
                    }

                    val bins = AggregateSetAnalyzer.aggregateChannelByRpm(cohort.pulls, tablesById, chId)
                    if (bins.size < 2) return@forEach

                    val meanPts = bins.map { it.rpm to it.mean }
                    if (showStdBands && cohort.pullCount >= 2 && isPrimaryKeyOnLeft && memIdx == 0) {
                        val loPts = bins.map { b -> b.rpm to if (forceZeroBand) (b.mean - b.std).coerceAtLeast(0.0) else (b.mean - b.std) }
                        val hiPts = bins.map { b -> b.rpm to (b.mean + b.std) }
                        bands += PlotBand("${cohort.cohortId}-$chId-band", entityCol, loPts, hiPts, useRightAxis = false)
                    }

                    traces += PlotTrace(
                        id = "${cohort.cohortId}-$paneIdx-$chId-${if (isRight) "R" else "L"}",
                        label = if (singleCohort) chLabel else "${cohort.name} $chLabel",
                        unit = chUnit,
                        color = traceColor,
                        points = meanPts,
                        dashed = keyDash != null,
                        dashIntervals = keyDash,
                        strokeWidth = if (isFamily) 1.3f else if (isPrimaryKeyOnLeft) 2.4f else 1.85f,
                        useRightAxis = isRight,
                        legendKeyId = key.keyId,
                        entityColor = if (singleCohort) null else entityCol,
                    )
                }
            }
        }

        val (title, leftUnit, rightUnit) = buildPaneTitleAndAxes(
            paneIdx = paneIdx,
            leftKeys = leftLegend,
            rightKeys = rightLegend,
            suffix = if (showStdBands) "Mean ± 1σ" else "Mean",
        )
        val hasImpPower = isImp && cfg.leftChannelIds.any { it in IMPERIAL_POWER_IDS }
        val forceLeftZero = cfg.leftChannelIds.isNotEmpty() && cfg.leftChannelIds.all {
            it in DYNO_POWER_OR_TORQUE_IDS || it == DerivedChannelIds.DYNO_ACCEL_G || it == DerivedChannelIds.MAX_KNOCK_DEG
        }
        val forceRightZero = cfg.rightChannelIds.isNotEmpty() && cfg.rightChannelIds.all {
            it in DYNO_POWER_OR_TORQUE_IDS || it == DerivedChannelIds.DYNO_ACCEL_G || it == DerivedChannelIds.MAX_KNOCK_DEG
        }

        PlotPaneSpec(
            title = title,
            leftAxisLabel = leftUnit,
            rightAxisLabel = rightUnit,
            traces = traces,
            bands = bands,
            verticalReferenceX = if (hasImpPower) listOf(5252.0 to "5252") else emptyList(),
            forceLeftMinZero = forceLeftZero,
            forceRightMinZero = forceRightZero,
            paneIndex = paneIdx,
            leftKeys = leftKeySpecs,
            rightKeys = rightKeySpecs,
            leftAxisTint = if (singleCohort && leftKeySpecs.size == 1) leftKeySpecs.first().lineColor else null,
            rightAxisTint = if (singleCohort && rightKeySpecs.size == 1) rightKeySpecs.first().lineColor else null,
            isAggregateSets = true,
        )
    }
}

internal fun buildUnifiedPlotPanes(
    paneConfigs: List<PlotPaneConfig>,
    plotMode: PlotMode,
    xAxisSelection: PlotterXAxisSelection,
    units: PlotterUnits,
    pulls: List<PlotterWotPull>,
    tables: List<LogTable>,
    tablesById: Map<String, LogTable>,
    catalogById: Map<String, PlotParameterDescriptor>,
    entityPalette: List<Color>,
    channelPalette: List<Color>,
    coral: Color,
): List<PlotPaneSpec> {
    if (paneConfigs.isEmpty()) return emptyList()
    val isImp = units == PlotterUnits.IMPERIAL
    val singleEntity = if (plotMode == PlotMode.WOT_PULLS) pulls.size <= 1 else tables.size <= 1

    val shouldSortX = when (xAxisSelection) {
        is PlotterXAxisSelection.Standard -> xAxisSelection.axis == PlotterXAxis.RPM || xAxisSelection.axis == PlotterXAxis.SPEED
        is PlotterXAxisSelection.Channel -> !xAxisSelection.channelId.contains("time", ignoreCase = true)
    }

    fun xValuesForFullTable(table: LogTable): DoubleArray = when (xAxisSelection) {
        is PlotterXAxisSelection.Standard -> when (xAxisSelection.axis) {
            PlotterXAxis.RPM -> table.canonical(CanonicalSignal.RPM)?.values ?: table.timeSec
            PlotterXAxis.PULL_TIME, PlotterXAxis.TIME -> table.timeSec
            PlotterXAxis.SPEED -> table.channel(if (isImp) DerivedChannelIds.SPEED_MPH else DerivedChannelIds.SPEED_KMH)?.values ?: table.timeSec
        }
        is PlotterXAxisSelection.Channel -> table.channel(xAxisSelection.channelId)?.values ?: table.timeSec
    }

    fun pairPoints(xs: DoubleArray, ys: DoubleArray): List<Pair<Double, Double>> {
        val len = minOf(xs.size, ys.size)
        val out = ArrayList<Pair<Double, Double>>(len)
        for (i in 0 until len) {
            val x = xs[i]
            val y = ys[i]
            if (x.isFinite() && y.isFinite()) out.add(x to y)
        }
        return if (shouldSortX) out.sortedBy { it.first } else out
    }

    return paneConfigs.mapIndexed { paneIdx, cfg ->
        val leftLegend = LogChannelCatalog.groupPaneKeys(cfg.leftChannelIds, catalogById)
        val rightLegend = LogChannelCatalog.groupPaneKeys(cfg.rightChannelIds, catalogById)
        val allKeySlots = leftLegend.map { it to false } + rightLegend.map { it to true }

        val traces = mutableListOf<PlotTrace>()
        val leftKeySpecs = mutableListOf<PaneKeySpec>()
        val rightKeySpecs = mutableListOf<PaneKeySpec>()

        var colorSlot = 0
        allKeySlots.forEachIndexed { keyIdx, (key, isRight) ->
            val isFamily = key.family != null && key.channelIds.size >= 3
            val keyColor = when {
                isKnockVisualKey(key) -> coral
                singleEntity -> channelPalette[(colorSlot++) % channelPalette.size]
                else -> Color(0xFFB4ADC6)
            }
            val keyDash = if (isFamily) null else TRACE_DASHES[keyIdx % TRACE_DASHES.size]
            val spec = PaneKeySpec(
                keyId = key.keyId,
                label = key.label,
                unit = key.unit,
                lineColor = keyColor,
                dashIntervals = keyDash,
                isFamily = isFamily,
                channelIds = key.channelIds,
                decimals = key.decimals,
            )
            if (isRight) rightKeySpecs += spec else leftKeySpecs += spec

            key.channelIds.forEachIndexed { memIdx, chId ->
                val desc = catalogById[chId]
                val chName = desc?.shortLabel ?: chId
                val chUnit = desc?.unit.orEmpty()
                val showPeak = singleEntity && plotMode == PlotMode.WOT_PULLS && !isFamily && chId in DYNO_POWER_OR_TORQUE_IDS

                if (plotMode == PlotMode.WOT_PULLS) {
                    pulls.forEachIndexed { pIdx, pull ->
                        val table = tablesById[pull.logId] ?: return@forEachIndexed
                        val ys = AggregateSetAnalyzer.pullChannelArray(pull, table, chId) ?: return@forEachIndexed
                        val pts = pairPoints(extractPullXValues(pull, table, xAxisSelection, isImp), ys)
                        if (pts.isEmpty()) return@forEachIndexed

                        val entityCol = entityPalette[pIdx % entityPalette.size]
                        val traceCol = when {
                            singleEntity -> if (isFamily) keyColor.copy(alpha = (0.95f - memIdx * 0.08f).coerceAtLeast(0.55f)) else keyColor
                            else -> if (isFamily) entityCol.copy(alpha = 0.72f) else entityCol
                        }
                        traces += PlotTrace(
                            id = "${pull.pullId}-$paneIdx-$chId-${if (isRight) "R" else "L"}",
                            label = if (singleEntity) chName else "${pull.shortLabel} $chName",
                            unit = chUnit.ifBlank { table.channel(chId)?.unit.orEmpty() },
                            color = traceCol,
                            points = pts,
                            dashed = keyDash != null,
                            dashIntervals = keyDash,
                            strokeWidth = if (isFamily) 1.3f else if (keyIdx == 0 && !isRight) 2.2f else 1.85f,
                            useRightAxis = isRight,
                            showPeakCallout = showPeak,
                            legendKeyId = key.keyId,
                            entityColor = if (singleEntity) null else entityCol,
                        )
                    }
                } else {
                    tables.forEachIndexed { tIdx, table ->
                        val ch = table.channel(chId) ?: return@forEachIndexed
                        val pts = pairPoints(xValuesForFullTable(table), ch.values)
                        if (pts.isEmpty()) return@forEachIndexed

                        val entityCol = entityPalette[tIdx % entityPalette.size]
                        val traceCol = if (singleEntity) keyColor else entityCol
                        traces += PlotTrace(
                            id = "${table.id}-$paneIdx-$chId-${if (isRight) "R" else "L"}",
                            label = if (singleEntity) chName else "${table.label} $chName",
                            unit = chUnit.ifBlank { ch.unit },
                            color = traceCol,
                            points = pts,
                            dashed = keyDash != null,
                            dashIntervals = keyDash,
                            strokeWidth = if (isFamily) 1.3f else if (keyIdx == 0 && !isRight) 2.1f else 1.7f,
                            useRightAxis = isRight,
                            legendKeyId = key.keyId,
                            entityColor = if (singleEntity) null else entityCol,
                        )
                    }
                }
            }
        }

        val (title, leftUnit, rightUnit) = buildPaneTitleAndAxes(paneIdx, leftLegend, rightLegend)
        val isRpmX = xAxisSelection == PlotterXAxisSelection.Standard(PlotterXAxis.RPM)
        val hasImpPower = isImp && isRpmX && cfg.leftChannelIds.any { it in IMPERIAL_POWER_IDS }
        val forceLeftZero = cfg.leftChannelIds.isNotEmpty() && cfg.leftChannelIds.all {
            it in DYNO_POWER_OR_TORQUE_IDS || it == DerivedChannelIds.DYNO_ACCEL_G || it == DerivedChannelIds.MAX_KNOCK_DEG
        }
        val forceRightZero = cfg.rightChannelIds.isNotEmpty() && cfg.rightChannelIds.all {
            it in DYNO_POWER_OR_TORQUE_IDS || it == DerivedChannelIds.DYNO_ACCEL_G || it == DerivedChannelIds.MAX_KNOCK_DEG
        }

        PlotPaneSpec(
            title = title,
            leftAxisLabel = leftUnit,
            rightAxisLabel = rightUnit,
            traces = traces,
            verticalReferenceX = if (hasImpPower) listOf(5252.0 to "5252") else emptyList(),
            forceLeftMinZero = forceLeftZero,
            forceRightMinZero = forceRightZero,
            paneIndex = paneIdx,
            leftKeys = leftKeySpecs,
            rightKeys = rightKeySpecs,
            leftAxisTint = if (singleEntity && leftKeySpecs.size == 1) leftKeySpecs.first().lineColor else null,
            rightAxisTint = if (singleEntity && rightKeySpecs.size == 1) rightKeySpecs.first().lineColor else null,
        )
    }
}
