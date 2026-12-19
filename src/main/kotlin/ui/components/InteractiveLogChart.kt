package ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.onPointerEvent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.SemanticsPropertyReceiver
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.jetbrains.skia.EncodedImageFormat
import ui.components.tq.Plate
import ui.components.tq.PlateVariant
import ui.theme.MxTTheme
import ui.theme.TqColors
import ui.theme.TqFonts
import ui.theme.TqTheme
import java.io.File
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.round

/** A single plotted curve inside a [PlotPaneSpec]. */
data class PlotTrace(
    val id: String,
    val label: String,
    val unit: String = "",
    val color: Color,
    val points: List<Pair<Double, Double>>,
    val dashed: Boolean = false,
    val strokeWidth: Float = 2.0f,
    val useRightAxis: Boolean = false,
    val dashIntervals: FloatArray? = null,
    val showPeakCallout: Boolean = false,
    val legendKeyId: String? = null,
    val entityColor: Color? = null,
    val isBackgroundRaw: Boolean = false,
)

/** A shaded envelope (e.g. Mean ± 1σ across a cohort of pulls) drawn softly behind traces. */
data class PlotBand(
    val id: String,
    val color: Color,
    val lower: List<Pair<Double, Double>>,
    val upper: List<Pair<Double, Double>>,
    val useRightAxis: Boolean = false,
)

/** One impulse bar along the dedicated 20dp Knock Rail at the top of the chart plate. */
data class KnockRailSample(
    val x: Double,
    val magnitudeDeg: Double,
)

/**
 * Interactive legend key sitting directly in a pane's 30dp header:
 * displays exact trace swatch/dash, channel or family label, live cursor readout values,
 * click-to-open-axis-picker, and quick `×` removal.
 */
data class PaneKeySpec(
    val keyId: String,
    val label: String,
    val unit: String,
    val lineColor: Color,
    val dashIntervals: FloatArray? = null,
    val isFamily: Boolean = false,
    val channelIds: List<String>,
    val decimals: Int = 1,
)

/** One synchronized chart pane with dual left/right Y-axes, interactive header keys, and peak callouts. */
data class PlotPaneSpec(
    val title: String,
    val leftAxisLabel: String,
    val rightAxisLabel: String = "",
    val traces: List<PlotTrace>,
    val bands: List<PlotBand> = emptyList(),
    val verticalReferenceX: List<Pair<Double, String>> = emptyList(),
    val knockMarkersX: List<Double> = emptyList(),
    val forceLeftMinZero: Boolean = false,
    val forceRightMinZero: Boolean = false,
    val paneIndex: Int = 0,
    val leftKeys: List<PaneKeySpec> = emptyList(),
    val rightKeys: List<PaneKeySpec> = emptyList(),
    val leftAxisTint: Color? = null,
    val rightAxisTint: Color? = null,
    val isAggregateSets: Boolean = false,
)

/** Exposes rendered pane/trace summary to Compose UI tests. */
val MultiPaneTraceCountKey = SemanticsPropertyKey<Int>("MultiPaneTraceCount")
private var SemanticsPropertyReceiver.multiPaneTraceCount by MultiPaneTraceCountKey

