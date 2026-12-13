package ui.screens.plotter

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import domain.model.logplotter.*
import ui.theme.TqColors
import ui.theme.TqFonts
import ui.theme.TqTheme

/**
 * Compact, high-density axes & parameter control strip displayed directly above the Log Plotter
 * charts:
 * - Searchable, categorized X-Axis spinner (standard axes + ANY logged parameter)
 * - Per-pane Left Y and Right Y multi-select checkbox spinner dropdowns (categorized + searchable)
 * - Add/remove pane buttons (1..4 synchronized panes)
 * - Inline string-search autosuggest bar to search and check ANY logged parameter in real time
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PlotAxesBar(
    catalog: List<PlotParameterDescriptor>,
    xAxisSelection: PlotterXAxisSelection,
    allowPullTimeX: Boolean,
    forceRpmX: Boolean,
    onXAxisChange: (PlotterXAxisSelection) -> Unit,
    paneConfigs: List<PlotPaneConfig>,
    onToggleChannel: (paneIndex: Int, useRightAxis: Boolean, channelId: String) -> Unit,
    onSetAxisChannels: (paneIndex: Int, useRightAxis: Boolean, channelIds: List<String>) -> Unit,
    onAddPane: () -> Unit,
    onRemovePane: (paneIndex: Int) -> Unit,
) {
    val tq = TqTheme.colors
    val byId = remember(catalog) { catalog.associateBy { it.id } }

    // Target pane/axis for the inline Quick Search Autosuggest box
    var quickTargetPane by remember { mutableStateOf(0) }
    var quickTargetRight by remember { mutableStateOf(false) }
    LaunchedEffect(paneConfigs.size) {
        if (quickTargetPane >= paneConfigs.size) quickTargetPane = (paneConfigs.size - 1).coerceAtLeast(0)
    }

    FlowRow(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(tq.plate1)
            .border(1.dp, tq.line, RoundedCornerShape(10.dp))
            .padding(horizontal = 10.dp, vertical = 7.dp)
            .testTag("plotter-axes-bar"),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        // 1. X-Axis Categorized Searchable Spinner
        XAxisParameterSpinner(
            catalog = catalog,
            selection = if (forceRpmX) PlotterXAxisSelection.Standard(PlotterXAxis.RPM) else xAxisSelection,
            enabled = !forceRpmX,
            allowPullTime = allowPullTimeX,
            onSelect = onXAxisChange,
        )

        // 2. Per-Pane Left Y & Right Y Checkbox Spinner Dropdowns
        paneConfigs.forEachIndexed { idx, pane ->
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(7.dp))
                    .background(tq.plate2)
                    .border(1.dp, tq.line, RoundedCornerShape(7.dp))
                    .padding(horizontal = 6.dp, vertical = 3.dp)
                    .testTag("plotter-pane-controls-$idx"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = "P${idx + 1}",
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    fontFamily = TqFonts.Mono,
                    color = tq.text3,
                )

                ParameterMultiSelectSpinner(
                    axisLabel = "L",
                    paneIndex = idx,
                    useRightAxis = false,
                    selectedIds = pane.leftChannelIds,
                    catalog = catalog,
                    byId = byId,
                    accent = tq.lime,
                    onToggleChannel = { chId -> onToggleChannel(idx, false, chId) },
                    onSetChannels = { ids -> onSetAxisChannels(idx, false, ids) },
                )

                ParameterMultiSelectSpinner(
                    axisLabel = "R",
                    paneIndex = idx,
                    useRightAxis = true,
                    selectedIds = pane.rightChannelIds,
                    catalog = catalog,
                    byId = byId,
                    accent = tq.violet,
                    onToggleChannel = { chId -> onToggleChannel(idx, true, chId) },
                    onSetChannels = { ids -> onSetAxisChannels(idx, true, ids) },
                )

                if (paneConfigs.size > 1) {
                    Icon(
                        imageVector = Icons.Default.Close,
                        contentDescription = "Remove Pane ${idx + 1}",
                        tint = tq.text3,
                        modifier = Modifier
                            .size(14.dp)
                            .clip(CircleShape)
                            .clickable { onRemovePane(idx) }
                            .testTag("plotter-remove-pane-$idx"),
                    )
                }
            }
        }

        // 3. Add Pane button (up to 4 stacked synchronized panes)
        if (paneConfigs.size < 4) {
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(7.dp))
                    .background(tq.plate2)
                    .border(1.dp, tq.line, RoundedCornerShape(7.dp))
                    .clickable(onClick = onAddPane)
                    .padding(horizontal = 8.dp, vertical = 6.dp)
                    .testTag("plotter-add-pane"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Icon(Icons.Default.Add, contentDescription = "Add pane", tint = tq.amber, modifier = Modifier.size(13.dp))
                Text("Pane", fontSize = 10.5.sp, fontWeight = FontWeight.Medium, color = tq.text2)
            }
        }

        // 4. Inline String-Search Autosuggest with Checkboxes (searches ALL logged parameters)
        val targetPane = paneConfigs.getOrNull(quickTargetPane)
        val targetSelected = remember(targetPane, quickTargetRight) {
            if (targetPane == null) emptySet()
            else (if (quickTargetRight) targetPane.rightChannelIds else targetPane.leftChannelIds).toSet()
        }
        QuickParameterAutosuggest(
            catalog = catalog,
            paneCount = paneConfigs.size,
            targetPaneIndex = quickTargetPane,
            targetRightAxis = quickTargetRight,
            onTargetChange = { p, r -> quickTargetPane = p; quickTargetRight = r },
            selectedIdsOnTarget = targetSelected,
            onToggleChannel = { chId -> onToggleChannel(quickTargetPane, quickTargetRight, chId) },
        )
    }
}

/**
 * Multi-select spinner dropdown button + rich categorized checkbox picker popup with live search
 * autosuggest, category filter chips, collapsible category groups, per-category All/None toggles,
 * and removable selected-parameter chips.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ParameterMultiSelectSpinner(
    axisLabel: String,
    paneIndex: Int,
    useRightAxis: Boolean,
    selectedIds: List<String>,
    catalog: List<PlotParameterDescriptor>,
    byId: Map<String, PlotParameterDescriptor>,
    accent: Color,
    onToggleChannel: (String) -> Unit,
    onSetChannels: (List<String>) -> Unit,
) {
    val tq = TqTheme.colors
    var expanded by remember { mutableStateOf(false) }

    val summaryText = remember(selectedIds, byId) {
        when (selectedIds.size) {
            0 -> "None"
            1 -> byId[selectedIds[0]]?.shortLabel ?: selectedIds[0]
            2 -> {
                val a = byId[selectedIds[0]]?.shortLabel ?: selectedIds[0]
                val b = byId[selectedIds[1]]?.shortLabel ?: selectedIds[1]
                "$a, $b"
            }
            else -> {
                val first = byId[selectedIds[0]]?.shortLabel ?: selectedIds[0]
                "$first +${selectedIds.size - 1}"
            }
        }
    }

    val tagAxis = if (useRightAxis) "R" else "L"
    val hasSelection = selectedIds.isNotEmpty()

    Box {
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(6.dp))
                .background(if (hasSelection) accent.copy(alpha = 0.14f) else tq.plate1)
                .border(1.dp, if (hasSelection) accent.copy(alpha = 0.65f) else tq.line, RoundedCornerShape(6.dp))
                .clickable { expanded = !expanded }
                .padding(horizontal = 7.dp, vertical = 4.dp)
                .widthIn(min = 64.dp, max = 210.dp)
                .testTag("plotter-axis-spinner-p$paneIndex-$tagAxis"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = "$axisLabel:",
                fontSize = 10.sp,
                fontWeight = FontWeight.Bold,
                fontFamily = TqFonts.Mono,
                color = if (hasSelection) accent else tq.text3,
            )
            Text(
                text = summaryText,
                fontSize = 10.5.sp,
                fontFamily = TqFonts.Mono,
                fontWeight = if (hasSelection) FontWeight.Medium else FontWeight.Normal,
                color = if (hasSelection) tq.text else tq.text3,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (selectedIds.size > 1) {
                Text(
                    text = "(${selectedIds.size})",
                    fontSize = 9.5.sp,
                    fontFamily = TqFonts.Mono,
                    color = accent,
                )
            }
            Icon(
                imageVector = Icons.Default.ArrowDropDown,
                contentDescription = "Select Pane ${paneIndex + 1} $axisLabel channels",
                tint = tq.text2,
                modifier = Modifier.size(15.dp),
            )
        }

        if (expanded) {
            Popup(
                alignment = Alignment.TopStart,
                offset = IntOffset(0, 34),
                onDismissRequest = { expanded = false },
                properties = PopupProperties(focusable = true),
            ) {
                CategorizedCheckboxPickerCard(
                    title = "Pane ${paneIndex + 1} · ${if (useRightAxis) "Right Y-Axis" else "Left Y-Axis"}",
                    catalog = catalog,
                    byId = byId,
                    selectedIds = selectedIds,
                    accent = accent,
                    onToggleChannel = onToggleChannel,
                    onSetChannels = onSetChannels,
                    onClose = { expanded = false },
                    tq = tq,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CategorizedCheckboxPickerCard(
    title: String,
    catalog: List<PlotParameterDescriptor>,
    byId: Map<String, PlotParameterDescriptor>,
    selectedIds: List<String>,
    accent: Color,
    onToggleChannel: (String) -> Unit,
    onSetChannels: (List<String>) -> Unit,
    onClose: () -> Unit,
    tq: TqColors,
) {
    var query by remember { mutableStateOf("") }
    var activeCategory by remember { mutableStateOf<LogChannelCategory?>(null) }
    var collapsedCategories by remember { mutableStateOf<Set<LogChannelCategory>>(emptySet()) }

    val selectedSet = remember(selectedIds) { selectedIds.toSet() }
    val categoryCounts = remember(catalog) {
        LogChannelCategory.entries.mapNotNull { cat ->
            val cnt = catalog.count { it.category == cat }
            if (cnt > 0) cat to cnt else null
        }
    }

    val filtered = remember(catalog, query, activeCategory) {
        LogChannelCatalog.search(catalog, query, activeCategory)
    }

    // Build flat LazyColumn rows (either grouped by category when browsing, or ranked autosuggest list when searching)
    val isSearching = query.trim().isNotEmpty()
    val groupedRows: List<PickerListRow> = remember(filtered, isSearching, collapsedCategories, activeCategory) {
        if (isSearching) {
            filtered.map { PickerListRow.Item(it, showCategoryBadge = true) }
        } else {
            val byCat = filtered.groupBy { it.category }
            buildList<PickerListRow> {
                for (cat in LogChannelCategory.entries) {
                    val items = byCat[cat].orEmpty()
                    if (items.isEmpty()) continue
                    val collapsed = cat in collapsedCategories && activeCategory == null
                    add(PickerListRow.Header(cat, items))
                    if (!collapsed) {
                        for (item in items) {
                            add(PickerListRow.Item(item, showCategoryBadge = false))
                        }
                    }
                }
            }
        }
    }

    Surface(
        modifier = Modifier
            .width(450.dp)
            .heightIn(min = 260.dp, max = 520.dp)
            .testTag("plotter-picker-popup"),
        shape = RoundedCornerShape(10.dp),
        color = tq.plate1,
        shadowElevation = 12.dp,
        border = androidx.compose.foundation.BorderStroke(1.dp, tq.line),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(title, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = tq.text)
                    Text(
                        "${selectedIds.size} selected · Showing ${filtered.size} of ${catalog.size} parameters",
                        fontSize = 10.sp,
                        fontFamily = TqFonts.Mono,
                        color = tq.text3,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (selectedIds.isNotEmpty()) {
                        MiniTextAction("Clear", { onSetChannels(emptyList()) }, "plotter-picker-clear")
                    }
                    CompactPill(
                        label = "Done",
                        selected = true,
                        accent = accent,
                        testTag = "plotter-picker-done",
                        onClick = onClose,
                    )
                }
            }

            // Live Search / Autosuggest Input
            CompactSearchInput(
                value = query,
                onValueChange = { query = it },
                placeholder = "Search all ${catalog.size} parameters (nmot, pvdks, dwkrz, boost, fuel…)",
                testTag = "plotter-picker-search",
                tq = tq,
            )

            // Category Filter Chips (horizontally scrollable so popup stays clean & compact)
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                CompactPill(
                    label = "All (${catalog.size})",
                    selected = activeCategory == null,
                    accent = tq.amber,
                    testTag = "plotter-picker-cat-ALL",
                    onClick = { activeCategory = null },
                )
                categoryCounts.forEach { (cat, total) ->
                    val selInCat = catalog.count { it.category == cat && it.id in selectedSet }
                    val label = if (selInCat > 0) "${cat.shortLabel} ($selInCat/$total)" else "${cat.shortLabel} ($total)"
                    CompactPill(
                        label = label,
                        selected = activeCategory == cat,
                        accent = if (selInCat > 0) accent else tq.violet,
                        testTag = "plotter-picker-cat-${cat.name}",
                        onClick = { activeCategory = if (activeCategory == cat) null else cat },
                    )
                }
            }

            HorizontalDivider(color = tq.line)

            // Scrollable Categorized Checkbox Parameter List (LazyColumn = fast even for 250+ MED17 DS1 channels!)
            if (groupedRows.isEmpty()) {
                Box(
                    modifier = Modifier.fillMaxWidth().height(120.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = if (catalog.isEmpty()) "Load a log to browse parameters." else "No parameters match \"$query\".",
                        fontSize = 11.sp,
                        color = tq.text3,
                    )
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxWidth().weight(1f, fill = false).heightIn(max = 310.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    items(
                        items = groupedRows,
                        key = { row ->
                            when (row) {
                                is PickerListRow.Header -> "hdr:${row.category.name}"
                                is PickerListRow.Item -> "item:${row.descriptor.id}"
                            }
                        },
                    ) { row ->
                        when (row) {
                            is PickerListRow.Header -> {
                                val collapsed = row.category in collapsedCategories && activeCategory == null
                                val selCount = row.items.count { it.id in selectedSet }
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(5.dp))
                                        .background(tq.plate2)
                                        .clickable {
                                            collapsedCategories = if (collapsed) collapsedCategories - row.category else collapsedCategories + row.category
                                        }
                                        .padding(horizontal = 6.dp, vertical = 4.dp)
                                        .testTag("plotter-picker-group-${row.category.name}"),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                                ) {
                                    Icon(
                                        imageVector = if (collapsed) Icons.AutoMirrored.Filled.KeyboardArrowRight else Icons.Default.KeyboardArrowDown,
                                        contentDescription = null,
                                        tint = tq.text3,
                                        modifier = Modifier.size(14.dp),
                                    )
                                    Text(
                                        text = row.category.label,
                                        fontSize = 10.5.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = tq.text2,
                                        modifier = Modifier.weight(1f),
                                    )
                                    Text(
                                        text = if (selCount > 0) "$selCount / ${row.items.size}" else "${row.items.size}",
                                        fontSize = 9.5.sp,
                                        fontFamily = TqFonts.Mono,
                                        color = if (selCount > 0) accent else tq.text3,
                                    )
                                    // Per-category quick All / None toggle (great for selecting all knock cylinders at once!)
                                    if (row.items.size <= 20) {
                                        val allChecked = selCount == row.items.size
                                        MiniTextAction(
                                            label = if (allChecked) "None" else "All",
                                            testTag = "plotter-picker-group-toggle-${row.category.name}",
                                            onClick = {
                                                val catIds = row.items.map { it.id }
                                                val next = if (allChecked) {
                                                    selectedIds.filterNot { it in catIds.toSet() }
                                                } else {
                                                    (selectedIds + catIds).distinct()
                                                }
                                                onSetChannels(next)
                                            },
                                        )
                                    }
                                }
                            }

                            is PickerListRow.Item -> {
                                val desc = row.descriptor
                                val checked = desc.id in selectedSet
                                ParameterCheckboxRow(
                                    descriptor = desc,
                                    checked = checked,
                                    accent = accent,
                                    showCategoryBadge = row.showCategoryBadge,
                                    testTag = "plotter-picker-item-${desc.id}",
                                    onToggle = { onToggleChannel(desc.id) },
                                    tq = tq,
                                )
                            }
                        }
                    }
                }
            }

            // Selected Parameters Footer Chips (1-click remove)
            if (selectedIds.isNotEmpty()) {
                HorizontalDivider(color = tq.line)
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    selectedIds.forEach { id ->
                        val label = byId[id]?.shortLabel ?: id
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(5.dp))
                                .background(accent.copy(alpha = 0.16f))
                                .border(1.dp, accent.copy(alpha = 0.5f), RoundedCornerShape(5.dp))
                                .padding(start = 6.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(label, fontSize = 10.sp, fontFamily = TqFonts.Mono, color = tq.text, maxLines = 1)
                            Icon(
                                imageVector = Icons.Default.Close,
                                contentDescription = "Remove $label",
                                tint = tq.text2,
                                modifier = Modifier.size(11.dp).clickable { onToggleChannel(id) },
                            )
                        }
                    }
                }
            }
        }
    }
}

private sealed interface PickerListRow {
    data class Header(val category: LogChannelCategory, val items: List<PlotParameterDescriptor>) : PickerListRow
    data class Item(val descriptor: PlotParameterDescriptor, val showCategoryBadge: Boolean) : PickerListRow
}

@Composable
internal fun ParameterCheckboxRow(
    descriptor: PlotParameterDescriptor,
    checked: Boolean,
    accent: Color,
    showCategoryBadge: Boolean,
    testTag: String,
    onToggle: () -> Unit,
    tq: TqColors,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(5.dp))
            .background(if (checked) accent.copy(alpha = 0.12f) else Color.Transparent)
            .clickable(onClick = onToggle)
            .padding(horizontal = 6.dp, vertical = 4.dp)
            .testTag(testTag),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp),
    ) {
        Checkbox(
            checked = checked,
            onCheckedChange = { onToggle() },
            modifier = Modifier.size(17.dp),
        )
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(
                    text = descriptor.name,
                    fontSize = 11.sp,
                    fontFamily = TqFonts.Mono,
                    fontWeight = if (checked) FontWeight.SemiBold else FontWeight.Medium,
                    color = if (descriptor.isDerived) tq.amber else tq.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (showCategoryBadge) {
                    Text(
                        text = descriptor.category.shortLabel,
                        fontSize = 9.sp,
                        color = tq.text3,
                        modifier = Modifier
                            .clip(RoundedCornerShape(3.dp))
                            .background(tq.plate2)
                            .padding(horizontal = 4.dp, vertical = 1.dp),
                    )
                }
            }
            if (descriptor.subtitle.isNotEmpty()) {
                Text(
                    text = descriptor.subtitle,
                    fontSize = 9.5.sp,
                    color = tq.text3,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (descriptor.unit.isNotBlank()) {
            Text(
                text = descriptor.unit,
                fontSize = 9.5.sp,
                fontFamily = TqFonts.Mono,
                color = tq.text2,
                modifier = Modifier
                    .clip(RoundedCornerShape(4.dp))
                    .background(tq.plate2)
                    .padding(horizontal = 5.dp, vertical = 2.dp),
            )
        }
    }
}

/**
 * Single-select searchable & categorized X-Axis spinner dropdown: supports standard X-axes
 * (`RPM`, `Pull Time`, `Log Time`, `Speed`) PLUS any logged parameter for X-vs-Y scatter/curve plots.
 */
