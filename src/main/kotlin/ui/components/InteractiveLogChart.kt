package ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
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
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.SemanticsPropertyReceiver
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.jetbrains.skia.EncodedImageFormat
import ui.theme.MxTTheme
import ui.theme.TqColors
import ui.theme.TqFonts
import ui.theme.TqTheme
import java.io.File
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale
import kotlin.math.abs

/** A single plotted curve inside a [PlotPaneSpec]. */
data class PlotTrace(
    val id: String,
    val label: String,
    val unit: String = "",
    val color: Color,
    val points: List<Pair<Double, Double>>,
    val dashed: Boolean = false,
    val strokeWidth: Float = 2.2f,
    val useRightAxis: Boolean = false,
)

/** A shaded envelope (e.g. Mean ± 1σ across a cohort of pulls) drawn softly behind traces. */
data class PlotBand(
    val id: String,
    val color: Color,
    val lower: List<Pair<Double, Double>>,
    val upper: List<Pair<Double, Double>>,
    val useRightAxis: Boolean = false,
)

/** One synchronized chart pane (supports optional dual left + right Y-axes, confidence bands, and knock ticks). */
data class PlotPaneSpec(
    val title: String,
    val leftAxisLabel: String,
    val rightAxisLabel: String = "",
    val traces: List<PlotTrace>,
    val bands: List<PlotBand> = emptyList(),
    /** Optional vertical reference lines on X-axis (e.g. 5252 RPM crossing on imperial Dyno). */
    val verticalReferenceX: List<Pair<Double, String>> = emptyList(),
    /** Optional X positions where knock retard > 0° was logged. */
    val knockMarkersX: List<Double> = emptyList(),
    /** Optional forced Y-min for left axis (e.g. 0.0 for dyno power/torque). */
    val forceLeftMinZero: Boolean = false,
    val forceRightMinZero: Boolean = false,
)

/** Exposes rendered pane/trace summary to Compose UI tests. */
val MultiPaneTraceCountKey = SemanticsPropertyKey<Int>("MultiPaneTraceCount")
private var SemanticsPropertyReceiver.multiPaneTraceCount by MultiPaneTraceCountKey

/**
 * Synchronized multi-pane interactive log plotter built for high-density ECU logs and WOT pull
 * overlays:
 * - Shared X-axis across 1–3 stacked panes
 * - Dual left/right Y-axes per pane
 * - Synchronized hover crosshair + interpolated value readout bar
 * - Click-and-drag horizontal zoom across all panes (reset via callback/double-click)
 * - Automatic min/max pixel-bucket decimation for 10,000+ sample full logs (zero dropped peaks)
 */