/**
 * Unified TracQi chamfered multi-pane interactive log plotter ("channels on the panes"):
 * - Dedicated 20dp top Knock impulse rail (single pull with knock)
 * - 1–4 stacked synchronized panes inside ONE chamfered [Plate]
 * - Per-pane 30dp header with live-cursor channel keys (`─── Wheel power 447.0 whp`), hover `×`,
 *   and `+ Left axis` / `+ Right axis` triggers anchored directly to each axis
 * - Aligned left & right nice-interval Y-ticks tinted to single-channel color
 * - Peak ring callouts on single-pull power & torque curves
 * - Shared synchronized hover crosshair, glowing trace dots, and sliding X-value pill on the X ruler
 * - 36dp footer with `+ Pane`, centered `X AXIS` spinner slot, and range / `Reset zoom` readout
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
fun InteractiveMultiPaneChart(
    panes: List<PlotPaneSpec>,
    xAxisLabel: String,
    xUnit: String = "",
    zoomRange: Pair<Double, Double>?,
    onZoomChange: (Pair<Double, Double>?) -> Unit,
    modifier: Modifier = Modifier,
    knockRailSamples: List<KnockRailSample> = emptyList(),
    showEmptyPanes: Boolean = false,
    canAddPane: Boolean = false,
    onAddPane: (() -> Unit)? = null,
    canRemovePane: Boolean = false,
    onRemovePane: ((Int) -> Unit)? = null,
    onOpenAxisPicker: ((paneIndex: Int, useRightAxis: Boolean) -> Unit)? = null,
    onRemoveAxisChannels: ((paneIndex: Int, useRightAxis: Boolean, channelIds: List<String>) -> Unit)? = null,
    xAxisFooterControl: (@Composable () -> Unit)? = null,
    isLoading: Boolean = false,
    loadingMessage: String = "Loading logs…",
    emptyMessage: String = "Nothing plotted. Check a pull or log on the left.",
    overlayContent: (@Composable BoxScope.() -> Unit)? = null,
) {
    val tq = TqTheme.colors
    val visiblePanes = remember(panes, showEmptyPanes) {
        if (showEmptyPanes) panes
        else panes.filter { pane -> pane.traces.any { it.points.isNotEmpty() } }
    }
    val totalTraces = remember(visiblePanes) {
        visiblePanes.sumOf { p -> p.traces.count { it.points.isNotEmpty() } }
    }
    val hasAnyPlottedData = totalTraces > 0

    // Shared X bounds across all panes
    val fullXRange = remember(visiblePanes) {
        var minX = Double.POSITIVE_INFINITY
        var maxX = Double.NEGATIVE_INFINITY
        for (pane in visiblePanes) {
            for (trace in pane.traces) {
                for ((x, y) in trace.points) {
                    if (x.isFinite() && y.isFinite()) {
                        if (x < minX) minX = x
                        if (x > maxX) maxX = x
                    }
                }
            }
        }
        if (!minX.isFinite() || !maxX.isFinite()) 0.0 to 1.0
        else if (maxX <= minX) (minX - 1.0) to (maxX + 1.0)
        else minX to maxX
    }

    val activeXRange = remember(fullXRange, zoomRange) {
        val z = zoomRange
        if (z != null && z.first.isFinite() && z.second.isFinite() && z.second > z.first) {
            z.first.coerceAtLeast(fullXRange.first) to z.second.coerceAtMost(fullXRange.second)
        } else {
            fullXRange
        }
    }

    // Keep live cursor anchored smoothly inside activeXRange (defaults to ~55% of pull so keys read live values immediately)
    var cursorX by remember { mutableStateOf<Double?>(null) }
    val effectiveCursorX = remember(cursorX, activeXRange, hasAnyPlottedData) {
        if (!hasAnyPlottedData) null
        else {
            val cur = cursorX
            if (cur != null && cur in activeXRange.first..activeXRange.second) cur
            else activeXRange.first + (activeXRange.second - activeXRange.first) * 0.55
        }
    }

    var dragStartX by remember { mutableStateOf<Double?>(null) }
    var dragCurrentX by remember { mutableStateOf<Double?>(null) }

    val density = LocalDensity.current
    val textMeasurer = rememberTextMeasurer()
    val axisMarginDp = 56.dp
    val leftMarginPx = with(density) { axisMarginDp.toPx() }
    val rightMarginPx = with(density) { axisMarginDp.toPx() }
    val topMarginPx = with(density) { 10.dp.toPx() }
    val bottomMarginPx = with(density) { 8.dp.toPx() }

    val showKnockRail = knockRailSamples.isNotEmpty() && hasAnyPlottedData

    Plate(
        modifier = modifier
            .fillMaxSize()
            .semantics { multiPaneTraceCount = totalTraces }
            .testTag(if (hasAnyPlottedData || showEmptyPanes) "plotter-chart-container" else "plotter-empty-chart"),
        variant = PlateVariant.Normal,
        contentPadding = PaddingValues(0.dp),
    ) {
        Box(modifier = Modifier.fillMaxSize()) {
            Column(modifier = Modifier.fillMaxSize()) {
                // 1. Dedicated 20dp Knock Impulse Rail (single pull with knock events)
                if (showKnockRail) {
                    KnockImpulseRail(
                        samples = knockRailSamples,
                        xRange = activeXRange,
                        axisMarginDp = axisMarginDp,
                        tq = tq,
                    )
                }

                // 2. Synchronized Stacked Panes (with 30dp interactive header directly over each pane!)
                if (visiblePanes.isEmpty()) {
                    Box(
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        contentAlignment = Alignment.Center,
                    ) {
                        ChartPlaceholderContent(
                            isLoading = isLoading,
                            loadingMessage = loadingMessage,
                            emptyMessage = emptyMessage,
                            tq = tq,
                        )
                    }
                } else {
                    visiblePanes.forEachIndexed { idx, pane ->
                        val hasTopDivider = idx > 0 || showKnockRail
                        val leftAxisSpec = remember(pane, activeXRange) {
                            computeNiceAxis(
                                traces = pane.traces.filter { !it.useRightAxis },
                                bands = pane.bands.filter { !it.useRightAxis },
                                xRange = activeXRange,
                                forceMinZero = pane.forceLeftMinZero,
                                reservePeakHeadroom = pane.traces.any { !it.useRightAxis && it.showPeakCallout },
                            )
                        }
                        val rightRawSpec = remember(pane, activeXRange) {
                            val rTraces = pane.traces.filter { it.useRightAxis && it.points.isNotEmpty() }
                            val rBands = pane.bands.filter { it.useRightAxis }
                            if (rTraces.isEmpty()) null
                            else computeNiceAxis(
                                traces = rTraces,
                                bands = rBands,
                                xRange = activeXRange,
                                forceMinZero = pane.forceRightMinZero,
                                reservePeakHeadroom = rTraces.any { it.showPeakCallout },
                            )
                        }
                        // Align Left & Right axes to identical interval count when both are active!
                        val (alignedLeft, alignedRight) = remember(leftAxisSpec, rightRawSpec) {
                            if (leftAxisSpec != null && rightRawSpec != null) {
                                alignDualNiceAxes(leftAxisSpec, rightRawSpec)
                            } else {
                                leftAxisSpec to rightRawSpec
                            }
                        }

                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .then(
                                    if (hasTopDivider) Modifier.drawBehind {
                                        drawLine(tq.line, Offset(0f, 0f), Offset(size.width, 0f), strokeWidth = 1f)
                                    } else Modifier
                                ),
                        ) {
                            // 30dp Interactive Pane Header ("channels on the panes"!)
                            PaneHeaderBar(
                                pane = pane,
                                cursorX = effectiveCursorX,
                                canRemovePane = canRemovePane && visiblePanes.size > 1,
                                onOpenAxisPicker = onOpenAxisPicker,
                                onRemoveAxisChannels = onRemoveAxisChannels,
                                onRemovePane = onRemovePane,
                                tq = tq,
                            )

                            // Interactive Plot Canvas
                            var canvasWidthPx by remember { mutableStateOf(1f) }
                            val plotWidthPx = (canvasWidthPx - leftMarginPx - rightMarginPx).coerceAtLeast(1f)

                            fun pxToX(px: Float): Double {
                                val frac = ((px - leftMarginPx) / plotWidthPx).coerceIn(0f, 1f).toDouble()
                                return activeXRange.first + frac * (activeXRange.second - activeXRange.first)
                            }

                            Canvas(
                                modifier = Modifier
                                    .weight(1f)
                                    .fillMaxWidth()
                                    .testTag("plotter-pane-canvas-${pane.paneIndex}")
                                    .onPointerEvent(PointerEventType.Move) { event ->
                                        val pos = event.changes.firstOrNull()?.position ?: return@onPointerEvent
                                        val xVal = pxToX(pos.x)
                                        cursorX = xVal
                                        if (dragStartX != null) dragCurrentX = xVal
                                    }
                                    .onPointerEvent(PointerEventType.Press) { event ->
                                        if (event.buttons.isPrimaryPressed) {
                                            val pos = event.changes.firstOrNull()?.position ?: return@onPointerEvent
                                            val xVal = pxToX(pos.x)
                                            cursorX = xVal
                                            dragStartX = xVal
                                            dragCurrentX = xVal
                                        }
                                    }
                                    .onPointerEvent(PointerEventType.Release) {
                                        val s = dragStartX
                                        val e = dragCurrentX
                                        dragStartX = null
                                        dragCurrentX = null
                                        if (s != null && e != null) {
                                            val lo = minOf(s, e)
                                            val hi = maxOf(s, e)
                                            val minSpan = (activeXRange.second - activeXRange.first) * 0.02
                                            if (hi - lo > minSpan) onZoomChange(lo to hi)
                                        }
                                    }
                            ) {
                                canvasWidthPx = size.width
                                drawInteractivePane(
                                    pane = pane,
                                    xRange = activeXRange,
                                    leftAxis = alignedLeft,
                                    rightAxis = alignedRight,
                                    leftMargin = leftMarginPx,
                                    rightMargin = rightMarginPx,
                                    topMargin = topMarginPx,
                                    bottomMargin = bottomMarginPx,
                                    cursorX = effectiveCursorX,
                                    dragRange = if (dragStartX != null && dragCurrentX != null) {
                                        minOf(dragStartX!!, dragCurrentX!!) to maxOf(dragStartX!!, dragCurrentX!!)
                                    } else null,
                                    textMeasurer = textMeasurer,
                                    tq = tq,
                                )
                            }
                        }
                    }
                }

                // 3. Shared 22dp X-Axis Tick Ruler with Sliding White Cursor Pill (`4,200 rpm`)
                if (hasAnyPlottedData) {
                    XAxisRulerStrip(
                        xRange = activeXRange,
                        cursorX = effectiveCursorX,
                        xUnit = xUnit,
                        leftMarginPx = leftMarginPx,
                        rightMarginPx = rightMarginPx,
                        textMeasurer = textMeasurer,
                        tq = tq,
                    )
                }

                // 4. 36dp Chart Footer: `+ Pane` (left) · `X AXIS [ RPM ▾ ]` (center) · Range / Reset zoom (right)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(36.dp)
                        .padding(horizontal = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    if (onAddPane != null) {
                        Text(
                            text = "+ Pane",
                            fontSize = 11.5.sp,
                            fontFamily = TqFonts.Mono,
                            fontWeight = FontWeight.SemiBold,
                            color = if (canAddPane) tq.amber else tq.text3.copy(alpha = 0.45f),
                            modifier = Modifier
                                .clip(RoundedCornerShape(4.dp))
                                .then(if (canAddPane) Modifier.clickable(onClick = onAddPane) else Modifier)
                                .padding(horizontal = 4.dp, vertical = 2.dp)
                                .testTag("plotter-add-pane"),
                        )
                    } else {
                        Text("Drag horizontally to zoom", fontSize = 10.5.sp, color = tq.text3)
                    }

                    Spacer(Modifier.weight(1f))

                    if (xAxisFooterControl != null) {
                        xAxisFooterControl()
                    } else {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                text = "X AXIS",
                                fontSize = 10.sp,
                                fontFamily = TqFonts.Mono,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 1.6.sp,
                                color = tq.text3,
                            )
                            Text(
                                text = if (xUnit.isNotBlank() && !xAxisLabel.equals(xUnit, ignoreCase = true)) "$xAxisLabel ($xUnit)" else xAxisLabel,
                                fontSize = 11.5.sp,
                                fontFamily = TqFonts.Mono,
                                fontWeight = FontWeight.SemiBold,
                                color = tq.text,
                            )
                        }
                    }

                    Spacer(Modifier.weight(1f))

                    if (zoomRange != null) {
                        Text(
                            text = "Reset zoom",
                            fontSize = 11.sp,
                            fontFamily = TqFonts.Mono,
                            fontWeight = FontWeight.SemiBold,
                            color = tq.amber,
                            modifier = Modifier
                                .clickable { onZoomChange(null) }
                                .testTag("plotter-reset-zoom"),
                        )
                    }
                    if (hasAnyPlottedData) {
                        val unitPart = if (xUnit.isNotBlank()) " ${xUnit.lowercase(Locale.ROOT)}" else ""
                        Text(
                            text = "${formatAxisNum(activeXRange.first, 0)}–${formatAxisNum(activeXRange.second, 0)}$unitPart",
                            fontSize = 11.sp,
                            fontFamily = TqFonts.Mono,
                            color = tq.text3,
                            maxLines = 1,
                        )
                    }
                }
            }

            // Empty overlay when panes exist structurally but no pulls/logs are checked
            if (!hasAnyPlottedData && visiblePanes.isNotEmpty()) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    ChartPlaceholderContent(
                        isLoading = isLoading,
                        loadingMessage = loadingMessage,
                        emptyMessage = emptyMessage,
                        tq = tq,
                    )
                }
            }

            // Optional anchored Channel Picker overlay positioned right inside the chart plate!
            overlayContent?.invoke(this)
        }
    }
}

@Composable
private fun ChartPlaceholderContent(
    isLoading: Boolean,
    loadingMessage: String,
    emptyMessage: String,
    tq: TqColors,
) {
    if (isLoading) {
        Row(
            modifier = Modifier
                .padding(horizontal = 20.dp)
                .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }
                .testTag("plotter-chart-loading"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            CircularProgressIndicator(
                modifier = Modifier.size(20.dp),
                strokeWidth = 2.dp,
                color = if (tq.isDark) tq.amber else tq.warn,
            )
            Text(loadingMessage, style = TqTheme.typography.bodyMedium, color = tq.text2)
        }
    } else {
        Text(
            text = emptyMessage,
            style = TqTheme.typography.bodyMedium,
            color = tq.text2,
            textAlign = TextAlign.Center,
            modifier = Modifier.padding(horizontal = 20.dp),
        )
    }
}

@Composable
private fun KnockImpulseRail(
    samples: List<KnockRailSample>,
    xRange: Pair<Double, Double>,
    axisMarginDp: androidx.compose.ui.unit.Dp,
    tq: TqColors,
) {
    val maxMag = remember(samples) { maxOf(6.0, samples.maxOfOrNull { abs(it.magnitudeDeg) } ?: 6.0) }
    Row(
        modifier = Modifier.fillMaxWidth().height(20.dp).testTag("plotter-knock-rail"),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "KNOCK",
            fontSize = 9.sp,
            fontFamily = TqFonts.Mono,
            fontWeight = FontWeight.Bold,
            letterSpacing = 1.2.sp,
            color = tq.coral,
            modifier = Modifier.width(axisMarginDp).padding(start = 12.dp),
            maxLines = 1,
        )
        Canvas(modifier = Modifier.weight(1f).height(12.dp)) {
            val xSpan = (xRange.second - xRange.first).coerceAtLeast(1e-9)
            for (s in samples) {
                if (s.x !in xRange.first..xRange.second) continue
                val mag = abs(s.magnitudeDeg)
                if (mag < 0.05) continue
                val px = ((s.x - xRange.first) / xSpan).toFloat() * size.width
                val frac = (mag / maxMag).toFloat().coerceIn(0.15f, 1f)
                val topY = size.height * (1f - frac)
                drawLine(tq.coral, Offset(px, size.height), Offset(px, topY), strokeWidth = 2f)
            }
        }
        Spacer(Modifier.width(axisMarginDp))
    }
}

@Composable
private fun PaneHeaderBar(
    pane: PlotPaneSpec,
    cursorX: Double?,
    canRemovePane: Boolean,
    onOpenAxisPicker: ((paneIndex: Int, useRightAxis: Boolean) -> Unit)?,
    onRemoveAxisChannels: ((paneIndex: Int, useRightAxis: Boolean, channelIds: List<String>) -> Unit)?,
    onRemovePane: ((Int) -> Unit)?,
    tq: TqColors,
) {
    val pIdx = pane.paneIndex
    val tracesByKey = remember(pane.traces) {
        pane.traces.filter { !it.isBackgroundRaw && it.legendKeyId != null }.groupBy { it.legendKeyId!! }
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(30.dp)
            .padding(start = 12.dp, end = 8.dp)
            .testTag("plotter-pane-header-$pIdx"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Text(
            text = "P${pIdx + 1}",
            fontSize = 10.5.sp,
            fontFamily = TqFonts.Mono,
            fontWeight = FontWeight.Bold,
            color = tq.text3,
            modifier = Modifier.width(22.dp),
        )

        // Left-axis live keys + dashed `+` / `+ Left axis` trigger (claims all remaining width after right keys)
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            val maxVisibleL = if (pane.rightKeys.isEmpty()) 5 else 3
            pane.leftKeys.take(maxVisibleL).forEach { key ->
                PaneChannelKeyPill(
                    key = key,
                    traces = tracesByKey[key.keyId].orEmpty(),
                    cursorX = cursorX,
                    isAggregateSets = pane.isAggregateSets,
                    onClick = { onOpenAxisPicker?.invoke(pIdx, false) },
                    onRemove = if (onRemoveAxisChannels != null) ({ onRemoveAxisChannels(pIdx, false, key.channelIds) }) else null,
                    tq = tq,
                )
            }
            if (pane.leftKeys.size > maxVisibleL) {
                DashedAddPill(
                    label = "+${pane.leftKeys.size - maxVisibleL}",
                    testTag = "plotter-pane-$pIdx-more-L",
                    onClick = { onOpenAxisPicker?.invoke(pIdx, false) },
                    tq = tq,
                )
            }
            if (onOpenAxisPicker != null) {
                DashedAddPill(
                    label = if (pane.leftKeys.isEmpty()) "+ Left axis" else "+",
                    testTag = "plotter-axis-spinner-p$pIdx-L",
                    onClick = { onOpenAxisPicker(pIdx, false) },
                    tq = tq,
                )
            }
        }

        // Right-axis dashed `+` / `+ Right axis` trigger + Right-axis live keys
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (onOpenAxisPicker != null) {
                DashedAddPill(
                    label = if (pane.rightKeys.isEmpty()) "+ Right axis" else "+",
                    testTag = "plotter-axis-spinner-p$pIdx-R",
                    onClick = { onOpenAxisPicker(pIdx, true) },
                    tq = tq,
                )
            }
            val maxVisibleR = if (pane.leftKeys.isEmpty()) 4 else 2
            pane.rightKeys.take(maxVisibleR).forEach { key ->
                PaneChannelKeyPill(
                    key = key,
                    traces = tracesByKey[key.keyId].orEmpty(),
                    cursorX = cursorX,
                    isAggregateSets = pane.isAggregateSets,
                    onClick = { onOpenAxisPicker?.invoke(pIdx, true) },
                    onRemove = if (onRemoveAxisChannels != null) ({ onRemoveAxisChannels(pIdx, true, key.channelIds) }) else null,
                    tq = tq,
                )
            }
            if (pane.rightKeys.size > maxVisibleR) {
                DashedAddPill(
                    label = "+${pane.rightKeys.size - maxVisibleR}",
                    testTag = "plotter-pane-$pIdx-more-R",
                    onClick = { onOpenAxisPicker?.invoke(pIdx, true) },
                    tq = tq,
                )
            }
        }

        if (canRemovePane && onRemovePane != null) {
            Box(
                modifier = Modifier
                    .size(20.dp)
                    .clip(CircleShape)
                    .clickable { onRemovePane(pIdx) }
                    .testTag("plotter-remove-pane-$pIdx"),
                contentAlignment = Alignment.Center,
            ) {
                Text("×", fontSize = 13.sp, fontFamily = TqFonts.Mono, color = tq.text3)
            }
        }
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun PaneChannelKeyPill(
    key: PaneKeySpec,
    traces: List<PlotTrace>,
    cursorX: Double?,
    isAggregateSets: Boolean,
    onClick: () -> Unit,
    onRemove: (() -> Unit)?,
    tq: TqColors,
) {
    var hovered by remember { mutableStateOf(false) }

    // Evaluate live cursor value(s) right inside the channel key!
    val liveReadings: List<Pair<Color?, String>> = remember(key, traces, cursorX, isAggregateSets) {
        if (cursorX == null || traces.isEmpty()) return@remember emptyList()
        when {
            key.isFamily -> {
                val vals = traces.mapNotNull { interpolateTraceAtX(it.points, cursorX) }
                if (vals.isEmpty()) emptyList()
                else {
                    val lo = vals.min()
                    val hi = vals.max()
                    val text = if (abs(hi - lo) < 0.05) formatAxisNum(lo, key.decimals)
                    else "${formatAxisNum(lo, key.decimals)}–${formatAxisNum(hi, key.decimals)}"
                    listOf(null to text)
                }
            }
            traces.size == 1 -> {
                val v = interpolateTraceAtX(traces[0].points, cursorX)
                if (v != null) listOf(null to formatAxisNum(v, key.decimals)) else emptyList()
            }
            traces.size <= 3 -> {
                traces.mapNotNull { tr ->
                    val v = interpolateTraceAtX(tr.points, cursorX) ?: return@mapNotNull null
                    (tr.entityColor ?: tr.color) to formatAxisNum(v, key.decimals)
                }
            }
            else -> emptyList()
        }
    }

    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(if (hovered) tq.ink.copy(alpha = 0.07f) else Color.Transparent)
            .onPointerEvent(PointerEventType.Enter) { hovered = true }
            .onPointerEvent(PointerEventType.Exit) { hovered = false }
            .clickable(onClick = onClick)
            .padding(horizontal = 7.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        // Exact line swatch (solid or dashed)
        Canvas(modifier = Modifier.width(16.dp).height(8.dp)) {
            val effect = key.dashIntervals?.let { PathEffect.dashPathEffect(it) }
            drawLine(
                color = key.lineColor,
                start = Offset(0f, size.height / 2f),
                end = Offset(size.width, size.height / 2f),
                strokeWidth = if (key.isFamily) 1.5f else 2.2f,
                pathEffect = effect,
            )
        }
        Text(
            text = key.label,
            fontSize = 11.5.sp,
            fontFamily = TqFonts.Mono,
            fontWeight = FontWeight.SemiBold,
            color = tq.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        liveReadings.forEach { (swatch, valueText) ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                if (swatch != null) {
                    Box(Modifier.size(7.dp).background(swatch))
                }
                Text(
                    text = valueText,
                    fontSize = 11.5.sp,
                    fontFamily = TqFonts.Mono,
                    color = tq.text,
                    maxLines = 1,
                )
            }
        }
        if (key.unit.isNotBlank()) {
            Text(
                text = key.unit,
                fontSize = 10.5.sp,
                fontFamily = TqFonts.Mono,
                color = tq.text3,
                maxLines = 1,
            )
        }
        if (hovered && onRemove != null) {
            Text(
                text = "×",
                fontSize = 11.sp,
                fontFamily = TqFonts.Mono,
                fontWeight = FontWeight.Bold,
                color = tq.text2,
                modifier = Modifier
                    .clip(CircleShape)
                    .background(tq.plate1)
                    .clickable(onClick = onRemove)
                    .padding(horizontal = 3.dp),
            )
        }
    }
}

@Composable
private fun DashedAddPill(
    label: String,
    testTag: String,
    onClick: () -> Unit,
    tq: TqColors,
) {
    Box(
        modifier = Modifier
            .height(22.dp)
            .clip(RoundedCornerShape(999.dp))
            .drawBehind {
                drawRoundRect(
                    color = tq.ink.copy(alpha = 0.24f),
                    cornerRadius = CornerRadius(999f, 999f),
                    style = Stroke(width = 1.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(5f, 4f))),
                )
            }
            .clickable(onClick = onClick)
            .padding(horizontal = 7.dp)
            .testTag(testTag),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            fontSize = 10.5.sp,
            fontFamily = TqFonts.Mono,
            fontWeight = FontWeight.SemiBold,
            color = tq.text2,
            maxLines = 1,
        )
    }
}

@Composable
private fun XAxisRulerStrip(
    xRange: Pair<Double, Double>,
    cursorX: Double?,
    xUnit: String,
    leftMarginPx: Float,
    rightMarginPx: Float,
    textMeasurer: TextMeasurer,
    tq: TqColors,
) {
    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(22.dp)
            .drawBehind {
                drawLine(tq.line, Offset(0f, 0f), Offset(size.width, 0f), strokeWidth = 1f)
            }
            .testTag("plotter-x-ruler"),
    ) {
        val plotW = (size.width - leftMarginPx - rightMarginPx).coerceAtLeast(1f)
        val xSpan = (xRange.second - xRange.first).coerceAtLeast(1e-9)
        fun mapX(x: Double): Float = leftMarginPx + ((x - xRange.first) / xSpan).toFloat() * plotW

        val tickStyle = TextStyle(color = tq.text3, fontSize = 10.5.sp, fontFamily = TqFonts.Mono)
        val xTicks = niceTickValues(xRange.first, xRange.second, targetCount = 8)
        for (tick in xTicks) {
            val px = mapX(tick)
            if (px < leftMarginPx - 1f || px > leftMarginPx + plotW + 1f) continue
            val layout = textMeasurer.measure(formatAxisNum(tick, if (xSpan < 20.0) 1 else 0), tickStyle)
            val tx = (px - layout.size.width / 2f).coerceIn(leftMarginPx, size.width - rightMarginPx - layout.size.width)
            drawText(layout, topLeft = Offset(tx, 4f))
        }

        // White floating cursor pill (`4,200 rpm`) right on the X-axis ruler!
        if (cursorX != null && cursorX in xRange.first..xRange.second) {
            val cx = mapX(cursorX)
            val dp = when {
                xSpan < 15.0 -> 2
                xSpan < 120.0 -> 1
                else -> 0
            }
            val unitSuffix = if (xUnit.isNotBlank()) " ${xUnit.lowercase(Locale.ROOT)}" else ""
            val pillText = "${formatAxisNum(cursorX, dp)}$unitSuffix"
            val pillStyle = TextStyle(
                color = tq.onAccent,
                fontSize = 10.5.sp,
                fontFamily = TqFonts.Mono,
                fontWeight = FontWeight.Bold,
            )
            val layout = textMeasurer.measure(pillText, pillStyle)
            val padX = 7f
            val pillW = layout.size.width + padX * 2f
            val pillH = layout.size.height + 4f
            val left = (cx - pillW / 2f).coerceIn(leftMarginPx, (size.width - rightMarginPx - pillW).coerceAtLeast(leftMarginPx))
            drawRoundRect(
                color = tq.text,
                topLeft = Offset(left, 2f),
                size = Size(pillW, pillH),
                cornerRadius = CornerRadius(pillH / 2f, pillH / 2f),
            )
            drawText(layout, topLeft = Offset(left + padX, 4f))
        }
    }
}

private data class NiceAxisSpec(
    val min: Double,
    val max: Double,
    val ticks: List<Double>,
    val decimals: Int,
    val rawLo: Double,
    val rawHi: Double,
)

private fun computeNiceAxis(
    traces: List<PlotTrace>,
    bands: List<PlotBand>,
    xRange: Pair<Double, Double>,
    forceMinZero: Boolean,
    reservePeakHeadroom: Boolean,
): NiceAxisSpec? {
    var minY = Double.POSITIVE_INFINITY
    var maxY = Double.NEGATIVE_INFINITY
    for (t in traces) {
        for ((x, y) in t.points) {
            if (x.isFinite() && y.isFinite() && x >= xRange.first && x <= xRange.second) {
                if (y < minY) minY = y
                if (y > maxY) maxY = y
            }
        }
    }
    for (b in bands) {
        for ((x, y) in b.lower) {
            if (x.isFinite() && y.isFinite() && x >= xRange.first && x <= xRange.second) {
                if (y < minY) minY = y
                if (y > maxY) maxY = y
            }
        }
        for ((x, y) in b.upper) {
            if (x.isFinite() && y.isFinite() && x >= xRange.first && x <= xRange.second) {
                if (y < minY) minY = y
                if (y > maxY) maxY = y
            }
        }
    }
    if (!minY.isFinite() || !maxY.isFinite()) return null
    if (forceMinZero && minY > 0.0) minY = 0.0
    if (minY >= 0.0 && minY < maxY * 0.45) minY = 0.0
    if (maxY <= 0.0 && maxY > minY * 0.45) maxY = 0.0
    if (maxY <= minY) {
        minY -= 1.0
        maxY += 1.0
    }
    if (reservePeakHeadroom) {
        maxY += (maxY - minY) * 0.10
    }
    return buildNice(minY, maxY, forceIntervals = 0)
}

private fun buildNice(lo: Double, hiIn: Double, forceIntervals: Int): NiceAxisSpec {
    val hi = if (hiIn > lo) hiIn else lo + 1.0
    val base = 10.0.pow(floor(log10((hi - lo) / 6.0)))
    val mults = doubleArrayOf(1.0, 2.0, 2.5, 5.0, 10.0, 20.0, 25.0, 50.0, 100.0, 200.0)
    val maxN = if (forceIntervals > 0) forceIntervals else 5
    var chosenSt = base
    var chosenY0 = floor(lo / base) * base
    var chosenY1 = ceil(hi / base) * base
    var chosenN = ((chosenY1 - chosenY0) / base).toInt().coerceAtLeast(1)

    for (m in mults) {
        val st = m * base
        val y0 = floor(lo / st + 1e-9) * st
        val y1 = ceil(hi / st - 1e-9) * st
        val n = round((y1 - y0) / st).toInt().coerceAtLeast(1)
        if (n <= maxN) {
            chosenSt = st
            chosenY0 = y0
            chosenY1 = y1
            chosenN = n
            break
        }
    }
    if (forceIntervals > 0 && chosenN < forceIntervals) {
        if (hi <= 0.0) chosenY0 = chosenY1 - forceIntervals * chosenSt
        else chosenY1 = chosenY0 + forceIntervals * chosenSt
        chosenN = forceIntervals
    }
    val ticks = List(chosenN + 1) { i ->
        val v = chosenY0 + i * chosenSt
        if (abs(v) < chosenSt * 1e-6) 0.0 else v
    }
    var dp = 0
    while (dp < 4 && abs(chosenSt * 10.0.pow(dp) - round(chosenSt * 10.0.pow(dp))) > 1e-7) dp++
    return NiceAxisSpec(chosenY0, chosenY1, ticks, dp, lo, hi)
}

private fun alignDualNiceAxes(left: NiceAxisSpec, right: NiceAxisSpec): Pair<NiceAxisSpec, NiceAxisSpec> {
    var bestScore = Double.POSITIVE_INFINITY
    var bestPair = left to right
    for (n in intArrayOf(4, 5, 3, 6)) {
        val l = buildNice(left.rawLo, left.rawHi, n)
        val r = buildNice(right.rawLo, right.rawHi, n)
        val score = (l.max - l.min) / (left.rawHi - left.rawLo).coerceAtLeast(1e-9) +
            (r.max - r.min) / (right.rawHi - right.rawLo).coerceAtLeast(1e-9)
        if (score < bestScore - 1e-9) {
            bestScore = score
            bestPair = l to r
        }
    }
    return bestPair
}

private fun DrawScope.drawInteractivePane(
    pane: PlotPaneSpec,
    xRange: Pair<Double, Double>,
    leftAxis: NiceAxisSpec?,
    rightAxis: NiceAxisSpec?,
    leftMargin: Float,
    rightMargin: Float,
    topMargin: Float,
    bottomMargin: Float,
    cursorX: Double?,
    dragRange: Pair<Double, Double>?,
    textMeasurer: TextMeasurer,
    tq: TqColors,
) {
    val plotW = (size.width - leftMargin - rightMargin).coerceAtLeast(1f)
    val plotH = (size.height - topMargin - bottomMargin).coerceAtLeast(1f)
    val xSpan = (xRange.second - xRange.first).coerceAtLeast(1e-9)

    fun mapX(x: Double): Float = leftMargin + ((x - xRange.first) / xSpan).toFloat() * plotW
    fun mapY(y: Double, axis: NiceAxisSpec): Float {
        val span = (axis.max - axis.min).coerceAtLeast(1e-9)
        return topMargin + plotH - ((y - axis.min) / span).toFloat() * plotH
    }

    val gridColor = tq.chartGrid
    val leftTickStyle = TextStyle(color = pane.leftAxisTint ?: tq.chartAxis, fontSize = 10.5.sp, fontFamily = TqFonts.Mono)
    val rightTickStyle = TextStyle(color = pane.rightAxisTint ?: tq.chartAxis, fontSize = 10.5.sp, fontFamily = TqFonts.Mono)

    // Vertical X gridlines
    val xTicks = niceTickValues(xRange.first, xRange.second, targetCount = 8)
    for (tick in xTicks) {
        val px = mapX(tick)
        if (px < leftMargin - 1f || px > leftMargin + plotW + 1f) continue
        drawLine(gridColor, Offset(px, topMargin), Offset(px, topMargin + plotH), strokeWidth = 0.8f)
    }

    // Horizontal Y gridlines (driven by Left axis, or Right if Left is empty)
    val gridAxis = leftAxis ?: rightAxis
    if (gridAxis != null) {
        for (tick in gridAxis.ticks) {
            val py = mapY(tick, gridAxis)
            if (py < topMargin - 2f || py > topMargin + plotH + 2f) continue
            drawLine(gridColor, Offset(leftMargin, py), Offset(leftMargin + plotW, py), strokeWidth = 0.8f)
        }
    }

    // Left Y tick labels (tinted to trace color when single key on Left axis!)
    if (leftAxis != null) {
        for (tick in leftAxis.ticks) {
            val py = mapY(tick, leftAxis)
            if (py < topMargin - 4f || py > topMargin + plotH + 4f) continue
            val layout = textMeasurer.measure(formatAxisNum(tick, leftAxis.decimals), leftTickStyle)
            drawText(
                layout,
                topLeft = Offset((leftMargin - layout.size.width - 8f).coerceAtLeast(2f), (py - layout.size.height / 2f).coerceIn(0f, size.height - layout.size.height)),
            )
        }
    }

    // Right Y tick labels (tinted to trace color when single key on Right axis!)
    if (rightAxis != null) {
        for (tick in rightAxis.ticks) {
            val py = mapY(tick, rightAxis)
            if (py < topMargin - 4f || py > topMargin + plotH + 4f) continue
            val layout = textMeasurer.measure(formatAxisNum(tick, rightAxis.decimals), rightTickStyle)
            drawText(
                layout,
                topLeft = Offset(leftMargin + plotW + 8f, (py - layout.size.height / 2f).coerceIn(0f, size.height - layout.size.height)),
            )
        }
    }

    // Clipped interior plot
    clipRect(left = leftMargin, top = topMargin, right = leftMargin + plotW, bottom = topMargin + plotH) {
        // Optional vertical reference lines (e.g. 5252 RPM crossing on imperial Dyno)
        val refDash = PathEffect.dashPathEffect(floatArrayOf(2f, 4f))
        val refStyle = TextStyle(color = tq.text3, fontSize = 10.sp, fontFamily = TqFonts.Mono)
        for ((refX, refLabel) in pane.verticalReferenceX) {
            if (refX in xRange.first..xRange.second) {
                val rx = mapX(refX)
                drawLine(tq.ink.copy(alpha = 0.30f), Offset(rx, topMargin), Offset(rx, topMargin + plotH), 1f, pathEffect = refDash)
                val layout = textMeasurer.measure(refLabel, refStyle)
                val labelTop = (topMargin + plotH - layout.size.height - 4f).coerceAtLeast(topMargin + 4f)
                drawText(layout, topLeft = Offset((rx + 5f).coerceAtMost(leftMargin + plotW - layout.size.width - 2f), labelTop))
            }
        }

        // Shaded ±1σ confidence bands (drawn behind traces)
        for (band in pane.bands) {
            val axis = if (band.useRightAxis) rightAxis else leftAxis
            if (axis == null) continue
            val nPts = minOf(band.lower.size, band.upper.size)
            if (nPts < 2) continue
            val poly = Path()
            poly.moveTo(mapX(band.upper[0].first), mapY(band.upper[0].second, axis))
            for (i in 1 until nPts) poly.lineTo(mapX(band.upper[i].first), mapY(band.upper[i].second, axis))
            for (i in nPts - 1 downTo 0) poly.lineTo(mapX(band.lower[i].first), mapY(band.lower[i].second, axis))
            poly.close()
            drawPath(poly, color = band.color.copy(alpha = 0.16f))
        }

        // Traces (background raw pulls first, primary traces on top)
        val bucketCount = (plotW / 1.5f).toInt().coerceIn(200, 1400)
        val orderedTraces = pane.traces.sortedBy { if (it.isBackgroundRaw) 0 else 1 }
        for (trace in orderedTraces) {
            val axis = if (trace.useRightAxis) rightAxis else leftAxis
            if (axis == null || trace.points.isEmpty()) continue
            val visible = trace.points.filter { (x, y) ->
                x.isFinite() && y.isFinite() && x >= xRange.first - xSpan * 0.02 && x <= xRange.second + xSpan * 0.02
            }
            if (visible.size < 2) continue
            val drawn = decimateMinMax(visible, bucketCount)
            val path = Path()
            path.moveTo(mapX(drawn[0].first), mapY(drawn[0].second, axis))
            for (i in 1 until drawn.size) {
                path.lineTo(mapX(drawn[i].first), mapY(drawn[i].second, axis))
            }
            val effect = when {
                trace.dashIntervals != null -> PathEffect.dashPathEffect(trace.dashIntervals)
                trace.dashed -> PathEffect.dashPathEffect(floatArrayOf(8f, 6f))
                else -> null
            }
            drawPath(path, trace.color, style = Stroke(width = trace.strokeWidth, pathEffect = effect))

            // Peak ring marker + numeric callout on single-pull Power & Torque curves!
            if (trace.showPeakCallout && !trace.isBackgroundRaw) {
                val peak = visible.maxByOrNull { it.second }
                if (peak != null && peak.first in xRange.first..xRange.second) {
                    val px = mapX(peak.first)
                    val py = mapY(peak.second, axis)
                    drawCircle(tq.plate2, radius = 4.5f, center = Offset(px, py))
                    drawCircle(trace.color, radius = 4.5f, center = Offset(px, py), style = Stroke(width = 2f))
                    val calloutStyle = TextStyle(
                        color = trace.color,
                        fontSize = 10.5.sp,
                        fontFamily = TqFonts.Mono,
                        fontWeight = FontWeight.SemiBold,
                    )
                    val layout = textMeasurer.measure(formatAxisNum(peak.second, 1), calloutStyle)
                    val lx = (px - layout.size.width / 2f).coerceIn(leftMargin + 2f, leftMargin + plotW - layout.size.width - 2f)
                    val ly = (py - layout.size.height - 7f).coerceAtLeast(topMargin + 2f)
                    drawText(layout, topLeft = Offset(lx, ly))
                }
            }
        }

        // Drag-zoom selection band
        if (dragRange != null && dragRange.second > dragRange.first) {
            val x0 = mapX(dragRange.first)
            val x1 = mapX(dragRange.second)
            drawRect(
                color = tq.violet.copy(alpha = 0.20f),
                topLeft = Offset(x0, topMargin),
                size = Size((x1 - x0).coerceAtLeast(1f), plotH),
            )
            drawLine(tq.violet, Offset(x0, topMargin), Offset(x0, topMargin + plotH), strokeWidth = 1.2f)
            drawLine(tq.violet, Offset(x1, topMargin), Offset(x1, topMargin + plotH), strokeWidth = 1.2f)
        }

        // Synchronized cursor crosshair + trace dots
        if (cursorX != null && cursorX in xRange.first..xRange.second) {
            val hx = mapX(cursorX)
            drawLine(
                color = tq.text.copy(alpha = 0.36f),
                start = Offset(hx, topMargin),
                end = Offset(hx, topMargin + plotH),
                strokeWidth = 1f,
            )
            for (trace in pane.traces) {
                if (trace.isBackgroundRaw || trace.label.isBlank()) continue
                val axis = (if (trace.useRightAxis) rightAxis else leftAxis) ?: continue
                val hy = interpolateTraceAtX(trace.points, cursorX) ?: continue
                val py = mapY(hy, axis)
                drawCircle(tq.plate2, radius = 5f, center = Offset(hx, py))
                drawCircle(trace.color, radius = 3.5f, center = Offset(hx, py))
            }
        }
    }
}

/**
 * Min/max bucket decimation preserves all local peaks and valleys while capping polyline vertices
 * for silky rendering on large 20,000+ row logs.
 */
