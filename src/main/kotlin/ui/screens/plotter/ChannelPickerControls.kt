package ui.screens.plotter

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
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
                for (cat in LogChannelCategory.entries) {
                    appendSection(cat.name, cat.label, matchingPool.filter { it.category == cat })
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
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .height(30.dp)
                                            .background(if (tq.isDark) Color(0xFF151024) else tq.plate2)
                                            .padding(start = 14.dp, end = 12.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    ) {
                                        Kicker(row.title)
                                        Text(
                                            text = "${row.onCount} / ${row.channelIds.size}",
                                            fontSize = 10.5.sp,
                                            fontFamily = TqFonts.Mono,
                                            color = tq.text3,
                                        )
                                        Spacer(Modifier.weight(1f))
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
                                        Checkbox(
                                            checked = allOn,
                                            onCheckedChange = { onToggleChannels(paneIndex, useRightAxis, memberIds, !allOn) },
                                            colors = CheckboxDefaults.colors(checkedColor = tq.violet, checkmarkColor = tq.onAccent),
                                            modifier = Modifier.size(16.dp),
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
                                        "P${loc.first + 1} · ${if (loc.second) "right" else "left"}"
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
                                        Checkbox(
                                            checked = checked,
                                            onCheckedChange = { onToggleChannels(paneIndex, useRightAxis, listOf(c.id), null) },
                                            colors = CheckboxDefaults.colors(checkedColor = tq.violet, checkmarkColor = tq.onAccent),
                                            modifier = Modifier.size(16.dp),
                                        )
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(
                                                text = c.name,
                                                fontSize = 12.sp,
                                                fontFamily = TqFonts.Mono,
                                                fontWeight = FontWeight.SemiBold,
                                                color = if (c.isDerived) tq.amber else tq.text,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                            if (c.subtitle.isNotEmpty()) {
                                                Text(c.subtitle, fontSize = 11.sp, color = tq.text3, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                            }
                                        }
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
 * Command-bar unified search field + split-pane autosuggest popover (`PlotterSearch` design):
 * - Ranked results on the left with checkboxes, violet substring highlighting, unit, and `On P2 · left` / `→ P2 · left` preview
 * - `ADD TO` matrix on the right (`Auto, by unit` + live `P1..P4` L/R unit grid with dashed violet auto-hint + `+ New pane`)
 * - Keyboard navigation (`↑`/`↓`, `Enter` to toggle, `Esc` to close)
 */
@Composable
internal fun CommandBarChannelSearch(
    catalog: List<PlotParameterDescriptor>,
    catalogById: Map<String, PlotParameterDescriptor>,
    paneConfigs: List<PlotPaneConfig>,
    onToggleFromSearch: (descriptor: PlotParameterDescriptor, target: ChannelTargetAxis) -> Unit,
    onOpened: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val tq = TqTheme.colors
    var query by remember { mutableStateOf("") }
    var searchOpen by remember { mutableStateOf(false) }
    var target by remember { mutableStateOf<ChannelTargetAxis>(ChannelTargetAxis.Auto) }
    var highlightedIndex by remember { mutableStateOf(0) }

    val results = remember(catalog, query) {
        if (query.trim().isEmpty()) emptyList()
        else LogChannelCatalog.searchRanked(catalog, query).take(7)
    }
    val safeHi = highlightedIndex.coerceIn(0, (results.size - 1).coerceAtLeast(0))
    val showPopup = searchOpen && query.trim().isNotEmpty()

    fun resolveFor(desc: PlotParameterDescriptor): ChannelTargetAxis = when (val t = target) {
        ChannelTargetAxis.Auto -> LogChannelCatalog.autoTargetAxis(desc, paneConfigs, catalogById)
        ChannelTargetAxis.NewPane -> if (paneConfigs.size < 4) ChannelTargetAxis.NewPane else ChannelTargetAxis.PaneAxis((paneConfigs.size - 1).coerceAtLeast(0), true)
        is ChannelTargetAxis.PaneAxis -> ChannelTargetAxis.PaneAxis(t.paneIndex.coerceIn(0, (paneConfigs.size - 1).coerceAtLeast(0)), t.useRightAxis)
    }

    fun formatLoc(paneIdx: Int, right: Boolean): String = "P${paneIdx + 1} · ${if (right) "right" else "left"}"

    Box(modifier = modifier) {
        PillSearchField(
            value = query,
            onValueChange = {
                query = it
                searchOpen = true
                highlightedIndex = 0
                onOpened()
            },
            placeholder = "Search ${catalog.size} channels",
            focusedBorder = showPopup,
            testTag = "plotter-quick-search",
            onKeyEvent = { event ->
                if (event.type != KeyEventType.KeyDown) return@PillSearchField false
                when (event.key) {
                    Key.DirectionDown -> {
                        if (results.isNotEmpty()) highlightedIndex = (safeHi + 1).coerceAtMost(results.lastIndex)
                        true
                    }
                    Key.DirectionUp -> {
                        if (results.isNotEmpty()) highlightedIndex = (safeHi - 1).coerceAtLeast(0)
                        true
                    }
                    Key.Enter -> {
                        results.getOrNull(safeHi)?.let { hit ->
                            onToggleFromSearch(hit.descriptor, resolveFor(hit.descriptor))
                        }
                        true
                    }
                    Key.Escape -> {
                        searchOpen = false
                        true
                    }
                    else -> false
                }
            },
            tq = tq,
        )

        if (showPopup) {
            val popupOffsetY = with(LocalDensity.current) { 42.dp.roundToPx() }
            Popup(
                alignment = Alignment.TopStart,
                offset = IntOffset(0, popupOffsetY),
                onDismissRequest = { searchOpen = false },
                properties = PopupProperties(focusable = false),
            ) {
                val topHit = results.getOrNull(safeHi)?.descriptor
                val topLoc = topHit?.let { LogChannelCatalog.locateChannel(it.id, paneConfigs) }
                val autoSuggested = if (target == ChannelTargetAxis.Auto && topHit != null && topLoc == null) {
                    LogChannelCatalog.autoTargetAxis(topHit, paneConfigs, catalogById)
                } else null

                Box(
                    modifier = Modifier
                        .width(528.dp)
                        .shadow(24.dp, RoundedCornerShape(14.dp))
                        .testTag("plotter-autosuggest-popup"),
                ) {
                    Plate(
                        variant = PlateVariant.Highlighted,
                        contentPadding = PaddingValues(0.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                            // Left: Ranked search matches with violet substring highlights
                            Column(
                                modifier = Modifier.weight(1f).padding(8.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                if (results.isEmpty()) {
                                    Text(
                                        text = "No channel matches \"${query.trim()}\".",
                                        fontSize = 13.sp,
                                        color = tq.text2,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 14.dp),
                                    )
                                } else {
                                    results.forEachIndexed { idx, hit ->
                                        val c = hit.descriptor
                                        val existing = LogChannelCatalog.locateChannel(c.id, paneConfigs)
                                        val dest = if (existing == null) resolveFor(c) else null
                                        val locLabel = when {
                                            existing != null -> "On ${formatLoc(existing.first, existing.second)}"
                                            dest == ChannelTargetAxis.NewPane -> "New pane"
                                            dest is ChannelTargetAxis.PaneAxis -> "→ ${formatLoc(dest.paneIndex, dest.useRightAxis)}"
                                            else -> ""
                                        }
                                        val isHi = idx == safeHi

                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .heightIn(min = 42.dp)
                                                .clip(RoundedCornerShape(10.dp))
                                                .background(if (isHi) tq.violetFill else Color.Transparent)
                                                .clickable {
                                                    highlightedIndex = idx
                                                    onToggleFromSearch(c, resolveFor(c))
                                                }
                                                .padding(horizontal = 10.dp, vertical = 5.dp)
                                                .testTag("plotter-autosuggest-item-${c.id}"),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                                        ) {
                                            Checkbox(
                                                checked = existing != null,
                                                onCheckedChange = {
                                                    highlightedIndex = idx
                                                    onToggleFromSearch(c, resolveFor(c))
                                                },
                                                colors = CheckboxDefaults.colors(checkedColor = tq.violet, checkmarkColor = tq.onAccent),
                                                modifier = Modifier.size(16.dp),
                                            )
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(
                                                    text = buildHighlightedText(c.name, hit.symbolMatchStart, hit.matchLength, tq.text2, tq.text, tq.violet.copy(alpha = 0.28f)),
                                                    fontSize = 12.5.sp,
                                                    fontFamily = TqFonts.Mono,
                                                    fontWeight = FontWeight.SemiBold,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis,
                                                )
                                                if (c.subtitle.isNotEmpty()) {
                                                    val aStart = if (hit.symbolMatchStart < 0) hit.aliasMatchStart else -1
                                                    Text(
                                                        text = buildHighlightedText(c.subtitle, aStart, hit.matchLength, tq.text3, tq.text, tq.violet.copy(alpha = 0.28f)),
                                                        fontSize = 11.sp,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis,
                                                    )
                                                }
                                            }
                                            Column(horizontalAlignment = Alignment.End) {
                                                if (c.unit.isNotBlank()) {
                                                    Text(c.unit, fontSize = 11.sp, fontFamily = TqFonts.Mono, color = tq.text3, maxLines = 1)
                                                }
                                                Text(
                                                    text = locLabel,
                                                    fontSize = 10.sp,
                                                    fontFamily = TqFonts.Mono,
                                                    color = if (existing != null) tq.text2 else tq.text3,
                                                    maxLines = 1,
                                                )
                                            }
                                        }
                                    }
                                }
                            }

                            // Vertical hairline
                            Box(modifier = Modifier.width(1.dp).fillMaxHeight().background(tq.line))

                            // Right: `ADD TO` Target Matrix (`Auto, by unit` + live P1..P4 L/R unit grid + `+ New pane`)
                            Column(
                                modifier = Modifier.width(178.dp).padding(12.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Kicker("Add to")
                                TargetCellButton(
                                    label = "Auto, by unit",
                                    selected = target == ChannelTargetAxis.Auto,
                                    hinted = false,
                                    enabled = true,
                                    testTag = "plotter-target-auto",
                                    onClick = { target = ChannelTargetAxis.Auto },
                                    modifier = Modifier.fillMaxWidth(),
                                    tq = tq,
                                )

                                paneConfigs.forEachIndexed { pIdx, p ->
                                    fun axisUnitSummary(ids: List<String>): String {
                                        val units = ids.map { catalogById[it]?.unit?.ifBlank { "–" } ?: "–" }.distinct()
                                        return when {
                                            units.isEmpty() -> "Empty"
                                            units.size == 1 -> units[0]
                                            else -> "${units[0]} +${units.size - 1}"
                                        }
                                    }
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
                                        val tL = ChannelTargetAxis.PaneAxis(pIdx, false)
                                        val tR = ChannelTargetAxis.PaneAxis(pIdx, true)
                                        TargetCellButton(
                                            label = axisUnitSummary(p.leftChannelIds),
                                            selected = target == tL,
                                            hinted = autoSuggested == tL,
                                            enabled = true,
                                            testTag = "plotter-target-p$pIdx-L",
                                            onClick = { target = tL },
                                            modifier = Modifier.weight(1f),
                                            tq = tq,
                                        )
                                        TargetCellButton(
                                            label = axisUnitSummary(p.rightChannelIds),
                                            selected = target == tR,
                                            hinted = autoSuggested == tR,
                                            enabled = true,
                                            testTag = "plotter-target-p$pIdx-R",
                                            onClick = { target = tR },
                                            modifier = Modifier.weight(1f),
                                            tq = tq,
                                        )
                                    }
                                }

                                TargetCellButton(
                                    label = "+ New pane",
                                    selected = target == ChannelTargetAxis.NewPane,
                                    hinted = autoSuggested == ChannelTargetAxis.NewPane,
                                    enabled = paneConfigs.size < 4,
                                    testTag = "plotter-target-new-pane",
                                    onClick = { target = ChannelTargetAxis.NewPane },
                                    modifier = Modifier.fillMaxWidth(),
                                    tq = tq,
                                )
                            }
                        }

                        // Keyboard hints footer
                        HorizontalDivider(color = tq.line)
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                        ) {
                            Text("↑↓ move", fontSize = 10.5.sp, fontFamily = TqFonts.Mono, color = tq.text3)
                            Text("Enter adds or removes", fontSize = 10.5.sp, fontFamily = TqFonts.Mono, color = tq.text3)
                            Spacer(Modifier.weight(1f))
                            Text(
                                text = "Esc closes",
                                fontSize = 10.5.sp,
                                fontFamily = TqFonts.Mono,
                                color = tq.text2,
                                modifier = Modifier.clickable { searchOpen = false }.testTag("plotter-autosuggest-hide"),
                            )
                        }
                    }
                }
            }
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

@Composable
private fun TargetCellButton(
    label: String,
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
            .then(if (enabled) Modifier.clickable(onClick = onClick) else Modifier)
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