@OptIn(ExperimentalComposeUiApi::class, ExperimentalLayoutApi::class)
@Composable
fun InteractiveMultiPaneChart(
    panes: List<PlotPaneSpec>,
    xAxisLabel: String,
    xUnit: String = "",
    zoomRange: Pair<Double, Double>?,
    onZoomChange: (Pair<Double, Double>?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val tq = TqTheme.colors
    val nonEmptyPanes = remember(panes) {
        panes.filter { pane -> pane.traces.any { it.points.isNotEmpty() } }
    }
    val totalTraces = remember(nonEmptyPanes) { nonEmptyPanes.sumOf { p -> p.traces.count { it.points.isNotEmpty() } } }

    if (nonEmptyPanes.isEmpty()) {
        Box(
            modifier = modifier
                .fillMaxSize()
                .clip(RoundedCornerShape(10.dp))
                .background(tq.plate2)
                .border(1.dp, tq.line, RoundedCornerShape(10.dp))
                .testTag("plotter-empty-chart"),
            contentAlignment = Alignment.Center,
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("No traces to plot", style = MaterialTheme.typography.titleMedium, color = tq.text2)
                Text(
                    "Select a log or WOT pull on the left, or switch to Full Log mode.",
                    style = MaterialTheme.typography.bodySmall,
                    color = tq.text3,
                )
            }
        }
        return
    }

    // Shared X bounds across all panes
    val fullXRange = remember(nonEmptyPanes) {
        var minX = Double.POSITIVE_INFINITY
        var maxX = Double.NEGATIVE_INFINITY
        for (pane in nonEmptyPanes) {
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

    var hoverX by remember { mutableStateOf<Double?>(null) }
    var dragStartX by remember { mutableStateOf<Double?>(null) }
    var dragCurrentX by remember { mutableStateOf<Double?>(null) }

    val density = LocalDensity.current
    val textMeasurer = rememberTextMeasurer()
    val hasAnyRightAxis = remember(nonEmptyPanes) {
        nonEmptyPanes.any { pane -> pane.traces.any { it.useRightAxis && it.points.isNotEmpty() } }
    }
    val leftMarginPx = with(density) { 60.dp.toPx() }
    val rightMarginPx = with(density) { if (hasAnyRightAxis) 60.dp.toPx() else 18.dp.toPx() }
    val topMarginPx = with(density) { 10.dp.toPx() }
    val bottomMarginPx = with(density) { 24.dp.toPx() }

    Column(
        modifier = modifier
            .fillMaxSize()
            .semantics { multiPaneTraceCount = totalTraces }
            .testTag("plotter-chart-container"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // Synchronized cursor readout bar (shows exact interpolated values under crosshair, or hint)
        CursorReadoutStrip(
            panes = nonEmptyPanes,
            hoverX = hoverX,
            xAxisLabel = xAxisLabel,
            xUnit = xUnit,
            tq = tq,
        )

        // Stacked synchronized panes
        nonEmptyPanes.forEachIndexed { paneIdx, pane ->
            val showBottomXLabels = paneIdx == nonEmptyPanes.lastIndex
            val paneBottomPx = if (showBottomXLabels) bottomMarginPx else with(density) { 12.dp.toPx() }
            val leftBounds = remember(pane, activeXRange) {
                computeYBounds(
                    traces = pane.traces.filter { !it.useRightAxis },
                    bands = pane.bands.filter { !it.useRightAxis },
                    xRange = activeXRange,
                    forceMinZero = pane.forceLeftMinZero,
                )
            }
            val rightTraces = remember(pane) { pane.traces.filter { it.useRightAxis && it.points.isNotEmpty() } }
            val rightBands = remember(pane) { pane.bands.filter { it.useRightAxis } }
            val rightBounds = remember(rightTraces, rightBands, activeXRange, pane.forceRightMinZero) {
                if (rightTraces.isNotEmpty()) computeYBounds(rightTraces, rightBands, activeXRange, pane.forceRightMinZero) else null
            }

            Column(
                modifier = Modifier
                    .weight(if (paneIdx == 0 && nonEmptyPanes.size > 1) 1.35f else 1f)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(tq.plate2)
                    .border(1.dp, tq.line, RoundedCornerShape(8.dp))
                    .padding(top = 6.dp, bottom = 4.dp),
            ) {
                // Pane header: title + compact legend
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        text = pane.title,
                        style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.SemiBold),
                        color = tq.text,
                        maxLines = 1,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        pane.traces.filter { it.label.isNotBlank() }.forEach { trace ->
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                Box(
                                    modifier = Modifier
                                        .size(width = if (trace.dashed) 12.dp else 8.dp, height = if (trace.dashed) 2.5.dp else 8.dp)
                                        .clip(if (trace.dashed) RoundedCornerShape(1.dp) else CircleShape)
                                        .background(trace.color)
                                )
                                Text(
                                    text = buildString {
                                        append(trace.label)
                                        if (trace.unit.isNotBlank()) append(" (${trace.unit})")
                                        if (trace.useRightAxis) append(" ▸R")
                                    },
                                    fontSize = 10.sp,
                                    color = tq.text2,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                    if (pane.knockMarkersX.isNotEmpty()) {
                        Text(
                            text = "▲ ${pane.knockMarkersX.size} knock pts",
                            fontSize = 10.sp,
                            color = tq.coral,
                            maxLines = 1,
                        )
                    }
                }

                // Interactive plot canvas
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
                        .testTag("plotter-pane-canvas-$paneIdx")
                        .onPointerEvent(PointerEventType.Move) { event ->
                            val pos = event.changes.firstOrNull()?.position ?: return@onPointerEvent
                            val xVal = pxToX(pos.x)
                            hoverX = xVal
                            if (dragStartX != null) {
                                dragCurrentX = xVal
                            }
                        }
                        .onPointerEvent(PointerEventType.Exit) {
                            hoverX = null
                        }
                        .onPointerEvent(PointerEventType.Press) { event ->
                            if (event.buttons.isPrimaryPressed) {
                                val pos = event.changes.firstOrNull()?.position ?: return@onPointerEvent
                                val xVal = pxToX(pos.x)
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
                                if (hi - lo > minSpan) {
                                    onZoomChange(lo to hi)
                                }
                            }
                        }
                ) {
                    canvasWidthPx = size.width
                    drawInteractivePane(
                        pane = pane,
                        xRange = activeXRange,
                        leftBounds = leftBounds,
                        rightBounds = rightBounds,
                        leftMargin = leftMarginPx,
                        rightMargin = rightMarginPx,
                        topMargin = topMarginPx,
                        bottomMargin = paneBottomPx,
                        showXLabels = showBottomXLabels,
                        hoverX = hoverX,
                        dragRange = if (dragStartX != null && dragCurrentX != null) {
                            minOf(dragStartX!!, dragCurrentX!!) to maxOf(dragStartX!!, dragCurrentX!!)
                        } else null,
                        textMeasurer = textMeasurer,
                        tq = tq,
                    )
                }
            }
        }

        // Bottom X-axis caption
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Drag horizontally on any pane to zoom",
                fontSize = 10.sp,
                color = tq.text3,
            )
            Text(
                text = if (xUnit.isNotBlank() && !xAxisLabel.equals(xUnit, ignoreCase = true)) "$xAxisLabel ($xUnit)" else xAxisLabel,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
                color = tq.text2,
            )
            Text(
                text = if (zoomRange != null) {
                    "Zoomed: ${formatCompact(activeXRange.first)} – ${formatCompact(activeXRange.second)}"
                } else {
                    "Range: ${formatCompact(activeXRange.first)} – ${formatCompact(activeXRange.second)}"
                },
                fontSize = 10.sp,
                color = if (zoomRange != null) tq.amber else tq.text3,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CursorReadoutStrip(
    panes: List<PlotPaneSpec>,
    hoverX: Double?,
    xAxisLabel: String,
    xUnit: String,
    tq: TqColors,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(tq.plate1)
            .border(1.dp, tq.line, RoundedCornerShape(8.dp))
            .padding(horizontal = 12.dp, vertical = 6.dp)
            .testTag("plotter-cursor-strip"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        if (hoverX == null) {
            Text(
                text = "Hover over any chart to inspect synchronized values across all panes & overlaid pulls.",
                fontSize = 11.sp,
                color = tq.text3,
            )
            return
        }
        Text(
            text = "$xAxisLabel: ${formatCompact(hoverX)}${if (xUnit.isNotBlank()) " $xUnit" else ""}",
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            fontFamily = TqFonts.Mono,
            color = tq.amber,
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
            modifier = Modifier.weight(1f),
        ) {
            for (pane in panes) {
                for (trace in pane.traces) {
                    if (trace.label.isBlank()) continue
                    val v = interpolateTraceAtX(trace.points, hoverX) ?: continue
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Box(Modifier.size(7.dp).clip(CircleShape).background(trace.color))
                        Text(
                            text = "${trace.label}: ${formatCompact(v)}${if (trace.unit.isNotBlank()) " ${trace.unit}" else ""}",
                            fontSize = 11.sp,
                            fontFamily = TqFonts.Mono,
                            color = tq.text,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}

private fun computeYBounds(
    traces: List<PlotTrace>,
    bands: List<PlotBand>,
    xRange: Pair<Double, Double>,
    forceMinZero: Boolean,
): Pair<Double, Double> {
    var minY = if (forceMinZero) 0.0 else Double.POSITIVE_INFINITY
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
    if (!minY.isFinite() || !maxY.isFinite()) return 0.0 to 10.0
    if (maxY <= minY) return (minY - 1.0) to (maxY + 1.0)
    val pad = (maxY - minY) * 0.07
    val lo = if (forceMinZero) 0.0 else minY - pad
    return lo to (maxY + pad)
}

private fun DrawScope.drawInteractivePane(
    pane: PlotPaneSpec,
    xRange: Pair<Double, Double>,
    leftBounds: Pair<Double, Double>,
    rightBounds: Pair<Double, Double>?,
    leftMargin: Float,
    rightMargin: Float,
    topMargin: Float,
    bottomMargin: Float,
    showXLabels: Boolean,
    hoverX: Double?,
    dragRange: Pair<Double, Double>?,
    textMeasurer: TextMeasurer,
    tq: TqColors,
) {
    val plotW = (size.width - leftMargin - rightMargin).coerceAtLeast(1f)
    val plotH = (size.height - topMargin - bottomMargin).coerceAtLeast(1f)
    val xSpan = (xRange.second - xRange.first).coerceAtLeast(1e-9)
    val leftSpan = (leftBounds.second - leftBounds.first).coerceAtLeast(1e-9)
    val rightSpan = rightBounds?.let { (it.second - it.first).coerceAtLeast(1e-9) } ?: 1.0

    fun mapX(x: Double): Float = leftMargin + ((x - xRange.first) / xSpan).toFloat() * plotW
    fun mapLeftY(y: Double): Float = topMargin + plotH - ((y - leftBounds.first) / leftSpan).toFloat() * plotH
    fun mapRightY(y: Double): Float {
        val rb = rightBounds ?: return mapLeftY(y)
        return topMargin + plotH - ((y - rb.first) / rightSpan).toFloat() * plotH
    }

    val tickStyle = TextStyle(color = tq.text3, fontSize = 10.sp, fontFamily = TqFonts.Mono)
    val gridColor = tq.line
    val axisColor = tq.text3.copy(alpha = 0.55f)

    // X grid + ticks
    val xTicks = niceTickValues(xRange.first, xRange.second, targetCount = 7)
    for (tick in xTicks) {
        val px = mapX(tick)
        if (px < leftMargin - 1f || px > leftMargin + plotW + 1f) continue
        drawLine(gridColor, Offset(px, topMargin), Offset(px, topMargin + plotH), strokeWidth = 0.7f)
        if (showXLabels) {
            val layout = textMeasurer.measure(formatCompact(tick), tickStyle)
            val tx = (px - layout.size.width / 2f).coerceIn(leftMargin, size.width - rightMargin - layout.size.width)
            drawText(layout, topLeft = Offset(tx, topMargin + plotH + 4f))
        }
    }

    // Left Y grid + ticks
    val leftTicks = niceTickValues(leftBounds.first, leftBounds.second, targetCount = 5)
    for (tick in leftTicks) {
        val py = mapLeftY(tick)
        if (py < topMargin - 1f || py > topMargin + plotH + 1f) continue
        drawLine(gridColor, Offset(leftMargin, py), Offset(leftMargin + plotW, py), strokeWidth = 0.7f)
        val layout = textMeasurer.measure(formatCompact(tick), tickStyle)
        drawText(
            layout,
            topLeft = Offset((leftMargin - layout.size.width - 6f).coerceAtLeast(2f), py - layout.size.height / 2f),
        )
    }

    // Optional Right Y ticks
    if (rightBounds != null) {
        val rightTicks = niceTickValues(rightBounds.first, rightBounds.second, targetCount = 5)
        for (tick in rightTicks) {
            val py = mapRightY(tick)
            if (py < topMargin - 1f || py > topMargin + plotH + 1f) continue
            val layout = textMeasurer.measure(formatCompact(tick), tickStyle)
            drawText(
                layout,
                topLeft = Offset(leftMargin + plotW + 6f, py - layout.size.height / 2f),
            )
        }
    }

    // Plot border axes
    drawLine(axisColor, Offset(leftMargin, topMargin), Offset(leftMargin, topMargin + plotH), strokeWidth = 1f)
    drawLine(axisColor, Offset(leftMargin, topMargin + plotH), Offset(leftMargin + plotW, topMargin + plotH), strokeWidth = 1f)
    if (rightBounds != null) {
        drawLine(axisColor, Offset(leftMargin + plotW, topMargin), Offset(leftMargin + plotW, topMargin + plotH), strokeWidth = 1f)
    }

    // Clipped plot interior
    clipRect(left = leftMargin, top = topMargin, right = leftMargin + plotW, bottom = topMargin + plotH) {
        // Optional vertical reference lines (e.g. 5252 RPM crossing on imperial Dyno)
        val refDash = PathEffect.dashPathEffect(floatArrayOf(6f, 6f))
        for ((refX, refLabel) in pane.verticalReferenceX) {
            if (refX in xRange.first..xRange.second) {
                val rx = mapX(refX)
                drawLine(tq.text3.copy(alpha = 0.45f), Offset(rx, topMargin), Offset(rx, topMargin + plotH), 1f, pathEffect = refDash)
                val layout = textMeasurer.measure(refLabel, tickStyle)
                val labelTop = (topMargin + plotH - layout.size.height - 6f).coerceAtLeast(topMargin + 13f)
                drawText(layout, topLeft = Offset((rx + 4f).coerceAtMost(leftMargin + plotW - layout.size.width - 2f), labelTop))
            }
        }

        // Knock markers along top strip
        if (pane.knockMarkersX.isNotEmpty()) {
            val knockColor = tq.coral.copy(alpha = 0.7f)
            for (kx in pane.knockMarkersX) {
                if (kx in xRange.first..xRange.second) {
                    val px = mapX(kx)
                    drawLine(knockColor, Offset(px, topMargin), Offset(px, topMargin + 8f), strokeWidth = 1.6f)
                }
            }
        }

        // Shaded ±1σ confidence bands (drawn behind traces)
        for (band in pane.bands) {
            val nPts = minOf(band.lower.size, band.upper.size)
            if (nPts < 2) continue
            val yMapper = if (band.useRightAxis && rightBounds != null) ::mapRightY else ::mapLeftY
            val poly = Path()
            poly.moveTo(mapX(band.upper[0].first), yMapper(band.upper[0].second))
            for (i in 1 until nPts) {
                poly.lineTo(mapX(band.upper[i].first), yMapper(band.upper[i].second))
            }
            for (i in nPts - 1 downTo 0) {
                poly.lineTo(mapX(band.lower[i].first), yMapper(band.lower[i].second))
            }
            poly.close()
            drawPath(poly, color = band.color.copy(alpha = 0.16f))
        }

        // Traces (decimated to pixel buckets when dense so 20k+ row logs render smoothly with zero dropped peaks)
        val bucketCount = (plotW / 1.5f).toInt().coerceIn(200, 1400)
        for (trace in pane.traces) {
            if (trace.points.isEmpty()) continue
            val visible = trace.points.filter { (x, y) ->
                x.isFinite() && y.isFinite() && x >= xRange.first - xSpan * 0.02 && x <= xRange.second + xSpan * 0.02
            }
            if (visible.size < 2) continue
            val drawn = decimateMinMax(visible, bucketCount)
            val path = Path()
            val yMapper = if (trace.useRightAxis && rightBounds != null) ::mapRightY else ::mapLeftY
            path.moveTo(mapX(drawn[0].first), yMapper(drawn[0].second))
            for (i in 1 until drawn.size) {
                path.lineTo(mapX(drawn[i].first), yMapper(drawn[i].second))
            }
            val dash = if (trace.dashed) PathEffect.dashPathEffect(floatArrayOf(12f, 8f)) else null
            drawPath(path, trace.color, style = Stroke(width = trace.strokeWidth, pathEffect = dash))
        }

        // Drag-zoom selection band
        if (dragRange != null && dragRange.second > dragRange.first) {
            val x0 = mapX(dragRange.first)
            val x1 = mapX(dragRange.second)
            drawRect(
                color = tq.violet.copy(alpha = 0.22f),
                topLeft = Offset(x0, topMargin),
                size = Size((x1 - x0).coerceAtLeast(1f), plotH),
            )
            drawLine(tq.violet, Offset(x0, topMargin), Offset(x0, topMargin + plotH), strokeWidth = 1.2f)
            drawLine(tq.violet, Offset(x1, topMargin), Offset(x1, topMargin + plotH), strokeWidth = 1.2f)
        }

        // Synchronized hover crosshair + dot markers
        if (hoverX != null && hoverX in xRange.first..xRange.second) {
            val hx = mapX(hoverX)
            drawLine(
                color = tq.amber.copy(alpha = 0.75f),
                start = Offset(hx, topMargin),
                end = Offset(hx, topMargin + plotH),
                strokeWidth = 1.2f,
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(5f, 4f)),
            )
            for (trace in pane.traces) {
                if (trace.label.isBlank()) continue
                val hy = interpolateTraceAtX(trace.points, hoverX) ?: continue
                val yMapper = if (trace.useRightAxis && rightBounds != null) ::mapRightY else ::mapLeftY
                val py = yMapper(hy)
                drawCircle(tq.bg, radius = 5f, center = Offset(hx, py))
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
    // Only snap to nearest point if within 2% of total X span
    val xMin = points.minOf { it.first }
    val xMax = points.maxOf { it.first }
    val tol = ((xMax - xMin) * 0.02).coerceAtLeast(1e-6)
    return if (bestDist <= tol) bestVal else null
}

private fun formatCompact(v: Double): String {
    if (!v.isFinite()) return ""
    val clean = if (abs(v) < 1e-9) 0.0 else v
    val a = abs(clean)
    val pattern = when {
        a >= 1000.0 -> "0"
        a >= 100.0 -> "0.#"
        a >= 10.0 -> "0.#"
        else -> "0.##"
    }
    return DecimalFormat(pattern, DecimalFormatSymbols(Locale.US)).format(clean)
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