internal fun decimateMinMax(points: List<Pair<Double, Double>>, maxBuckets: Int): List<Pair<Double, Double>> {
    if (points.size <= maxBuckets * 2) return points
    val out = ArrayList<Pair<Double, Double>>(maxBuckets * 2 + 2)
    val step = points.size.toDouble() / maxBuckets
    for (b in 0 until maxBuckets) {
        val lo = (b * step).toInt().coerceIn(0, points.lastIndex)
        val hi = (((b + 1) * step).toInt() - 1).coerceIn(lo, points.lastIndex)
        var minP = points[lo]
        var maxP = points[lo]
        var minIdx = lo
        var maxIdx = lo
        for (i in lo..hi) {
            val p = points[i]
            if (p.second < minP.second) { minP = p; minIdx = i }
            if (p.second > maxP.second) { maxP = p; maxIdx = i }
        }
        if (minIdx <= maxIdx) {
            out.add(minP)
            if (maxIdx != minIdx) out.add(maxP)
        } else {
            out.add(maxP)
            out.add(minP)
        }
    }
    return out
}

/** Linearly interpolates a trace's Y value at [targetX] (for crosshair readout). */
internal fun interpolateTraceAtX(points: List<Pair<Double, Double>>, targetX: Double): Double? {
    if (points.size < 2) return null
    var bestVal: Double? = null
    var bestDist = Double.POSITIVE_INFINITY
    for (i in 1 until points.size) {
        val (x0, y0) = points[i - 1]
        val (x1, y1) = points[i]
        if (!x0.isFinite() || !x1.isFinite() || !y0.isFinite() || !y1.isFinite()) continue
        val lo = minOf(x0, x1)
        val hi = maxOf(x0, x1)
        if (targetX in lo..hi) {
            val span = x1 - x0
            return if (abs(span) < 1e-9) 0.5 * (y0 + y1) else y0 + ((targetX - x0) / span) * (y1 - y0)
        }
        val midDist = abs(0.5 * (x0 + x1) - targetX)
        if (midDist < bestDist) {
            bestDist = midDist
            bestVal = if (abs(x0 - targetX) <= abs(x1 - targetX)) y0 else y1
        }
    }
    val xMin = points.minOf { it.first }
    val xMax = points.maxOf { it.first }
    val tol = ((xMax - xMin) * 0.02).coerceAtLeast(1e-6)
    return if (bestDist <= tol) bestVal else null
}

