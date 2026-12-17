package ui.screens.plotter

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import domain.model.logplotter.*
import kotlinx.coroutines.launch
import ui.components.tq.Kicker
import ui.components.tq.Plate
import ui.components.tq.PlateVariant
import ui.theme.TqColors
import ui.theme.TqFonts
import ui.theme.TqTheme

/**
 * Two-column categorized channel picker anchored directly inside the chart plate (`PlotterPicker`
 * design):
 * - Header: `Pane N · left/right axis`, live selection/match count, `Clear axis`, `Done`
 * - Pill search input filtering symbol, alias, unit, and category
 * - Left `196.dp` category rail (`All channels`, `On this axis`, + all 11 tuning categories)
 * - Right scrollable list with sticky category headers (`All` / `None`), collapsible cylinder
 *   family rows (`dwkrz_1–6`), real 56×18dp waveform sparklines, other-axis location tags, and units
 */
@Composable
internal fun BoxScope.PaneChannelPickerOverlay(
    paneIndex: Int,
    useRightAxis: Boolean,
    paneCount: Int,
    paneConfigs: List<PlotPaneConfig>,
    catalog: List<PlotParameterDescriptor>,
    sparklineProvider: (String) -> FloatArray?,
    onToggleChannels: (paneIndex: Int, useRightAxis: Boolean, channelIds: List<String>, force: Boolean?) -> Unit,
    onDismiss: () -> Unit,
) {
    val tq = TqTheme.colors
    val pane = paneConfigs.getOrNull(paneIndex) ?: return
    val currentIds = if (useRightAxis) pane.rightChannelIds else pane.leftChannelIds
    val currentSet = remember(currentIds) { currentIds.toSet() }

    var query by remember(paneIndex, useRightAxis) { mutableStateOf("") }
    // Category selection: "all", "sel", or LogChannelCategory.name
    var activeCatKey by remember(paneIndex, useRightAxis) { mutableStateOf("all") }
    var expandedFamilies by remember(paneIndex, useRightAxis) { mutableStateOf<Set<String>>(emptySet()) }

    val matchingPool = remember(catalog, query) {
        if (query.trim().isEmpty()) catalog
        else LogChannelCatalog.search(catalog, query)
    }

    val shownChannels = remember(matchingPool, activeCatKey, currentSet) {
        when (activeCatKey) {
            "all" -> matchingPool
            "sel" -> matchingPool.filter { it.id in currentSet }
            else -> {
                val cat = LogChannelCategory.entries.firstOrNull { it.name == activeCatKey }
                if (cat != null) matchingPool.filter { it.category == cat } else matchingPool
            }
        }
    }

    // Build flat section + family + channel rows for LazyColumn
    val rows: List<PickerRow> = remember(matchingPool, shownChannels, activeCatKey, currentSet, expandedFamilies, query) {
        val out = mutableListOf<PickerRow>()
        fun appendSection(key: String, title: String, list: List<PlotParameterDescriptor>) {
            if (list.isEmpty()) return
            val allIds = list.map { it.id }
            val onCount = allIds.count { it in currentSet }
            out += PickerRow.SectionHeader(key, title, onCount, allIds)
            val seenFam = HashSet<String>()
            for (c in list) {
                val fam = c.family
                val members = if (fam != null) list.filter { it.family == fam } else emptyList()
                if (fam != null && members.size >= 3) {
                    if (!seenFam.add(fam)) continue
                    val memIds = members.map { it.id }
                    val memOn = memIds.count { it in currentSet }
                    val isOpen = fam in expandedFamilies
                    out += PickerRow.FamilyRow(
                        sectionKey = key,
                        family = fam,
                        members = members,
                        onCount = memOn,
                        expanded = isOpen,
                    )
                    if (isOpen) {
                        for (m in members) {
                            out += PickerRow.ChannelRow(key, m, indented = true)
                        }
                    }
                } else {
                    out += PickerRow.ChannelRow(key, c, indented = false)
                }
            }
        }

        when (activeCatKey) {
            "sel" -> appendSection("sel", "On this axis", shownChannels)
            "all" -> {
                if (query.trim().isEmpty()) {
                    val onAxis = catalog.filter { it.id in currentSet }
                    if (onAxis.isNotEmpty()) appendSection("sel", "On this axis", onAxis)
                }
                for ((cat, inCategory) in LogChannelCatalog.groupByCategory(matchingPool)) {
                    appendSection(cat.name, cat.label, inCategory)
                }
            }
            else -> {
                val cat = LogChannelCategory.entries.firstOrNull { it.name == activeCatKey }
                if (cat != null) appendSection(cat.name, cat.label, shownChannels)
            }
        }
        out
    }

    val alignBottom = paneCount > 1 && paneIndex > (paneCount - 1) / 2
    val alignment = when {
        !useRightAxis && !alignBottom -> Alignment.TopStart
        useRightAxis && !alignBottom -> Alignment.TopEnd
        !useRightAxis && alignBottom -> Alignment.BottomStart
        else -> Alignment.BottomEnd
    }

    // Subtle click-outside scrim inside the chart plate
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.25f))
            .clickable(onClick = onDismiss),
    )

    Box(
        modifier = Modifier
            .align(alignment)
            .padding(
                start = if (!useRightAxis) 20.dp else 14.dp,
                end = if (useRightAxis) 20.dp else 14.dp,
                top = if (!alignBottom) 36.dp else 14.dp,
                bottom = if (alignBottom) 42.dp else 14.dp,
            )
            .widthIn(max = 580.dp)
            .fillMaxWidth()
            .heightIn(min = 340.dp, max = 500.dp)
            .shadow(24.dp, RoundedCornerShape(14.dp))
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent()
                        event.changes.forEach { it.consume() }
                    }
                }
            }
            .testTag("plotter-picker-popup"),
    ) {
        Plate(
            variant = PlateVariant.Highlighted,
            contentPadding = PaddingValues(0.dp),
            modifier = Modifier.fillMaxSize(),
        ) {
            // 1. Header
            Row(
                modifier = Modifier.fillMaxWidth().padding(start = 18.dp, end = 16.dp, top = 12.dp, bottom = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Pane ${paneIndex + 1} · ${if (useRightAxis) "right axis" else "left axis"}",
                        fontFamily = TqFonts.Display,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 16.sp,
                        color = tq.text,
                    )
                    Text(
                        text = "${currentIds.size} on this axis · showing ${shownChannels.size} of ${catalog.size}",
                        fontSize = 11.5.sp,
                        color = tq.text3,
                    )
                }
                if (currentIds.isNotEmpty()) {
                    Text(
                        text = "Clear axis",
                        fontSize = 12.sp,
                        fontFamily = TqFonts.Mono,
                        fontWeight = FontWeight.SemiBold,
                        color = tq.amber,
                        modifier = Modifier
                            .clickable { onToggleChannels(paneIndex, useRightAxis, currentIds, false) }
                            .testTag("plotter-picker-clear"),
                    )
                }
                Box(
                    modifier = Modifier
                        .height(34.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .border(1.dp, tq.outlineBorder, RoundedCornerShape(999.dp))
                        .clickable(onClick = onDismiss)
                        .padding(horizontal = 16.dp)
                        .testTag("plotter-picker-done"),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "DONE",
                        fontSize = 11.5.sp,
                        fontFamily = TqFonts.Mono,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 1.2.sp,
                        color = tq.text,
                    )
                }
            }

            // 2. Pill search bar
            Box(modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 12.dp)) {
                PillSearchField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = "Symbol, name, unit or category",
                    focusedBorder = true,
                    testTag = "plotter-picker-search",
                    tq = tq,
                )
            }

            HorizontalDivider(color = tq.line)

            // 3. Two-Column Body: Left Category Rail (196dp) + Right Checkbox & Sparkline List
            Row(modifier = Modifier.weight(1f).fillMaxWidth()) {
                // Left Category Rail
                Column(
                    modifier = Modifier
                        .width(178.dp)
                        .fillMaxHeight()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 6.dp, vertical = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    CategoryRailRow(
                        label = "All channels",
                        count = matchingPool.size,
                        selected = activeCatKey == "all",
                        testTag = "plotter-picker-cat-ALL",
                        onClick = { activeCatKey = "all" },
                        tq = tq,
                    )
                    CategoryRailRow(
                        label = "On this axis",
                        count = currentIds.size,
                        selected = activeCatKey == "sel",
                        testTag = "plotter-picker-cat-SEL",
                        onClick = { activeCatKey = "sel" },
                        tq = tq,
                    )
                    Spacer(Modifier.height(4.dp))
                    LogChannelCategory.entries.forEach { cat ->
                        val cnt = matchingPool.count { it.category == cat }
                        if (cnt > 0 || catalog.any { it.category == cat }) {
                            CategoryRailRow(
                                label = cat.label,
                                count = cnt,
                                selected = activeCatKey == cat.name,
                                testTag = "plotter-picker-cat-${cat.name}",
                                onClick = { activeCatKey = cat.name },
                                tq = tq,
                            )
                        }
                    }
                }

                // Vertical hairline divider
                Box(modifier = Modifier.width(1.dp).fillMaxHeight().background(tq.line))

                // Right Channel List
                if (rows.isEmpty()) {
                    Box(modifier = Modifier.weight(1f).fillMaxHeight().padding(16.dp), contentAlignment = Alignment.TopStart) {
                        Text(
                            text = if (catalog.isEmpty()) "Load a log to browse channels." else "No channel matches \"$query\".",
                            fontSize = 13.sp,
                            color = tq.text2,
                        )
                    }
                } else {
                    LazyColumn(modifier = Modifier.weight(1f).fillMaxHeight()) {
                        items(
                            items = rows,
                            key = { row ->
                                when (row) {
                                    is PickerRow.SectionHeader -> "sec:${row.key}"
                                    is PickerRow.FamilyRow -> "fam:${row.sectionKey}:${row.family}"
                                    is PickerRow.ChannelRow -> "ch:${row.sectionKey}:${row.descriptor.id}"
                                }
                            },
                        ) { row ->
                            when (row) {
                                is PickerRow.SectionHeader -> {
                                    CategoryHeaderRow(
                                        title = row.title,
                                        onCount = row.onCount,
                                        total = row.channelIds.size,
                                        tq = tq,
                                    ) {
                                        Text(
                                            text = "All",
                                            fontSize = 11.5.sp,
                                            fontFamily = TqFonts.Mono,
                                            fontWeight = FontWeight.SemiBold,
                                            color = tq.amber,
                                            modifier = Modifier
                                                .clickable { onToggleChannels(paneIndex, useRightAxis, row.channelIds, true) }
                                                .testTag("plotter-picker-group-all-${row.key}"),
                                        )
                                        Text(
                                            text = "None",
                                            fontSize = 11.5.sp,
                                            fontFamily = TqFonts.Mono,
                                            fontWeight = FontWeight.SemiBold,
                                            color = tq.amber,
                                            modifier = Modifier
                                                .clickable { onToggleChannels(paneIndex, useRightAxis, row.channelIds, false) }
                                                .testTag("plotter-picker-group-none-${row.key}"),
                                        )
                                    }
                                }

                                is PickerRow.FamilyRow -> {
                                    val memberIds = row.members.map { it.id }
                                    val allOn = row.onCount == memberIds.size
                                    val someOn = row.onCount > 0
                                    val sample = row.members.first()
                                    val spark = remember(sample.id) { sparklineProvider(sample.id) }
                                    val sub = buildString {
                                        append(sample.familyAlias ?: sample.alias)
                                        if (someOn && !allOn) append(" · ${row.onCount} of ${memberIds.size} on")
                                    }
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .heightIn(min = 40.dp)
                                            .drawBehind {
                                                drawLine(tq.rowLine, Offset(0f, 0f), Offset(size.width, 0f), strokeWidth = 1f)
                                            }
                                            .clickable { onToggleChannels(paneIndex, useRightAxis, memberIds, !allOn) }
                                            .padding(start = 14.dp, end = 8.dp, top = 4.dp, bottom = 4.dp)
                                            .testTag("plotter-picker-fam-${row.family}"),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        ChannelCheckbox(
                                            checked = allOn,
                                            onCheckedChange = { onToggleChannels(paneIndex, useRightAxis, memberIds, !allOn) },
                                            tq = tq,
                                        )
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = "${row.family}_1–${memberIds.size}",
                                                fontSize = 12.sp,
                                                fontFamily = TqFonts.Mono,
                                                fontWeight = FontWeight.SemiBold,
                                                color = tq.text,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            if (sub.isNotBlank()) {
                                                Text(sub, fontSize = 11.sp, color = tq.text3, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            }
                                        }
                                        MiniSparkline(points = spark, color = if (someOn) tq.violet else tq.text3.copy(alpha = 0.6f))
                                        Text(
                                            text = sample.unit,
                                            fontSize = 10.5.sp,
                                            fontFamily = TqFonts.Mono,
                                            color = tq.text3,
                                            modifier = Modifier.width(38.dp),
                                            maxLines = 1,
                                        )
                                        Box(
                                            modifier = Modifier
                                                .size(22.dp)
                                                .clip(CircleShape)
                                                .clickable {
                                                    expandedFamilies = if (row.expanded) expandedFamilies - row.family else expandedFamilies + row.family
                                                }
                                                .testTag("plotter-picker-fam-expand-${row.family}"),
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Text(
                                                text = if (row.expanded) "▾" else "▸",
                                                fontSize = 12.sp,
                                                fontFamily = TqFonts.Mono,
                                                color = tq.text2,
                                            )
                                        }
                                    }
                                }

                                is PickerRow.ChannelRow -> {
                                    val c = row.descriptor
                                    val checked = c.id in currentSet
                                    val loc = LogChannelCatalog.locateChannel(c.id, paneConfigs)
                                    val otherLocText = if (loc != null && !(loc.first == paneIndex && loc.second == useRightAxis)) {
                                        formatPaneAxis(loc.first, loc.second)
                                    } else ""
                                    val spark = remember(c.id) { sparklineProvider(c.id) }

                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .heightIn(min = 40.dp)
                                            .drawBehind {
                                                drawLine(tq.rowLine, Offset(0f, 0f), Offset(size.width, 0f), strokeWidth = 1f)
                                            }
                                            .clickable { onToggleChannels(paneIndex, useRightAxis, listOf(c.id), null) }
                                            .padding(start = if (row.indented) 36.dp else 14.dp, end = 12.dp, top = 4.dp, bottom = 4.dp)
                                            .testTag("plotter-picker-item-${c.id}"),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        ChannelCheckbox(
                                            checked = checked,
                                            onCheckedChange = { onToggleChannels(paneIndex, useRightAxis, listOf(c.id), null) },
                                            tq = tq,
                                        )
                                        ChannelNameBlock(descriptor = c, tq = tq, modifier = Modifier.weight(1f))
                                        if (otherLocText.isNotEmpty()) {
                                            Text(otherLocText, fontSize = 10.sp, fontFamily = TqFonts.Mono, color = tq.text3, maxLines = 1)
                                        }
                                        MiniSparkline(points = spark, color = if (checked) tq.violet else tq.text3.copy(alpha = 0.6f))
                                        Text(
                                            text = c.unit,
                                            fontSize = 10.5.sp,
                                            fontFamily = TqFonts.Mono,
                                            color = tq.text3,
                                            modifier = Modifier.width(38.dp),
                                            maxLines = 1,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private sealed interface PickerRow {
    data class SectionHeader(val key: String, val title: String, val onCount: Int, val channelIds: List<String>) : PickerRow
    data class FamilyRow(val sectionKey: String, val family: String, val members: List<PlotParameterDescriptor>, val onCount: Int, val expanded: Boolean) : PickerRow
    data class ChannelRow(val sectionKey: String, val descriptor: PlotParameterDescriptor, val indented: Boolean) : PickerRow
}

@Composable
private fun CategoryRailRow(
    label: String,
    count: Int,
    selected: Boolean,
    testTag: String,
    onClick: () -> Unit,
    tq: TqColors,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(26.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(if (selected) tq.violetFill else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp)
            .testTag(testTag),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = label,
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            color = if (selected) tq.text else tq.text2,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = count.toString(),
            fontSize = 10.5.sp,
            fontFamily = TqFonts.Mono,
            color = tq.text3,
        )
    }
}

/** 56×18dp waveform sparkline preview matching Claude Design's `PlotterPicker`. */
@Composable
private fun MiniSparkline(points: FloatArray?, color: Color) {
    Canvas(modifier = Modifier.width(56.dp).height(18.dp)) {
        if (points == null || points.size < 2) return@Canvas
        val path = Path()
        val w = size.width
        val h = size.height
        for (i in points.indices) {
            val x = (i.toFloat() / (points.size - 1)) * w
            val y = (h - 2f) - points[i].coerceIn(0f, 1f) * (h - 4f)
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        drawPath(path, color = color, style = Stroke(width = 1.3f))
    }
}

/**
 * Command-bar channel dropdown (replaces the former search field):
 * - A pill trigger, `Channels  N of M ▾` (N on the plot, M in the catalog), in the footprint of the old search field
 * - A popup with a text filter on top (symbol, alias, unit, category), focused when it opens, and below
 *   it every channel grouped under category headers; each row has a checkbox that is checked when the
 *   channel is on any pane, plus its unit and `On P2 · left` (current) or `→ P2 · left` (destination)
 * - The `ADD TO` target matrix (`Auto, by unit`, `P1..P4` left/right, `+ New pane`) beside the list;
 *   a toggle goes through [onToggleFromSearch] with the resolved target
 * - Keyboard: `↑`/`↓` move through the visible rows, `Enter` (and `Space` while the filter is empty)
 *   toggles, `Esc` or a click outside closes
 */
@Composable
internal fun CommandBarChannelDropdown(
    catalog: List<PlotParameterDescriptor>,
    catalogById: Map<String, PlotParameterDescriptor>,
    paneConfigs: List<PlotPaneConfig>,
    onToggleFromSearch: (descriptor: PlotParameterDescriptor, target: ChannelTargetAxis) -> Unit,
    onOpened: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val tq = TqTheme.colors
    var open by remember { mutableStateOf(false) }
    var target by remember { mutableStateOf<ChannelTargetAxis>(ChannelTargetAxis.Auto) }
    val plotted = remember(paneConfigs) { plottedChannelIds(paneConfigs) }
    val onPlotCount = remember(catalog, plotted) { catalog.count { it.id in plotted } }

    fun resolveFor(desc: PlotParameterDescriptor): ChannelTargetAxis = when (val t = target) {
        ChannelTargetAxis.Auto -> LogChannelCatalog.autoTargetAxis(desc, paneConfigs, catalogById)
        ChannelTargetAxis.NewPane -> if (paneConfigs.size < 4) ChannelTargetAxis.NewPane else ChannelTargetAxis.PaneAxis((paneConfigs.size - 1).coerceAtLeast(0), true)
        is ChannelTargetAxis.PaneAxis -> ChannelTargetAxis.PaneAxis(t.paneIndex.coerceIn(0, (paneConfigs.size - 1).coerceAtLeast(0)), t.useRightAxis)
    }

    Box(modifier = modifier) {
        ChannelDropdownTrigger(
            onPlotCount = onPlotCount,
            catalogSize = catalog.size,
            open = open,
            tq = tq,
            onClick = {
                open = !open
                if (open) onOpened()
            },
        )

        if (open) {
            val popupOffsetY = with(LocalDensity.current) { 42.dp.roundToPx() }
            Popup(
                alignment = Alignment.TopStart,
                offset = IntOffset(0, popupOffsetY),
                onDismissRequest = { open = false },
                properties = PopupProperties(focusable = true),
            ) {
                ChannelDropdownPopup(
                    catalog = catalog,
                    catalogById = catalogById,
                    paneConfigs = paneConfigs,
                    plotted = plotted,
                    target = target,
                    onTargetChange = { target = it },
                    resolveTarget = ::resolveFor,
                    onToggle = onToggleFromSearch,
                    onClose = { open = false },
                    tq = tq,
                )
            }
        }
    }
}

private fun plottedChannelIds(paneConfigs: List<PlotPaneConfig>): Set<String> =
    paneConfigs.flatMapTo(HashSet()) { it.leftChannelIds + it.rightChannelIds }

/**
 * Pill trigger of the channel dropdown, same 38dp footprint as the search field it replaces. It draws
 * `Channels  N of M`; assistive tech reads `Channels, N of M on plot`.
 */
@Composable
private fun ChannelDropdownTrigger(
    onPlotCount: Int,
    catalogSize: Int,
    open: Boolean,
    tq: TqColors,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(999.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(38.dp)
            .clip(shape)
            .background(if (open) tq.violetFill else Color.Transparent)
            .border(1.dp, if (open) tq.violet else tq.outlineBorder, shape)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics {
                contentDescription = "Channels, $onPlotCount of $catalogSize on plot"
                stateDescription = if (open) "Expanded" else "Collapsed"
            }
            .padding(start = 14.dp, end = 10.dp)
            .testTag("plotter-channel-dropdown"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(text = "Channels", fontSize = 13.sp, fontWeight = FontWeight.Medium, color = tq.text, maxLines = 1)
        Text(
            text = "$onPlotCount of $catalogSize",
            fontSize = 11.5.sp,
            fontFamily = TqFonts.Mono,
            color = tq.text3,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Icon(Icons.Default.ArrowDropDown, contentDescription = null, tint = tq.text2, modifier = Modifier.size(18.dp))
    }
}

private sealed interface DropdownRow {
    data class Header(val category: LogChannelCategory, val onPlot: Int, val total: Int) : DropdownRow
    data class Channel(val match: RankedChannelMatch) : DropdownRow
}

private fun dropdownRowKey(row: DropdownRow): String = when (row) {
    is DropdownRow.Header -> "cat:${row.category.name}"
    is DropdownRow.Channel -> "ch:${row.match.descriptor.id}"
}

/** Category sections of [matches] in category order, each followed by its channels in match order. */
private fun buildDropdownRows(matches: List<RankedChannelMatch>, plotted: Set<String>): List<DropdownRow> {
    val matchById = matches.associateBy { it.descriptor.id }
    return buildList {
        for ((category, inCategory) in LogChannelCatalog.groupByCategory(matches.map { it.descriptor })) {
            add(DropdownRow.Header(category, inCategory.count { it.id in plotted }, inCategory.size))
            inCategory.forEach { add(DropdownRow.Channel(matchById.getValue(it.id))) }
        }
    }
}

@Composable
private fun ChannelDropdownPopup(
    catalog: List<PlotParameterDescriptor>,
    catalogById: Map<String, PlotParameterDescriptor>,
    paneConfigs: List<PlotPaneConfig>,
    plotted: Set<String>,
    target: ChannelTargetAxis,
    onTargetChange: (ChannelTargetAxis) -> Unit,
    resolveTarget: (PlotParameterDescriptor) -> ChannelTargetAxis,
    onToggle: (PlotParameterDescriptor, ChannelTargetAxis) -> Unit,
    onClose: () -> Unit,
    tq: TqColors,
) {
    var query by remember { mutableStateOf("") }
    var highlightedIndex by remember { mutableStateOf(0) }
    val focusRequester = remember { FocusRequester() }
    val listState = rememberLazyListState()
    val scope = rememberCoroutineScope()

    val matches = remember(catalog, query) { LogChannelCatalog.searchRanked(catalog, query) }
    val rows = remember(matches, plotted) { buildDropdownRows(matches, plotted) }
    // Position of each channel row inside `rows`; the highlight moves over channels, not headers.
    val channelPositions = remember(rows) { rows.indices.filter { rows[it] is DropdownRow.Channel } }
    val safeHighlight = highlightedIndex.coerceIn(0, (channelPositions.size - 1).coerceAtLeast(0))

    fun channelAt(index: Int): PlotParameterDescriptor? =
        channelPositions.getOrNull(index)?.let { (rows[it] as DropdownRow.Channel).match.descriptor }

    fun toggle(descriptor: PlotParameterDescriptor) = onToggle(descriptor, resolveTarget(descriptor))

    LaunchedEffect(Unit) { focusRequester.requestFocus() }

    /** Moves the highlight to [index] and scrolls it into view when the keyboard took it off screen. */
    fun moveHighlight(index: Int) {
        highlightedIndex = index
        val position = channelPositions.getOrNull(index) ?: return
        scope.launch {
            val info = listState.layoutInfo
            val shown = info.visibleItemsInfo.firstOrNull { it.index == position }
            val fullyVisible = shown != null &&
                shown.offset >= info.viewportStartOffset &&
                shown.offset + shown.size <= info.viewportEndOffset
            if (!fullyVisible) {
                // Land on the category header when the highlight is a category's first channel.
                val firstInCategory = position > 0 && rows[position - 1] is DropdownRow.Header
                listState.scrollToItem(if (firstInCategory) position - 1 else position)
            }
        }
    }

    val highlightedChannel = channelAt(safeHighlight)
    val highlightedLocation = highlightedChannel?.let { LogChannelCatalog.locateChannel(it.id, paneConfigs) }
    val autoSuggested = if (target == ChannelTargetAxis.Auto && highlightedChannel != null && highlightedLocation == null) {
        LogChannelCatalog.autoTargetAxis(highlightedChannel, paneConfigs, catalogById)
    } else null

    Box(
        modifier = Modifier
            .width(560.dp)
            .shadow(24.dp, RoundedCornerShape(14.dp))
            .onPreviewKeyEvent { event ->
                if (event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
                    onClose()
                    true
                } else false
            }
            .testTag("plotter-channel-dropdown-popup"),
    ) {
        Plate(
            variant = PlateVariant.Highlighted,
            contentPadding = PaddingValues(0.dp),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Box(modifier = Modifier.fillMaxWidth().padding(12.dp)) {
                PillSearchField(
                    value = query,
                    onValueChange = {
                        // A leading space never narrows the filter, so it is not kept: it also keeps
                        // the Space that toggles a row from landing in an empty field.
                        query = it.trimStart()
                        highlightedIndex = 0
                        scope.launch { listState.scrollToItem(0) }
                    },
                    placeholder = "Filter by symbol, name, unit or category",
                    focusedBorder = true,
                    testTag = "plotter-channel-dropdown-filter",
                    accessibilityLabel = "Filter channels",
                    focusRequester = focusRequester,
                    onKeyEvent = { event ->
                        if (event.type != KeyEventType.KeyDown) return@PillSearchField false
                        val last = (channelPositions.size - 1).coerceAtLeast(0)
                        when (event.key) {
                            Key.DirectionDown -> {
                                moveHighlight((safeHighlight + 1).coerceAtMost(last))
                                true
                            }
                            Key.DirectionUp -> {
                                moveHighlight((safeHighlight - 1).coerceAtLeast(0))
                                true
                            }
                            Key.Enter, Key.NumPadEnter -> {
                                channelAt(safeHighlight)?.let(::toggle)
                                true
                            }
                            // Space is part of a multi-word filter, so it toggles only while the filter is empty.
                            Key.Spacebar -> if (query.isEmpty()) {
                                channelAt(safeHighlight)?.let(::toggle)
                                true
                            } else false
                            else -> false
                        }
                    },
                    tq = tq,
                )
            }
            HorizontalDivider(color = tq.line)

            Row(modifier = Modifier.fillMaxWidth().height(380.dp)) {
                Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
                    if (rows.isEmpty()) {
                        Text(
                            text = if (catalog.isEmpty()) "Load a log to browse channels." else "No channel matches \"${query.trim()}\".",
                            fontSize = 13.sp,
                            color = tq.text2,
                            modifier = Modifier.padding(16.dp).testTag("plotter-channel-dropdown-empty"),
                        )
                    } else {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier.fillMaxSize().testTag("plotter-channel-dropdown-list"),
                        ) {
                            items(items = rows, key = ::dropdownRowKey) { row ->
                                when (row) {
                                    is DropdownRow.Header -> CategoryHeaderRow(
                                        title = row.category.label,
                                        onCount = row.onPlot,
                                        total = row.total,
                                        tq = tq,
                                        modifier = Modifier.testTag("plotter-channel-dropdown-cat-${row.category.name}"),
                                    )
                                    is DropdownRow.Channel -> {
                                        val descriptor = row.match.descriptor
                                        val existing = LogChannelCatalog.locateChannel(descriptor.id, paneConfigs)
                                        val destination = if (existing == null) resolveTarget(descriptor) else null
                                        DropdownChannelRow(
                                            match = row.match,
                                            checked = existing != null,
                                            location = channelLocationLabel(existing, destination),
                                            highlighted = channelAt(safeHighlight)?.id == descriptor.id,
                                            tq = tq,
                                            onToggle = {
                                                highlightedIndex = channelPositions.indexOfFirst {
                                                    (rows[it] as DropdownRow.Channel).match.descriptor.id == descriptor.id
                                                }.coerceAtLeast(0)
                                                toggle(descriptor)
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                Box(modifier = Modifier.width(1.dp).fillMaxHeight().background(tq.line))

                AddToTargetMatrix(
                    paneConfigs = paneConfigs,
                    catalogById = catalogById,
                    target = target,
                    autoSuggested = autoSuggested,
                    onTargetChange = onTargetChange,
                    tq = tq,
                )
            }

            HorizontalDivider(color = tq.line)
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Text("↑↓ move", fontSize = 10.5.sp, fontFamily = TqFonts.Mono, color = tq.text3)
                Text("Enter toggles · Space when the filter is empty", fontSize = 10.5.sp, fontFamily = TqFonts.Mono, color = tq.text3)
                Spacer(Modifier.weight(1f))
                Text(
                    text = "Esc closes",
                    fontSize = 10.5.sp,
                    fontFamily = TqFonts.Mono,
                    color = tq.text2,
                    modifier = Modifier
                        .clickable(role = Role.Button, onClick = onClose)
                        .testTag("plotter-channel-dropdown-close"),
                )
            }
        }
    }
}

/** One channel row: checkbox (on any pane), name and description, unit, and `On P2 · left` or `→ P2 · left`. */
@Composable
private fun DropdownChannelRow(
    match: RankedChannelMatch,
    checked: Boolean,
    location: String,
    highlighted: Boolean,
    tq: TqColors,
    onToggle: () -> Unit,
) {
    val descriptor = match.descriptor
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 40.dp)
            .background(if (highlighted) tq.violetFill else Color.Transparent)
            .drawBehind {
                drawLine(tq.rowLine, Offset(0f, 0f), Offset(size.width, 0f), strokeWidth = 1f)
            }
            .toggleable(value = checked, role = Role.Checkbox, onValueChange = { onToggle() })
            .padding(horizontal = 14.dp, vertical = 4.dp)
            .testTag("plotter-channel-dropdown-item-${descriptor.id}"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        ChannelCheckbox(checked = checked, onCheckedChange = null, tq = tq)
        ChannelNameBlock(descriptor = descriptor, tq = tq, modifier = Modifier.weight(1f), match = match)
        Column(horizontalAlignment = Alignment.End) {
            if (descriptor.unit.isNotBlank()) {
                Text(descriptor.unit, fontSize = 11.sp, fontFamily = TqFonts.Mono, color = tq.text3, maxLines = 1)
            }
            Text(
                text = location,
                fontSize = 10.sp,
                fontFamily = TqFonts.Mono,
                color = if (checked) tq.text2 else tq.text3,
                maxLines = 1,
            )
        }
    }
}

/** `On P2 · left` for a plotted channel, `→ P2 · left` / `→ New pane` for where a toggle would put it. */
private fun channelLocationLabel(existing: Pair<Int, Boolean>?, destination: ChannelTargetAxis?): String = when {
    existing != null -> "On ${formatPaneAxis(existing.first, existing.second)}"
    destination == ChannelTargetAxis.NewPane -> "→ New pane"
    destination is ChannelTargetAxis.PaneAxis -> "→ ${formatPaneAxis(destination.paneIndex, destination.useRightAxis)}"
    else -> ""
}

/** `P2 · left`: a pane axis as the pickers name it. */
private fun formatPaneAxis(paneIndex: Int, useRightAxis: Boolean): String =
    "P${paneIndex + 1} · ${if (useRightAxis) "right" else "left"}"

/** `ADD TO` matrix: `Auto, by unit`, a live `P1..P4` left/right unit grid with a dashed auto-hint, and `+ New pane`. */
@Composable
private fun AddToTargetMatrix(
    paneConfigs: List<PlotPaneConfig>,
    catalogById: Map<String, PlotParameterDescriptor>,
    target: ChannelTargetAxis,
    autoSuggested: ChannelTargetAxis?,
    onTargetChange: (ChannelTargetAxis) -> Unit,
    tq: TqColors,
) {
    fun axisUnitSummary(ids: List<String>): String {
        val units = ids.map { catalogById[it]?.unit?.ifBlank { "–" } ?: "–" }.distinct()
        return when {
            units.isEmpty() -> "Empty"
            units.size == 1 -> units[0]
            else -> "${units[0]} +${units.size - 1}"
        }
    }

    Column(
        modifier = Modifier.width(178.dp).fillMaxHeight().verticalScroll(rememberScrollState()).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Kicker("Add to")
        TargetCellButton(
            label = "Auto, by unit",
            description = "Add to: Auto, by unit",
            selected = target == ChannelTargetAxis.Auto,
            hinted = false,
            enabled = true,
            testTag = "plotter-target-auto",
            onClick = { onTargetChange(ChannelTargetAxis.Auto) },
            modifier = Modifier.fillMaxWidth(),
            tq = tq,
        )

        paneConfigs.forEachIndexed { pIdx, p ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = "P${pIdx + 1}",
                    fontSize = 10.sp,
                    fontFamily = TqFonts.Mono,
                    fontWeight = FontWeight.Bold,
                    color = tq.text3,
                    modifier = Modifier.width(20.dp),
                )
                for ((useRight, ids) in listOf(false to p.leftChannelIds, true to p.rightChannelIds)) {
                    val cell = ChannelTargetAxis.PaneAxis(pIdx, useRight)
                    val summary = axisUnitSummary(ids)
                    TargetCellButton(
                        label = summary,
                        description = "Add to: pane ${pIdx + 1}, ${if (useRight) "right" else "left"} axis, ${if (ids.isEmpty()) "empty" else summary}",
                        selected = target == cell,
                        hinted = autoSuggested == cell,
                        enabled = true,
                        testTag = "plotter-target-p$pIdx-${if (useRight) "R" else "L"}",
                        onClick = { onTargetChange(cell) },
                        modifier = Modifier.weight(1f),
                        tq = tq,
                    )
                }
            }
        }

        TargetCellButton(
            label = "+ New pane",
            description = "Add to: new pane",
            selected = target == ChannelTargetAxis.NewPane,
            hinted = autoSuggested == ChannelTargetAxis.NewPane,
            enabled = paneConfigs.size < 4,
            testTag = "plotter-target-new-pane",
            onClick = { onTargetChange(ChannelTargetAxis.NewPane) },
            modifier = Modifier.fillMaxWidth(),
            tq = tq,
        )
    }
}

/** Category section header shared by the pane picker and the channel dropdown: kicker, `on / total`, then [trailing] actions. */
@Composable
private fun CategoryHeaderRow(
    title: String,
    onCount: Int,
    total: Int,
    tq: TqColors,
    modifier: Modifier = Modifier,
    trailing: @Composable RowScope.() -> Unit = {},
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(30.dp)
            .background(tq.ink.copy(alpha = 0.05f))
            .semantics(mergeDescendants = true) { heading() }
            .padding(start = 14.dp, end = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Kicker(title)
        Text(
            text = "$onCount / $total",
            fontSize = 10.5.sp,
            fontFamily = TqFonts.Mono,
            color = tq.text3,
        )
        Spacer(Modifier.weight(1f))
        trailing()
    }
}

/** Violet checkbox used by every channel row; pass a null [onCheckedChange] when the row itself is the toggle. */
@Composable
private fun ChannelCheckbox(checked: Boolean, onCheckedChange: ((Boolean) -> Unit)?, tq: TqColors) {
    Checkbox(
        checked = checked,
        onCheckedChange = onCheckedChange,
        colors = CheckboxDefaults.colors(checkedColor = tq.violet, checkmarkColor = tq.onAccent),
        modifier = Modifier.size(16.dp),
    )
}

/**
 * Channel symbol (amber when derived) over its description. With a [match] the matched part of the
 * symbol, or of the description when the symbol did not match, gets a violet highlight.
 */
@Composable
private fun ChannelNameBlock(
    descriptor: PlotParameterDescriptor,
    tq: TqColors,
    modifier: Modifier = Modifier,
    match: RankedChannelMatch? = null,
) {
    val nameColor = if (descriptor.isDerived) tq.amber else tq.text
    val highlight = tq.violet.copy(alpha = 0.28f)
    Column(modifier = modifier) {
        Text(
            text = buildHighlightedText(descriptor.name, match?.symbolMatchStart ?: -1, match?.matchLength ?: 0, nameColor, nameColor, highlight),
            fontSize = 12.sp,
            fontFamily = TqFonts.Mono,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (descriptor.subtitle.isNotEmpty()) {
            val aliasStart = if (match != null && match.symbolMatchStart < 0) match.aliasMatchStart else -1
            Text(
                text = buildHighlightedText(descriptor.subtitle, aliasStart, match?.matchLength ?: 0, tq.text3, tq.text, highlight),
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private fun buildHighlightedText(
    text: String,
    matchStart: Int,
    matchLen: Int,
    normalColor: Color,
    hitColor: Color,
    hitBg: Color,
) = buildAnnotatedString {
    if (matchStart < 0 || matchLen <= 0 || matchStart >= text.length) {
        withStyle(SpanStyle(color = normalColor)) { append(text) }
        return@buildAnnotatedString
    }
    val end = (matchStart + matchLen).coerceAtMost(text.length)
    withStyle(SpanStyle(color = normalColor)) { append(text.substring(0, matchStart)) }
    withStyle(SpanStyle(color = hitColor, background = hitBg)) { append(text.substring(matchStart, end)) }
    withStyle(SpanStyle(color = normalColor)) { append(text.substring(end)) }
}

/** One `ADD TO` cell: a radio-style choice. [label] is what is drawn, [description] what assistive tech reads. */
@Composable
private fun TargetCellButton(
    label: String,
    description: String,
    selected: Boolean,
    hinted: Boolean,
    enabled: Boolean,
    testTag: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    tq: TqColors,
) {
    Box(
        modifier = modifier
            .height(26.dp)
            .background(if (selected) tq.violetFill else Color.Transparent)
            .then(
                when {
                    selected -> Modifier.border(1.dp, tq.violet)
                    hinted -> Modifier.drawBehind {
                        drawRect(
                            color = tq.violet.copy(alpha = 0.85f),
                            style = Stroke(width = 1.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(4f, 3f))),
                        )
                    }
                    else -> Modifier.border(1.dp, tq.fieldBorder)
                }
            )
            .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onClick)
            .semantics { contentDescription = description }
            .padding(horizontal = 5.dp)
            .testTag(testTag),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            fontSize = 10.sp,
            fontFamily = TqFonts.Mono,
            fontWeight = FontWeight.Medium,
            color = when {
                !enabled -> tq.text3.copy(alpha = 0.45f)
                selected || hinted -> tq.text
                else -> tq.text2
            },
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * Centered Chart Footer X-Axis selector (`X AXIS  [ RPM ▾ ]` in Pulls/Full-Log modes;
 * `X AXIS  RPM  Locked while comparing sets` in Aggregate Sets mode).
 */
@Composable
internal fun FooterXAxisSpinner(
    catalog: List<PlotParameterDescriptor>,
    selection: PlotterXAxisSelection,
    lockedForSets: Boolean,
    allowPullTime: Boolean,
    onSelect: (PlotterXAxisSelection) -> Unit,
) {
    val tq = TqTheme.colors
    var expanded by remember { mutableStateOf(false) }

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Kicker("X axis")
        if (lockedForSets) {
            Text("RPM", fontSize = 12.sp, fontFamily = TqFonts.Mono, fontWeight = FontWeight.SemiBold, color = tq.text)
            Text("Locked while comparing sets", fontSize = 11.5.sp, color = tq.text3)
        } else {
            Box {
                Row(
                    modifier = Modifier
                        .height(28.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .border(1.dp, tq.outlineBorder, RoundedCornerShape(999.dp))
                        .clickable { expanded = !expanded }
                        .padding(start = 10.dp, end = 6.dp)
                        .testTag("plotter-xaxis-spinner"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        text = selection.displayLabel,
                        fontSize = 11.5.sp,
                        fontFamily = TqFonts.Mono,
                        fontWeight = FontWeight.SemiBold,
                        color = tq.text,
                        maxLines = 1,
                    )
                    Icon(Icons.Default.ArrowDropDown, contentDescription = "Select X axis", tint = tq.text2, modifier = Modifier.size(15.dp))
                }

                if (expanded) {
                    val xPopupOffsetY = with(LocalDensity.current) { (-34).dp.roundToPx() }
                    Popup(
                        alignment = Alignment.BottomCenter,
                        offset = IntOffset(0, xPopupOffsetY),
                        onDismissRequest = { expanded = false },
                        properties = PopupProperties(focusable = true),
                    ) {
                        var query by remember { mutableStateOf("") }
                        val rawCatalog = remember(catalog) { catalog.filterNot { it.isDynoChannel } }
                        val filtered = remember(rawCatalog, query) { LogChannelCatalog.search(rawCatalog, query) }
                        val stdAxes = remember(allowPullTime) {
                            PlotterXAxis.entries.filter { allowPullTime || it != PlotterXAxis.PULL_TIME }
                        }

                        Box(
                            modifier = Modifier
                                .width(340.dp)
                                .heightIn(max = 420.dp)
                                .shadow(20.dp, RoundedCornerShape(14.dp))
                                .testTag("plotter-xaxis-popup"),
                        ) {
                            Plate(
                                variant = PlateVariant.Highlighted,
                                contentPadding = PaddingValues(12.dp),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text("X-axis channel", fontFamily = TqFonts.Display, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, color = tq.text)
                                Spacer(Modifier.height(8.dp))
                                PillSearchField(
                                    value = query,
                                    onValueChange = { query = it },
                                    placeholder = "RPM, time, speed, or any channel",
                                    focusedBorder = true,
                                    testTag = "plotter-xaxis-search",
                                    tq = tq,
                                )
                                Spacer(Modifier.height(8.dp))
                                LazyColumn(
                                    modifier = Modifier.fillMaxWidth().heightIn(max = 300.dp),
                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                ) {
                                    if (query.isBlank()) {
                                        item(key = "std-h") {
                                            Kicker("Standard axes", modifier = Modifier.padding(vertical = 4.dp))
                                        }
                                        items(stdAxes, key = { "std:${it.name}" }) { axis ->
                                            val isSel = selection == PlotterXAxisSelection.Standard(axis)
                                            Row(
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .clip(RoundedCornerShape(8.dp))
                                                    .background(if (isSel) tq.violetFill else Color.Transparent)
                                                    .clickable {
                                                        onSelect(PlotterXAxisSelection.Standard(axis))
                                                        expanded = false
                                                    }
                                                    .padding(horizontal = 10.dp, vertical = 6.dp)
                                                    .testTag("plotter-xaxis-opt-${axis.name}"),
                                            ) {
                                                Text(
                                                    axis.label,
                                                    fontSize = 12.sp,
                                                    fontFamily = TqFonts.Mono,
                                                    fontWeight = if (isSel) FontWeight.SemiBold else FontWeight.Normal,
                                                    color = if (isSel) tq.text else tq.text2,
                                                )
                                            }
                                        }
                                        item(key = "ch-h") {
                                            HorizontalDivider(color = tq.line, modifier = Modifier.padding(vertical = 6.dp))
                                            Kicker("Any logged channel (${rawCatalog.size})", modifier = Modifier.padding(bottom = 4.dp))
                                        }
                                    }
                                    items(filtered, key = { "xch:${it.id}" }) { desc ->
                                        val isSel = selection is PlotterXAxisSelection.Channel && selection.channelId == desc.id
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clip(RoundedCornerShape(8.dp))
                                                .background(if (isSel) tq.violetFill else Color.Transparent)
                                                .clickable {
                                                    onSelect(PlotterXAxisSelection.Channel(desc.id, desc.name, desc.unit))
                                                    expanded = false
                                                }
                                                .padding(horizontal = 10.dp, vertical = 5.dp)
                                                .testTag("plotter-xaxis-ch-${desc.id}"),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        ) {
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(desc.name, fontSize = 12.sp, fontFamily = TqFonts.Mono, color = if (isSel) tq.text else tq.text2, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                                if (desc.subtitle.isNotEmpty()) {
                                                    Text(desc.subtitle, fontSize = 10.5.sp, color = tq.text3, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                                }
                                            }
                                            if (desc.unit.isNotBlank()) {
                                                Text(desc.unit, fontSize = 10.5.sp, fontFamily = TqFonts.Mono, color = tq.text3)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun PillSearchField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    focusedBorder: Boolean,
    testTag: String,
    tq: TqColors,
    onKeyEvent: ((KeyEvent) -> Boolean)? = null,
    modifier: Modifier = Modifier,
    accessibilityLabel: String? = null,
    focusRequester: FocusRequester? = null,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(38.dp)
            .clip(RoundedCornerShape(999.dp))
            .border(1.dp, if (focusedBorder) tq.violet else tq.outlineBorder, RoundedCornerShape(999.dp))
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(Icons.Default.Search, contentDescription = null, tint = tq.text3, modifier = Modifier.size(16.dp))
        Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            if (value.isEmpty()) {
                Text(placeholder, fontSize = 13.sp, color = tq.text3, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                singleLine = true,
                textStyle = TextStyle(fontSize = 13.sp, fontFamily = TqFonts.Body, color = tq.text),
                cursorBrush = SolidColor(tq.violet),
                modifier = Modifier
                    .fillMaxWidth()
                    .then(if (onKeyEvent != null) Modifier.onPreviewKeyEvent(onKeyEvent) else Modifier)
                    .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier)
                    .then(if (accessibilityLabel != null) Modifier.semantics { contentDescription = accessibilityLabel } else Modifier)
                    .testTag(testTag),
            )
        }
        if (value.isNotEmpty()) {
            Icon(
                imageVector = Icons.Default.Close,
                contentDescription = "Clear search",
                tint = tq.text3,
                modifier = Modifier.size(15.dp).clickable { onValueChange("") },
            )
        }
    }
}