@Composable
internal fun XAxisParameterSpinner(
    catalog: List<PlotParameterDescriptor>,
    selection: PlotterXAxisSelection,
    enabled: Boolean,
    allowPullTime: Boolean,
    onSelect: (PlotterXAxisSelection) -> Unit,
) {
    val tq = TqTheme.colors
    var expanded by remember { mutableStateOf(false) }

    Box {
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(7.dp))
                .background(tq.plate2)
                .border(1.dp, if (enabled) tq.lime.copy(alpha = 0.55f) else tq.line, RoundedCornerShape(7.dp))
                .then(if (enabled) Modifier.clickable { expanded = !expanded } else Modifier)
                .padding(horizontal = 8.dp, vertical = 5.dp)
                .widthIn(min = 96.dp, max = 185.dp)
                .testTag("plotter-xaxis-spinner"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text("X:", fontSize = 10.sp, fontWeight = FontWeight.Bold, fontFamily = TqFonts.Mono, color = tq.lime)
            Text(
                text = selection.displayLabel,
                fontSize = 10.5.sp,
                fontFamily = TqFonts.Mono,
                fontWeight = FontWeight.Medium,
                color = if (enabled) tq.text else tq.text3,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (enabled) {
                Icon(Icons.Default.ArrowDropDown, contentDescription = "Select X-Axis", tint = tq.text2, modifier = Modifier.size(15.dp))
            }
        }

        if (expanded && enabled) {
            Popup(
                alignment = Alignment.TopStart,
                offset = IntOffset(0, 34),
                onDismissRequest = { expanded = false },
                properties = PopupProperties(focusable = true),
            ) {
                var query by remember { mutableStateOf("") }
                val rawCatalog = remember(catalog) { catalog.filterNot { it.isDynoChannel } }
                val filtered = remember(rawCatalog, query) { LogChannelCatalog.search(rawCatalog, query) }
                val stdAxes = remember(allowPullTime) {
                    PlotterXAxis.entries.filter { allowPullTime || it != PlotterXAxis.PULL_TIME }
                }

                Surface(
                    modifier = Modifier.width(340.dp).heightIn(max = 440.dp).testTag("plotter-xaxis-popup"),
                    shape = RoundedCornerShape(10.dp),
                    color = tq.plate1,
                    shadowElevation = 12.dp,
                    border = androidx.compose.foundation.BorderStroke(1.dp, tq.line),
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text("X-Axis Parameter", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = tq.text)
                        CompactSearchInput(
                            value = query,
                            onValueChange = { query = it },
                            placeholder = "Search X-axis (RPM, Time, Speed, or any log channel…)",
                            testTag = "plotter-xaxis-search",
                            tq = tq,
                        )
                        LazyColumn(
                            modifier = Modifier.fillMaxWidth().heightIn(max = 330.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            if (query.isBlank()) {
                                item(key = "std-hdr") {
                                    Text(
                                        "Standard Axes",
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = tq.text3,
                                        modifier = Modifier.padding(top = 2.dp, bottom = 2.dp),
                                    )
                                }
                                items(stdAxes, key = { "std:${it.name}" }) { axis ->
                                    val isSel = selection == PlotterXAxisSelection.Standard(axis)
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(5.dp))
                                            .background(if (isSel) tq.lime.copy(alpha = 0.16f) else Color.Transparent)
                                            .clickable {
                                                onSelect(PlotterXAxisSelection.Standard(axis))
                                                expanded = false
                                            }
                                            .padding(horizontal = 8.dp, vertical = 5.dp)
                                            .testTag("plotter-xaxis-opt-${axis.name}"),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            axis.label,
                                            fontSize = 11.sp,
                                            fontWeight = if (isSel) FontWeight.SemiBold else FontWeight.Normal,
                                            color = if (isSel) tq.lime else tq.text,
                                        )
                                    }
                                }
                                item(key = "ch-hdr") {
                                    HorizontalDivider(color = tq.line, modifier = Modifier.padding(vertical = 4.dp))
                                    Text(
                                        "Any Logged Parameter (${rawCatalog.size})",
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = tq.text3,
                                        modifier = Modifier.padding(bottom = 2.dp),
                                    )
                                }
                            }
                            items(filtered, key = { "xch:${it.id}" }) { desc ->
                                val isSel = selection is PlotterXAxisSelection.Channel && selection.channelId == desc.id
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(5.dp))
                                        .background(if (isSel) tq.lime.copy(alpha = 0.16f) else Color.Transparent)
                                        .clickable {
                                            onSelect(PlotterXAxisSelection.Channel(desc.id, desc.name, desc.unit))
                                            expanded = false
                                        }
                                        .padding(horizontal = 8.dp, vertical = 4.dp)
                                        .testTag("plotter-xaxis-ch-${desc.id}"),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(desc.name, fontSize = 11.sp, fontFamily = TqFonts.Mono, color = if (isSel) tq.lime else tq.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        if (desc.subtitle.isNotEmpty()) {
                                            Text(desc.subtitle, fontSize = 9.5.sp, color = tq.text3, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        }
                                    }
                                    Text(desc.category.shortLabel, fontSize = 9.sp, color = tq.text3)
                                    if (desc.unit.isNotBlank()) {
                                        Text(desc.unit, fontSize = 9.5.sp, fontFamily = TqFonts.Mono, color = tq.text2)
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

/**
 * Inline string-search autosuggest box right on the Plot Axes bar. As the user types, a
 * non-focus-stealing autosuggest popup opens immediately with ranked parameter matches and
 * live checkboxes targeting the chosen pane/axis (e.g. `P1 L`, `P1 R`, `P2 L`, `P2 R`).
 */
@Composable
internal fun QuickParameterAutosuggest(
    catalog: List<PlotParameterDescriptor>,
    paneCount: Int,
    targetPaneIndex: Int,
    targetRightAxis: Boolean,
    onTargetChange: (paneIndex: Int, rightAxis: Boolean) -> Unit,
    selectedIdsOnTarget: Set<String>,
    onToggleChannel: (String) -> Unit,
) {
    val tq = TqTheme.colors
    var query by remember { mutableStateOf("") }
    var dismissed by remember { mutableStateOf(false) }

    val suggestions = remember(catalog, query) {
        if (query.trim().isEmpty()) emptyList()
        else LogChannelCatalog.search(catalog, query).take(25)
    }
    val showSuggestions = query.trim().isNotEmpty() && !dismissed
    val targetAccent = if (targetRightAxis) tq.violet else tq.lime

    Box {
        Row(
            modifier = Modifier
                .width(272.dp)
                .clip(RoundedCornerShape(7.dp))
                .background(tq.plate2)
                .border(1.dp, if (showSuggestions) tq.amber.copy(alpha = 0.7f) else tq.line, RoundedCornerShape(7.dp))
                .padding(horizontal = 7.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Icon(Icons.Default.Search, contentDescription = null, tint = tq.text3, modifier = Modifier.size(13.dp))
            Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                if (query.isEmpty()) {
                    Text(
                        text = "Quick search (${catalog.size} params)…",
                        fontSize = 10.5.sp,
                        color = tq.text3,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                BasicTextField(
                    value = query,
                    onValueChange = {
                        query = it
                        dismissed = false
                    },
                    singleLine = true,
                    textStyle = TextStyle(
                        fontSize = 10.5.sp,
                        fontFamily = TqFonts.Mono,
                        color = tq.text,
                    ),
                    cursorBrush = SolidColor(tq.amber),
                    modifier = Modifier.fillMaxWidth().testTag("plotter-quick-search"),
                )
            }
            if (query.isNotEmpty()) {
                Icon(
                    imageVector = Icons.Default.Close,
                    contentDescription = "Clear search",
                    tint = tq.text3,
                    modifier = Modifier.size(13.dp).clickable { query = ""; dismissed = false },
                )
            }
            // Clickable target pill cycling P1 L -> P1 R -> P2 L -> P2 R -> ...
            Text(
                text = "P${targetPaneIndex + 1} ${if (targetRightAxis) "R" else "L"}",
                fontSize = 9.5.sp,
                fontFamily = TqFonts.Mono,
                fontWeight = FontWeight.Bold,
                color = targetAccent,
                modifier = Modifier
                    .clip(RoundedCornerShape(4.dp))
                    .background(targetAccent.copy(alpha = 0.14f))
                    .clickable {
                        val totalSlots = paneCount * 2
                        val curSlot = targetPaneIndex * 2 + (if (targetRightAxis) 1 else 0)
                        val nextSlot = (curSlot + 1) % totalSlots.coerceAtLeast(2)
                        onTargetChange(nextSlot / 2, nextSlot % 2 == 1)
                    }
                    .padding(horizontal = 5.dp, vertical = 2.dp)
                    .testTag("plotter-quick-target"),
            )
        }

        if (showSuggestions) {
            Popup(
                alignment = Alignment.TopEnd,
                offset = IntOffset(0, 32),
                onDismissRequest = { dismissed = true },
                properties = PopupProperties(focusable = false),
            ) {
                Surface(
                    modifier = Modifier
                        .width(380.dp)
                        .heightIn(max = 360.dp)
                        .testTag("plotter-autosuggest-popup"),
                    shape = RoundedCornerShape(10.dp),
                    color = tq.plate1,
                    shadowElevation = 12.dp,
                    border = androidx.compose.foundation.BorderStroke(1.dp, tq.amber.copy(alpha = 0.55f)),
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "Toggle onto Pane ${targetPaneIndex + 1} ${if (targetRightAxis) "Right" else "Left"} (${suggestions.size} matches)",
                                fontSize = 10.sp,
                                color = tq.text3,
                            )
                            MiniTextAction("Hide", { dismissed = true }, "plotter-autosuggest-hide")
                        }
                        if (suggestions.isEmpty()) {
                            Text(
                                "No parameters match \"$query\".",
                                fontSize = 11.sp,
                                color = tq.text3,
                                modifier = Modifier.padding(vertical = 8.dp),
                            )
                        } else {
                            LazyColumn(
                                modifier = Modifier.fillMaxWidth().heightIn(max = 300.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                items(suggestions, key = { "sug:${it.id}" }) { desc ->
                                    ParameterCheckboxRow(
                                        descriptor = desc,
                                        checked = desc.id in selectedIdsOnTarget,
                                        accent = targetAccent,
                                        showCategoryBadge = true,
                                        testTag = "plotter-autosuggest-item-${desc.id}",
                                        onToggle = { onToggleChannel(desc.id) },
                                        tq = tq,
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

@Composable
private fun CompactSearchInput(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    testTag: String,
    tq: TqColors,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(6.dp))
            .background(tq.plate2)
            .border(1.dp, tq.line, RoundedCornerShape(6.dp))
            .padding(horizontal = 8.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(Icons.Default.Search, contentDescription = null, tint = tq.text3, modifier = Modifier.size(14.dp))
        Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            if (value.isEmpty()) {
                Text(placeholder, fontSize = 11.sp, color = tq.text3, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                singleLine = true,
                textStyle = TextStyle(fontSize = 11.sp, fontFamily = TqFonts.Mono, color = tq.text),
                cursorBrush = SolidColor(tq.amber),
                modifier = Modifier.fillMaxWidth().testTag(testTag),
            )
        }
        if (value.isNotEmpty()) {
            Icon(
                imageVector = Icons.Default.Close,
                contentDescription = "Clear",
                tint = tq.text3,
                modifier = Modifier.size(14.dp).clickable { onValueChange("") },
            )
        }
    }
}