private fun formatAxisNum(v: Double, decimals: Int): String {
    if (!v.isFinite()) return "–"
    val clean = if (abs(v) < 1e-9) 0.0 else v
    val pattern = if (decimals <= 0) "#,##0" else "#,##0." + "0".repeat(decimals.coerceAtMost(4))
    val formatted = DecimalFormat(pattern, DecimalFormatSymbols(Locale.US)).format(abs(clean))
    return if (clean < 0.0 && formatted != "0" && !formatted.all { it == '0' || it == '.' }) "−$formatted" else formatted
}

/** Renders the current plotter panes off-screen into a crisp PNG file for sharing / dyno sheets. */
@OptIn(ExperimentalComposeUiApi::class)
fun exportPlotterPng(
    outputFile: File,
    title: String,
    subtitle: String,
    panes: List<PlotPaneSpec>,
    xAxisLabel: String,
    xUnit: String,
    zoomRange: Pair<Double, Double>?,
    darkTheme: Boolean = true,
    widthPx: Int = 1600,
    heightPx: Int = 960,
) {
    val scene = ImageComposeScene(width = widthPx, height = heightPx, density = Density(1f)) {
        MxTTheme(darkTheme = darkTheme) {
            val tq = TqTheme.colors
            Column(
                modifier = Modifier.fillMaxSize().background(tq.bg).padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.Bottom,
                ) {
                    Column {
                        Text(title, style = MaterialTheme.typography.titleLarge, color = tq.text)
                        if (subtitle.isNotBlank()) {
                            Text(subtitle, style = MaterialTheme.typography.bodySmall, color = tq.text2)
                        }
                    }
                    Text("TracQi MxT · Virtual Dyno & Log Plotter", style = MaterialTheme.typography.labelSmall, color = tq.text3)
                }
                InteractiveMultiPaneChart(
                    panes = panes,
                    xAxisLabel = xAxisLabel,
                    xUnit = xUnit,
                    zoomRange = zoomRange,
                    onZoomChange = {},
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                )
            }
        }
    }
    try {
        val image = scene.render()
        val data = image.encodeToData(EncodedImageFormat.PNG)
            ?: throw IllegalStateException("Could not encode PNG image")
        outputFile.parentFile?.mkdirs()
        outputFile.writeBytes(data.bytes)
    } finally {
        scene.close()
    }
}
