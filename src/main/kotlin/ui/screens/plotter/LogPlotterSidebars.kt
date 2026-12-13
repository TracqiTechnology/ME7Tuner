package ui.screens.plotter

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import data.logs.RevisionLogStore
import data.logs.StoredLog
import data.project.Car
import domain.model.logplotter.*
import domain.model.optimizer.PullSegmenter.PullQuality
import ui.components.parseDecimalOrNull
import ui.components.tq.Kicker
import ui.components.tq.Plate
import ui.components.tq.PlateVariant
import ui.theme.TqColors
import ui.theme.TqFonts
import ui.theme.TqTheme
import java.io.File
import java.text.NumberFormat
import java.util.Locale

internal enum class PlotMode(val label: String) {
    WOT_PULLS("Pulls"),
    AGGREGATE_SETS("Sets"),
    FULL_LOG("Full log"),
}

internal data class ExternalLogSource(
    val id: String,
    val file: File,
)

/**
 * Collapsible left data panel ("Plotter: data on the left, channels on the panes"):
 * - Expanded `300.dp` panel with `Pulls | Sets | Full log` pill segmented switch
 * - Collapsed `44.dp` vertical rail (`›` expand + rotated status strip)
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun PlotterDataPanel(
    expanded: Boolean,
    onToggleExpanded: () -> Unit,
    plotMode: PlotMode,
    onSelectMode: (PlotMode) -> Unit,
    // Pulls & Full log data
    logsByRevision: List<Pair<Int, List<StoredLog>>>,
    externalLogs: List<ExternalLogSource>,
    selectedLogIds: Set<String>,
    onToggleLog: (String) -> Unit,
    onLoadRevisionLogs: (Int) -> Unit,
    onSelectAllLogs: () -> Unit,
    onClearAllLogs: () -> Unit,
    onAddExternalCsv: () -> Unit,
    onRemoveExternal: (String) -> Unit,
    allDetectedPulls: List<PlotterWotPull>,
    filteredPulls: List<PlotterWotPull>,
    selectedPullIds: Set<String>,
    pullFilter: PullFilterConfig,
    onPullFilterChange: (PullFilterConfig) -> Unit,
    units: PlotterUnits,
    showCrank: Boolean,
    entityPalette: List<Color>,
    onTogglePull: (String) -> Unit,
    onSelectBestPerLog: () -> Unit,
    onClearPulls: () -> Unit,
    // Aggregate Sets data
    cohorts: List<LogCohortDefinition>,
    cohortResults: List<AggregatedCohortResult>,
    availableRevisions: List<Int>,
    otherCars: List<Car>,
    showStdBands: Boolean,
    onShowStdBandsChange: (Boolean) -> Unit,
    showIndividualPulls: Boolean,
    onShowIndividualPullsChange: (Boolean) -> Unit,
    onAddCohort: () -> Unit,
    onUpdateCohort: (LogCohortDefinition) -> Unit,
    onRemoveCohort: (String) -> Unit,
    onPickFolderForCohort: (String) -> Unit,
    onPickFilesForCohort: (String) -> Unit,
) {
    val tq = TqTheme.colors
    val panelBg = if (tq.isDark) tq.nav.copy(alpha = 0.55f) else tq.nav.copy(alpha = 0.94f)

    if (!expanded) {
        val stripText = when (plotMode) {
            PlotMode.WOT_PULLS -> "PULLS · ${selectedPullIds.size}"
            PlotMode.AGGREGATE_SETS -> "SETS · ${cohorts.size}"
            PlotMode.FULL_LOG -> "LOGS · ${selectedLogIds.size}"
        }
        Column(
            modifier = Modifier
                .width(44.dp)
                .fillMaxHeight()
                .background(panelBg)
                .drawBehind {
                    drawLine(tq.line, Offset(size.width - 0.5f, 0f), Offset(size.width - 0.5f, size.height), strokeWidth = 1f)
                }
                .padding(vertical = 14.dp)
                .testTag("plotter-data-panel-collapsed"),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(28.dp)
                    .clip(CircleShape)
                    .clickable(onClick = onToggleExpanded)
                    .testTag("plotter-panel-toggle"),
                contentAlignment = Alignment.Center,
            ) {
                Text("›", fontSize = 16.sp, fontFamily = TqFonts.Mono, fontWeight = FontWeight.Bold, color = tq.text2)
            }
            Box(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                contentAlignment = Alignment.TopCenter,
            ) {
                Text(
                    text = stripText,
                    fontSize = 10.sp,
                    fontFamily = TqFonts.Mono,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.8.sp,
                    color = tq.text3,
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier.padding(top = 32.dp).rotate(90f),
                )
            }
        }
        return
    }

    Column(
        modifier = Modifier
            .width(300.dp)
            .fillMaxHeight()
            .background(panelBg)
            .drawBehind {
                drawLine(tq.line, Offset(size.width - 0.5f, 0f), Offset(size.width - 0.5f, size.height), strokeWidth = 1f)
            }
            .padding(start = 12.dp, end = 12.dp, top = 14.dp, bottom = 12.dp)
            .testTag("plotter-data-panel"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // 1. Pill segmented Plot Mode switcher: Pulls | Sets | Full log
        PlotterSegmentedPill(
            options = PlotMode.entries,
            selected = plotMode,
            label = { it.label },
            testTagFor = { "plotter-mode-${it.name}" },
            onSelect = onSelectMode,
            tq = tq,
        )

        // 2. Mode body
        when (plotMode) {
            PlotMode.WOT_PULLS -> PullsPanelBody(
                logsByRevision = logsByRevision,
                externalLogs = externalLogs,
                selectedLogIds = selectedLogIds,
                onLoadRevisionLogs = onLoadRevisionLogs,
                allDetectedPulls = allDetectedPulls,
                filteredPulls = filteredPulls,
                selectedPullIds = selectedPullIds,
                pullFilter = pullFilter,
                onPullFilterChange = onPullFilterChange,
                units = units,
                showCrank = showCrank,
                entityPalette = entityPalette,
                onTogglePull = onTogglePull,
                onSelectBestPerLog = onSelectBestPerLog,
                onClearPulls = onClearPulls,
                onAddExternalCsv = onAddExternalCsv,
                onToggleExpanded = onToggleExpanded,
                tq = tq,
                modifier = Modifier.weight(1f),
            )

            PlotMode.AGGREGATE_SETS -> AggregateSetsPanelBody(
                cohorts = cohorts,
                cohortResults = cohortResults,
                availableRevisions = availableRevisions,
                otherCars = otherCars,
                pullFilter = pullFilter,
                onPullFilterChange = onPullFilterChange,
                showStdBands = showStdBands,
                onShowStdBandsChange = onShowStdBandsChange,
                showIndividualPulls = showIndividualPulls,
                onShowIndividualPullsChange = onShowIndividualPullsChange,
                entityPalette = entityPalette,
                onAddCohort = onAddCohort,
                onUpdateCohort = onUpdateCohort,
                onRemoveCohort = onRemoveCohort,
                onPickFolderForCohort = onPickFolderForCohort,
                onPickFilesForCohort = onPickFilesForCohort,
                onToggleExpanded = onToggleExpanded,
                tq = tq,
                modifier = Modifier.weight(1f),
            )

            PlotMode.FULL_LOG -> FullLogPanelBody(
                logsByRevision = logsByRevision,
                externalLogs = externalLogs,
                selectedLogIds = selectedLogIds,
                onToggleLog = onToggleLog,
                onSelectAllLogs = onSelectAllLogs,
                onClearAllLogs = onClearAllLogs,
                onAddExternalCsv = onAddExternalCsv,
                onRemoveExternal = onRemoveExternal,
                onToggleExpanded = onToggleExpanded,
                tq = tq,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

// ─────────────────────────────────────────────────────────────────────────────
// Pulls Mode Body (Claude Design PlotterPulls.dc.html)
// ─────────────────────────────────────────────────────────────────────────────

@Composable
private fun PullsPanelBody(
    logsByRevision: List<Pair<Int, List<StoredLog>>>,
    externalLogs: List<ExternalLogSource>,
    selectedLogIds: Set<String>,
    onLoadRevisionLogs: (Int) -> Unit,
    allDetectedPulls: List<PlotterWotPull>,
    filteredPulls: List<PlotterWotPull>,
    selectedPullIds: Set<String>,
    pullFilter: PullFilterConfig,
    onPullFilterChange: (PullFilterConfig) -> Unit,
    units: PlotterUnits,
    showCrank: Boolean,
    entityPalette: List<Color>,
    onTogglePull: (String) -> Unit,
    onSelectBestPerLog: () -> Unit,
    onClearPulls: () -> Unit,
    onAddExternalCsv: () -> Unit,
    onToggleExpanded: () -> Unit,
    tq: TqColors,
    modifier: Modifier = Modifier,
) {
    // Gear filter pills: GEAR  All  2nd  3rd  4th  5th
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Kicker("Gear", modifier = Modifier.padding(end = 6.dp))
        GearFilterPill("All", pullFilter.gearFilter == null, "plotter-gear-filter-all", tq) {
            onPullFilterChange(pullFilter.copy(gearFilter = null))
        }
        listOf(2 to "2nd", 3 to "3rd", 4 to "4th", 5 to "5th").forEach { (g, lbl) ->
            GearFilterPill(lbl, pullFilter.gearFilter == g, "plotter-gear-filter-$g", tq) {
                onPullFilterChange(pullFilter.copy(gearFilter = if (pullFilter.gearFilter == g) null else g))
            }
        }
    }

    // Good pulls only + Best + Clear
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier
                .clickable { onPullFilterChange(pullFilter.copy(goodPullsOnly = !pullFilter.goodPullsOnly)) }
                .testTag("plotter-good-only"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Checkbox(
                checked = pullFilter.goodPullsOnly,
                onCheckedChange = { onPullFilterChange(pullFilter.copy(goodPullsOnly = it)) },
                colors = CheckboxDefaults.colors(checkedColor = tq.violet, checkmarkColor = tq.onAccent),
                modifier = Modifier.size(16.dp),
            )
            Text("Good pulls only", fontSize = 12.5.sp, color = tq.text2)
        }
        Spacer(Modifier.weight(1f))
        AmberLink("Best", "plotter-pulls-best", onClick = onSelectBestPerLog, tq = tq)
        AmberLink("Clear", "plotter-pulls-clear", onClick = onClearPulls, tq = tq)
    }

    // Collapsible revision groups
    val defaultOpenRevs = remember(logsByRevision) {
        logsByRevision.take(2).map { it.first }.toSet()
    }
    var openRevisions by remember(logsByRevision) { mutableStateOf(defaultOpenRevs) }
    var externalGroupOpen by remember { mutableStateOf(true) }

    val filteredByRev = remember(filteredPulls) { filteredPulls.groupBy { it.revision } }
    val allByRev = remember(allDetectedPulls) { allDetectedPulls.groupBy { it.revision } }
    val activeOrdered = remember(filteredPulls, selectedPullIds) {
        filteredPulls.filter { it.pullId in selectedPullIds }
    }
    val isImp = units == PlotterUnits.IMPERIAL
    val pwrUnit = if (showCrank) units.crankPowerLabel.lowercase(Locale.ROOT) else units.wheelPowerLabel.lowercase(Locale.ROOT)

    Column(
        modifier = modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        if (logsByRevision.isEmpty() && externalLogs.isEmpty()) {
            Text(
                text = "No logs stored on this car yet. Import logs into a revision or click + Add CSV… below.",
                fontSize = 12.sp,
                color = tq.text3,
                modifier = Modifier.padding(vertical = 12.dp),
            )
        } else {
            logsByRevision.forEach { (rev, revLogs) ->
                val isOpen = rev in openRevisions
                val anyLoaded = revLogs.any { it.id in selectedLogIds }
                val visPulls = filteredByRev[rev].orEmpty()
                val totalPulls = allByRev[rev].orEmpty()
                val hiddenCount = (totalPulls.size - visPulls.size).coerceAtLeast(0)
                val logWord = if (revLogs.size == 1) "log" else "logs"
                val pullWord = if (visPulls.size == 1) "pull" else "pulls"
                val meta = if (anyLoaded) "${revLogs.size} $logWord · ${visPulls.size} $pullWord" else "${revLogs.size} $logWord"

                RevisionGroupHeader(
                    title = RevisionLogStore.revisionLabel(rev),
                    meta = meta,
                    expanded = isOpen,
                    testTag = "plotter-rev-group-$rev",
                    onClick = {
                        if (!anyLoaded) {
                            onLoadRevisionLogs(rev)
                            openRevisions = openRevisions + rev
                        } else {
                            openRevisions = if (isOpen) openRevisions - rev else openRevisions + rev
                        }
                    },
                    tq = tq,
                )

                if (isOpen) {
                    if (!anyLoaded) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(start = 24.dp, top = 2.dp, bottom = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            AmberLink("Load ${revLogs.size} $logWord", "plotter-load-rev-$rev", onClick = { onLoadRevisionLogs(rev) }, tq = tq)
                        }
                    } else if (visPulls.isEmpty()) {
                        Text(
                            text = if (hiddenCount > 0) {
                                "$hiddenCount other ${if (hiddenCount == 1) "pull" else "pulls"} hidden by the filters"
                            } else {
                                "No WOT pulls detected in ${RevisionLogStore.revisionLabel(rev)}."
                            },
                            fontSize = 11.5.sp,
                            color = tq.text3,
                            modifier = Modifier.padding(start = 24.dp, top = 2.dp, bottom = 10.dp),
                        )
                    } else {
                        visPulls.forEach { pull ->
                            val checked = pull.pullId in selectedPullIds
                            val activeIdx = activeOrdered.indexOfFirst { it.pullId == pull.pullId }
                            val cbAccent = when {
                                !checked -> tq.violet
                                activeOrdered.size > 1 && activeIdx >= 0 -> entityPalette[activeIdx % entityPalette.size]
                                else -> tq.violet
                            }
                            PullRowItem(
                                pull = pull,
                                checked = checked,
                                checkboxAccent = cbAccent,
                                isImp = isImp,
                                showCrank = showCrank,
                                pwrUnit = pwrUnit,
                                onToggle = { onTogglePull(pull.pullId) },
                                tq = tq,
                            )
                        }
                        if (hiddenCount > 0) {
                            Text(
                                text = "$hiddenCount other ${if (hiddenCount == 1) "pull" else "pulls"} hidden by the filters",
                                fontSize = 11.5.sp,
                                color = tq.text3,
                                modifier = Modifier.padding(start = 24.dp, top = 2.dp, bottom = 10.dp),
                            )
                        }
                    }
                }
            }

            if (externalLogs.isNotEmpty()) {
                val extPulls = filteredByRev[null].orEmpty()
                val extAll = allByRev[null].orEmpty()
                val hiddenCount = (extAll.size - extPulls.size).coerceAtLeast(0)
                val logWord = if (externalLogs.size == 1) "log" else "logs"
                val pullWord = if (extPulls.size == 1) "pull" else "pulls"

                RevisionGroupHeader(
                    title = "External",
                    meta = "${externalLogs.size} $logWord · ${extPulls.size} $pullWord",
                    expanded = externalGroupOpen,
                    testTag = "plotter-rev-group-external",
                    onClick = { externalGroupOpen = !externalGroupOpen },
                    tq = tq,
                )
                if (externalGroupOpen) {
                    extPulls.forEach { pull ->
                        val checked = pull.pullId in selectedPullIds
                        val activeIdx = activeOrdered.indexOfFirst { it.pullId == pull.pullId }
                        val cbAccent = when {
                            !checked -> tq.violet
                            activeOrdered.size > 1 && activeIdx >= 0 -> entityPalette[activeIdx % entityPalette.size]
                            else -> tq.violet
                        }
                        PullRowItem(
                            pull = pull,
                            checked = checked,
                            checkboxAccent = cbAccent,
                            isImp = isImp,
                            showCrank = showCrank,
                            pwrUnit = pwrUnit,
                            onToggle = { onTogglePull(pull.pullId) },
                            tq = tq,
                        )
                    }
                    if (hiddenCount > 0) {
                        Text(
                            text = "$hiddenCount other ${if (hiddenCount == 1) "pull" else "pulls"} hidden by the filters",
                            fontSize = 11.5.sp,
                            color = tq.text3,
                            modifier = Modifier.padding(start = 24.dp, top = 2.dp, bottom = 10.dp),
                        )
                    }
                }
            }
        }
    }

    // Bottom footer: + Add CSV…   ‹ Hide
    Row(
        modifier = Modifier.fillMaxWidth().padding(top = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AmberLink("+ Add CSV…", "plotter-add-csv", onClick = onAddExternalCsv, tq = tq)
        Spacer(Modifier.weight(1f))
        MutedLink("‹ Hide", "plotter-panel-toggle", onClick = onToggleExpanded, tq = tq)
    }
}

@Composable
private fun RevisionGroupHeader(
    title: String,
    meta: String,
    expanded: Boolean,
    testTag: String,
    onClick: () -> Unit,
    tq: TqColors,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(38.dp)
            .drawBehind {
                drawLine(tq.line, Offset(0f, 0f), Offset(size.width, 0f), strokeWidth = 1f)
            }
            .clickable(onClick = onClick)
            .padding(top = 8.dp)
            .testTag(testTag),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = title,
            fontFamily = TqFonts.Display,
            fontWeight = FontWeight.Bold,
            fontSize = 15.sp,
            color = tq.text,
        )
        Text(
            text = meta,
            fontSize = 12.sp,
            color = tq.text3,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Text(
            text = if (expanded) "▾" else "▸",
            fontSize = 11.sp,
            fontFamily = TqFonts.Mono,
            color = tq.text3,
        )
    }
}

@Composable
private fun PullRowItem(
    pull: PlotterWotPull,
    checked: Boolean,
    checkboxAccent: Color,
    isImp: Boolean,
    showCrank: Boolean,
    pwrUnit: String,
    onToggle: () -> Unit,
    tq: TqColors,
) {
    val rawPwr = if (showCrank) pull.dyno.peakCrankHp else pull.dyno.peakWhp
    val pwrVal = if (isImp) rawPwr else rawPwr * VehicleDynoProfile.HP_TO_KW
    val qualityDot = when (pull.quality) {
        PullQuality.GOOD -> tq.lime
        PullQuality.INCOMPLETE -> tq.amber
        PullQuality.SHORT -> tq.text3
        PullQuality.NOISY -> tq.coral
    }
    val qualityLabel = when (pull.quality) {
        PullQuality.GOOD -> "Good"
        PullQuality.INCOMPLETE -> "Incomplete"
        PullQuality.SHORT -> "Short"
        PullQuality.NOISY -> "Noisy"
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(6.dp))
            .clickable(onClick = onToggle)
            .padding(vertical = 7.dp, horizontal = 2.dp)
            .testTag("plotter-pull-${pull.pullId}"),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Checkbox(
            checked = checked,
            onCheckedChange = { onToggle() },
            colors = CheckboxDefaults.colors(checkedColor = checkboxAccent, checkmarkColor = tq.onAccent),
            modifier = Modifier.padding(top = 1.dp).size(16.dp),
        )
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(
                text = "Pull ${pull.pullNumber} · ${ordinalGear(pull.gear)}",
                fontSize = 12.5.sp,
                fontFamily = TqFonts.Mono,
                fontWeight = FontWeight.SemiBold,
                color = tq.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "${fmtComma(pull.rpmStart)}–${fmtComma(pull.rpmEnd)} rpm · ${fmt1(pull.durationSec)}s",
                fontSize = 11.5.sp,
                color = tq.text3,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(
                text = if (pwrVal.isFinite() && pwrVal > 0.5) "${fmt0(pwrVal)} $pwrUnit" else "—",
                fontSize = 12.sp,
                fontFamily = TqFonts.Mono,
                fontWeight = FontWeight.Medium,
                color = tq.text,
                maxLines = 1,
            )
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                Box(Modifier.size(6.dp).clip(CircleShape).background(qualityDot))
                Text(qualityLabel, fontSize = 11.5.sp, color = tq.text3, maxLines = 1)
            }
        }
    }
}

// ─────────────────────────────────────────────────────────────────────────────
// Aggregate Sets Mode Body (Claude Design PlotterSets.dc.html)
// ─────────────────────────────────────────────────────────────────────────────

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AggregateSetsPanelBody(
    cohorts: List<LogCohortDefinition>,
    cohortResults: List<AggregatedCohortResult>,
    availableRevisions: List<Int>,
    otherCars: List<Car>,
    pullFilter: PullFilterConfig,
    onPullFilterChange: (PullFilterConfig) -> Unit,
    showStdBands: Boolean,
    onShowStdBandsChange: (Boolean) -> Unit,
    showIndividualPulls: Boolean,
    onShowIndividualPullsChange: (Boolean) -> Unit,
    entityPalette: List<Color>,
    onAddCohort: () -> Unit,
    onUpdateCohort: (LogCohortDefinition) -> Unit,
    onRemoveCohort: (String) -> Unit,
    onPickFolderForCohort: (String) -> Unit,
    onPickFilesForCohort: (String) -> Unit,
    onToggleExpanded: () -> Unit,
    tq: TqColors,
    modifier: Modifier = Modifier,
) {
    val resultsById = remember(cohortResults) { cohortResults.associateBy { it.cohortId } }
    var editingSourceIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var renamingId by remember { mutableStateOf<String?>(null) }
    var editingPullFilter by remember { mutableStateOf(false) }

    Column(
        modifier = modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        cohorts.forEachIndexed { idx, cohort ->
            val color = entityPalette[cohort.colorIndex % entityPalette.size]
            val res = resultsById[cohort.id]
            val editingSources = cohort.id in editingSourceIds
            val isRenaming = renamingId == cohort.id

            val sourceSummary = buildList {
                if (cohort.revisions.isNotEmpty()) add(cohort.revisions.sorted().joinToString(", ") { RevisionLogStore.revisionLabel(it) })
                if (cohort.otherCarIds.isNotEmpty()) {
                    val names = cohort.otherCarIds.mapNotNull { id -> otherCars.firstOrNull { it.id == id }?.name }
                    if (names.isNotEmpty()) add(names.joinToString(", "))
                }
                if (cohort.folders.isNotEmpty()) add("${cohort.folders.size} ${if (cohort.folders.size == 1) "folder" else "folders"}")
                if (cohort.files.isNotEmpty()) add("${cohort.files.size} CSV${if (cohort.files.size == 1) "" else "s"}")
                add(pullFilter.gearFilter?.let { "${ordinalGear(it)} gear" } ?: "all gears")
            }.joinToString(" · ")

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(tq.ink.copy(alpha = 0.025f))
                    .border(1.dp, if (editingSources) color.copy(alpha = 0.55f) else tq.line)
                    .padding(12.dp)
                    .testTag("plotter-cohort-card-$idx"),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                // Header: color square + name (or inline rename input) + Baseline kicker / remove
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(Modifier.size(10.dp).background(color))
                    if (isRenaming) {
                        PillTextInput(
                            value = cohort.name,
                            onValueChange = { onUpdateCohort(cohort.copy(name = it)) },
                            testTag = "plotter-cohort-name-$idx",
                            tq = tq,
                            modifier = Modifier.weight(1f),
                        )
                    } else {
                        Text(
                            text = cohort.name,
                            fontSize = 14.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = tq.text,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                    }
                    if (idx == 0) {
                        Kicker("Baseline")
                    } else if (cohorts.size > 2) {
                        Box(
                            modifier = Modifier
                                .size(20.dp)
                                .clip(CircleShape)
                                .clickable { onRemoveCohort(cohort.id) }
                                .testTag("plotter-cohort-$idx-remove"),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text("×", fontSize = 13.sp, fontFamily = TqFonts.Mono, color = tq.text3)
                        }
                    }
                }

                // Counts & source summary
                val countText = if (res != null && (res.logCount > 0 || res.pullCount > 0)) {
                    "${res.logCount} ${if (res.logCount == 1) "log" else "logs"} · ${res.pullCount} pulls used"
                } else {
                    "No logs assigned yet"
                }
                Text(countText, fontSize = 12.5.sp, color = tq.text2)
                Text(sourceSummary, fontSize = 11.sp, fontFamily = TqFonts.Mono, color = tq.text3, maxLines = 1, overflow = TextOverflow.Ellipsis)

                // Action links
                Row(
                    modifier = Modifier.padding(top = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    AmberLink(
                        label = if (editingSources) "Done editing" else "Edit sources",
                        testTag = "plotter-cohort-$idx-edit-sources",
                        onClick = {
                            editingSourceIds = if (editingSources) editingSourceIds - cohort.id else editingSourceIds + cohort.id
                        },
                        tq = tq,
                    )
                    AmberLink(
                        label = if (isRenaming) "Done" else "Rename",
                        testTag = "plotter-cohort-$idx-rename",
                        onClick = { renamingId = if (isRenaming) null else cohort.id },
                        tq = tq,
                    )
                }

                // Expandable Source Editor (revisions, other cars, folders, CSVs)
                if (editingSources) {
                    HorizontalDivider(color = tq.line, modifier = Modifier.padding(vertical = 4.dp))
                    if (availableRevisions.isNotEmpty()) {
                        Kicker("Revisions")
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            availableRevisions.forEach { rev ->
                                val selected = rev in cohort.revisions
                                CompactPill(
                                    label = RevisionLogStore.revisionLabel(rev),
                                    selected = selected,
                                    accent = color,
                                    testTag = "plotter-cohort-$idx-rev-$rev",
                                    onClick = {
                                        val next = if (selected) cohort.revisions - rev else cohort.revisions + rev
                                        onUpdateCohort(cohort.copy(revisions = next))
                                    },
                                )
                            }
                        }
                    }

                    if (otherCars.isNotEmpty()) {
                        Kicker("Other cars")
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            otherCars.forEach { other ->
                                val selected = other.id in cohort.otherCarIds
                                CompactPill(
                                    label = other.name,
                                    selected = selected,
                                    accent = color,
                                    testTag = "plotter-cohort-$idx-car-${other.id}",
                                    onClick = {
                                        val next = if (selected) cohort.otherCarIds - other.id else cohort.otherCarIds + other.id
                                        onUpdateCohort(cohort.copy(otherCarIds = next))
                                    },
                                )
                            }
                        }
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(14.dp), modifier = Modifier.padding(top = 2.dp)) {
                        AmberLink("+ Folder…", "plotter-cohort-$idx-add-folder", onClick = { onPickFolderForCohort(cohort.id) }, tq = tq)
                        AmberLink("+ CSVs…", "plotter-cohort-$idx-add-files", onClick = { onPickFilesForCohort(cohort.id) }, tq = tq)
                    }

                    cohort.folders.forEach { folder ->
                        Row(
                            modifier = Modifier.fillMaxWidth().background(tq.plate2).padding(horizontal = 8.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = folder.name,
                                fontSize = 11.sp,
                                fontFamily = TqFonts.Mono,
                                color = tq.text2,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = "×",
                                fontSize = 13.sp,
                                fontFamily = TqFonts.Mono,
                                color = tq.text3,
                                modifier = Modifier.clickable { onUpdateCohort(cohort.copy(folders = cohort.folders - folder)) },
                            )
                        }
                    }
                    if (cohort.files.isNotEmpty()) {
                        Row(
                            modifier = Modifier.fillMaxWidth().background(tq.plate2).padding(horizontal = 8.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "${cohort.files.size} external CSV file(s)",
                                fontSize = 11.sp,
                                fontFamily = TqFonts.Mono,
                                color = tq.text2,
                                modifier = Modifier.weight(1f),
                            )
                            AmberLink("Clear", "plotter-cohort-$idx-clear-files", onClick = { onUpdateCohort(cohort.copy(files = emptyList())) }, tq = tq)
                        }
                    }
                }
            }
        }

        // + Add set   2 of 6
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.padding(top = 2.dp),
        ) {
            AmberLink("+ Add set", "plotter-add-cohort", enabled = cohorts.size < 6, onClick = onAddCohort, tq = tq)
            Text("${cohorts.size} of 6", fontSize = 12.sp, color = tq.text3)
        }
    }

    // Bottom pinned SHOW & PULLS USED block
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .drawBehind {
                drawLine(tq.line, Offset(0f, 0f), Offset(size.width, 0f), strokeWidth = 1f)
            }
            .padding(top = 12.dp),
        verticalArrangement = Arrangement.spacedBy(9.dp),
    ) {
        Kicker("Show")
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { onShowStdBandsChange(!showStdBands) }
                .testTag("plotter-show-bands"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Checkbox(
                checked = showStdBands,
                onCheckedChange = onShowStdBandsChange,
                colors = CheckboxDefaults.colors(checkedColor = tq.violet, checkmarkColor = tq.onAccent),
                modifier = Modifier.size(16.dp),
            )
            Text("±1σ band around each mean", fontSize = 12.5.sp, color = tq.text2)
        }
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { onShowIndividualPullsChange(!showIndividualPulls) }
                .testTag("plotter-show-individual-pulls"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Checkbox(
                checked = showIndividualPulls,
                onCheckedChange = onShowIndividualPullsChange,
                colors = CheckboxDefaults.colors(checkedColor = tq.violet, checkmarkColor = tq.onAccent),
                modifier = Modifier.size(16.dp),
            )
            Text("Every pull behind it", fontSize = 12.5.sp, color = tq.text2)
        }

        Kicker("Pulls used", modifier = Modifier.padding(top = 4.dp))
        val gearDesc = pullFilter.gearFilter?.let { "${ordinalGear(it)} gear" } ?: "All gears"
        val qualDesc = if (pullFilter.goodPullsOnly) "good pulls only" else "all pulls"
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text("$gearDesc · $qualDesc", fontSize = 12.5.sp, color = tq.text2, maxLines = 1, overflow = TextOverflow.Ellipsis)
            AmberLink(
                label = if (editingPullFilter) "Done" else "Change",
                testTag = "plotter-sets-filter-change",
                onClick = { editingPullFilter = !editingPullFilter },
                tq = tq,
            )
        }

        if (editingPullFilter) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                GearFilterPill("All", pullFilter.gearFilter == null, "plotter-sets-gear-all", tq) {
                    onPullFilterChange(pullFilter.copy(gearFilter = null))
                }
                listOf(2 to "2nd", 3 to "3rd", 4 to "4th", 5 to "5th").forEach { (g, lbl) ->
                    GearFilterPill(lbl, pullFilter.gearFilter == g, "plotter-sets-gear-$g", tq) {
                        onPullFilterChange(pullFilter.copy(gearFilter = if (pullFilter.gearFilter == g) null else g))
                    }
                }
            }
            Row(
                modifier = Modifier.clickable { onPullFilterChange(pullFilter.copy(goodPullsOnly = !pullFilter.goodPullsOnly)) },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Checkbox(
                    checked = pullFilter.goodPullsOnly,
                    onCheckedChange = { onPullFilterChange(pullFilter.copy(goodPullsOnly = it)) },
                    colors = CheckboxDefaults.colors(checkedColor = tq.violet, checkmarkColor = tq.onAccent),
                    modifier = Modifier.size(16.dp),
                )
                Text("Good pulls only", fontSize = 12.sp, color = tq.text2)
            }
        }
    }

    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Spacer(Modifier.weight(1f))
        MutedLink("‹ Hide", "plotter-panel-toggle", onClick = onToggleExpanded, tq = tq)
    }
}

// ─────────────────────────────────────────────────────────────────────────────
// Full Log Mode Body
// ─────────────────────────────────────────────────────────────────────────────

@Composable
private fun FullLogPanelBody(
    logsByRevision: List<Pair<Int, List<StoredLog>>>,
    externalLogs: List<ExternalLogSource>,
    selectedLogIds: Set<String>,
    onToggleLog: (String) -> Unit,
    onSelectAllLogs: () -> Unit,
    onClearAllLogs: () -> Unit,
    onAddExternalCsv: () -> Unit,
    onRemoveExternal: (String) -> Unit,
    onToggleExpanded: () -> Unit,
    tq: TqColors,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Kicker("Car logs (${selectedLogIds.size})")
        Spacer(Modifier.weight(1f))
        AmberLink("All", "plotter-logs-all", onClick = onSelectAllLogs, tq = tq)
        AmberLink("Clear", "plotter-logs-clear", onClick = onClearAllLogs, tq = tq)
    }

    Column(
        modifier = modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        if (logsByRevision.isEmpty() && externalLogs.isEmpty()) {
            Text(
                text = "No logs stored on this car yet. Import logs into a revision or click + Add CSV… below.",
                fontSize = 12.sp,
                color = tq.text3,
                modifier = Modifier.padding(vertical = 10.dp),
            )
        } else {
            logsByRevision.forEach { (rev, revLogs) ->
                val loadedInRev = revLogs.count { it.id in selectedLogIds }
                RevisionGroupHeader(
                    title = RevisionLogStore.revisionLabel(rev),
                    meta = "$loadedInRev of ${revLogs.size} selected",
                    expanded = true,
                    testTag = "plotter-fulllog-rev-$rev",
                    onClick = {},
                    tq = tq,
                )
                revLogs.forEach { log ->
                    val checked = log.id in selectedLogIds
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(6.dp))
                            .clickable { onToggleLog(log.id) }
                            .padding(horizontal = 4.dp, vertical = 6.dp)
                            .testTag("plotter-log-row-${log.id}"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Checkbox(
                            checked = checked,
                            onCheckedChange = { onToggleLog(log.id) },
                            colors = CheckboxDefaults.colors(checkedColor = tq.violet, checkmarkColor = tq.onAccent),
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text = log.name,
                            fontSize = 12.sp,
                            fontFamily = TqFonts.Mono,
                            color = if (checked) tq.text else tq.text2,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }

            if (externalLogs.isNotEmpty()) {
                RevisionGroupHeader(
                    title = "External",
                    meta = "${externalLogs.size} CSV",
                    expanded = true,
                    testTag = "plotter-fulllog-external",
                    onClick = {},
                    tq = tq,
                )
                externalLogs.forEach { ext ->
                    val checked = ext.id in selectedLogIds
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(6.dp))
                            .clickable { onToggleLog(ext.id) }
                            .padding(horizontal = 4.dp, vertical = 6.dp)
                            .testTag("plotter-log-row-${ext.id}"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Checkbox(
                            checked = checked,
                            onCheckedChange = { onToggleLog(ext.id) },
                            colors = CheckboxDefaults.colors(checkedColor = tq.violet, checkmarkColor = tq.onAccent),
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text = ext.file.name,
                            fontSize = 12.sp,
                            fontFamily = TqFonts.Mono,
                            color = if (checked) tq.text else tq.text2,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        Text(
                            text = "×",
                            fontSize = 13.sp,
                            fontFamily = TqFonts.Mono,
                            color = tq.text3,
                            modifier = Modifier.clickable { onRemoveExternal(ext.id) },
                        )
                    }
                }
            }
        }
    }

    Row(modifier = Modifier.fillMaxWidth().padding(top = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        AmberLink("+ Add CSV…", "plotter-add-csv", onClick = onAddExternalCsv, tq = tq)
        Spacer(Modifier.weight(1f))
        MutedLink("‹ Hide", "plotter-panel-toggle", onClick = onToggleExpanded, tq = tq)
    }
}

// ─────────────────────────────────────────────────────────────────────────────
// Right-Side 380dp Dyno Setup Slide-Over Drawer (PlotterSetup.dc.html)
// ─────────────────────────────────────────────────────────────────────────────

@Composable
internal fun BoxScope.DynoSetupDrawer(
    profile: VehicleDynoProfile,
    onProfileChange: (VehicleDynoProfile) -> Unit,
    units: PlotterUnits,
    onUnitsChange: (PlotterUnits) -> Unit,
    etRanges: List<EtRangeSpec>,
    onAddEtRange: (EtRangeSpec) -> Unit,
    onRemoveEtRange: (String) -> Unit,
    pullFilter: PullFilterConfig,
    onPullFilterChange: (PullFilterConfig) -> Unit,
    onDismiss: () -> Unit,
) {
    val tq = TqTheme.colors
    val isImp = units == PlotterUnits.IMPERIAL
    var gearsExpanded by remember { mutableStateOf(false) }
    var addingEt by remember { mutableStateOf(false) }
    var presetMenuOpen by remember { mutableStateOf(false) }

    // Click-outside subtle scrim
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.22f))
            .clickable(onClick = onDismiss),
    )

    Box(
        modifier = Modifier
            .align(Alignment.CenterEnd)
            .padding(top = 14.dp, bottom = 14.dp, end = 20.dp)
            .width(380.dp)
            .fillMaxHeight()
            .shadow(28.dp, RoundedCornerShape(14.dp))
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent()
                        event.changes.forEach { it.consume() }
                    }
                }
            }
            .testTag("plotter-setup-drawer"),
    ) {
        Plate(
            variant = PlateVariant.Highlighted,
            contentPadding = PaddingValues(0.dp),
            modifier = Modifier.fillMaxSize(),
        ) {
            // Drawer Header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .drawBehind {
                        drawLine(tq.line, Offset(0f, size.height - 0.5f), Offset(size.width, size.height - 0.5f), strokeWidth = 1f)
                    }
                    .padding(start = 20.dp, end = 18.dp, top = 14.dp, bottom = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Dyno setup",
                        fontFamily = TqFonts.Display,
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 18.sp,
                        color = tq.text,
                    )
                    Text(
                        text = "Saved with this car",
                        fontSize = 12.sp,
                        color = tq.text3,
                    )
                }
                Box(
                    modifier = Modifier
                        .height(36.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .border(1.dp, tq.outlineBorder, RoundedCornerShape(999.dp))
                        .clickable(onClick = onDismiss)
                        .padding(horizontal = 16.dp)
                        .testTag("plotter-setup-done"),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "DONE",
                        fontSize = 11.5.sp,
                        fontFamily = TqFonts.Mono,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 1.3.sp,
                        color = tq.text,
                    )
                }
            }

            // Drawer Scrollable Form Body
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 20.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                // ── READOUT ──────────────────────────────────────────────
                Kicker("Readout")

                SetupFormRow("Power at", tq) {
                    PlotterSegmentedPill(
                        options = listOf(false, true),
                        selected = profile.showCrankEstimate,
                        label = { if (it) "Crank" else "Wheel" },
                        testTagFor = { if (it) "plotter-basis-crank" else "plotter-basis-wheel" },
                        onSelect = { onProfileChange(profile.copy(showCrankEstimate = it)) },
                        tq = tq,
                    )
                }

                SetupFormRow("Drivetrain loss", tq) {
                    PillNumericField(
                        value = fmt0(profile.drivetrainLossPct),
                        suffix = "%",
                        testTag = "plotter-drivetrain-loss",
                        tq = tq,
                        onCommit = { v -> if (v in 0.0..35.0) onProfileChange(profile.copy(drivetrainLossPct = v)) },
                    )
                }

                SetupFormRow("Correction", tq) {
                    PlotterSegmentedPill(
                        options = listOf(
                            DynoCorrectionStandard.UNCORRECTED,
                            DynoCorrectionStandard.SAE_J1349,
                            DynoCorrectionStandard.STD_J607,
                        ),
                        selected = profile.correctionStandard,
                        label = {
                            when (it) {
                                DynoCorrectionStandard.UNCORRECTED -> "Off"
                                DynoCorrectionStandard.SAE_J1349 -> "SAE"
                                DynoCorrectionStandard.STD_J607 -> "STD"
                            }
                        },
                        testTagFor = { "plotter-corr-${it.name}" },
                        onSelect = { onProfileChange(profile.copy(correctionStandard = it)) },
                        tq = tq,
                    )
                }

                SetupFormRow("Units", tq) {
                    PlotterSegmentedPill(
                        options = listOf(PlotterUnits.IMPERIAL, PlotterUnits.METRIC),
                        selected = units,
                        label = { if (it == PlotterUnits.IMPERIAL) "Imperial" else "Metric" },
                        testTagFor = { if (it == PlotterUnits.IMPERIAL) "plotter-units-imperial" else "plotter-units-metric" },
                        onSelect = onUnitsChange,
                        tq = tq,
                    )
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp)
                        .clickable { onProfileChange(profile.copy(requireLoggedDataForSae = !profile.requireLoggedDataForSae)) }
                        .testTag("plotter-sae-require-logged"),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Checkbox(
                        checked = profile.requireLoggedDataForSae,
                        onCheckedChange = { onProfileChange(profile.copy(requireLoggedDataForSae = it)) },
                        colors = CheckboxDefaults.colors(checkedColor = tq.violet, checkmarkColor = tq.onAccent),
                        modifier = Modifier.size(16.dp),
                    )
                    Text("Only apply SAE when log carries baro data", fontSize = 12.sp, color = tq.text2)
                }

                if (profile.correctionStandard != DynoCorrectionStandard.UNCORRECTED || !profile.requireLoggedDataForSae) {
                    val tempDisp = if (isImp) profile.ambientTempC * 9.0 / 5.0 + 32.0 else profile.ambientTempC
                    SetupFormRow("Fallback temp", tq) {
                        PillNumericField(
                            value = fmt0(tempDisp),
                            suffix = units.tempLabel,
                            testTag = "plotter-fallback-temp",
                            tq = tq,
                            onCommit = { v ->
                                val cVal = if (isImp) (v - 32.0) * 5.0 / 9.0 else v
                                if (cVal in -30.0..60.0) onProfileChange(profile.copy(ambientTempC = cVal))
                            },
                        )
                    }
                    SetupFormRow("Fallback baro", tq) {
                        PillNumericField(
                            value = fmt0(profile.baroMbar),
                            suffix = "mbar",
                            testTag = "plotter-fallback-baro",
                            tq = tq,
                            onCommit = { v -> if (v in 650.0..1150.0) onProfileChange(profile.copy(baroMbar = v)) },
                        )
                    }
                }

                // ── VEHICLE ──────────────────────────────────────────────
                DrawerSectionKicker("Vehicle", tq)

                SetupFormRow("Preset", tq) {
                    Box(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(36.dp)
                                .clip(RoundedCornerShape(999.dp))
                                .border(1.dp, tq.outlineBorder, RoundedCornerShape(999.dp))
                                .clickable { presetMenuOpen = true }
                                .padding(horizontal = 14.dp)
                                .testTag("plotter-vehicle-preset"),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = profile.name,
                                fontSize = 13.sp,
                                color = tq.text,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Icon(Icons.Default.ArrowDropDown, contentDescription = "Preset", tint = tq.text2, modifier = Modifier.size(16.dp))
                        }
                        DropdownMenu(expanded = presetMenuOpen, onDismissRequest = { presetMenuOpen = false }) {
                            VehicleDynoProfile.ALL_PRESETS.forEach { preset ->
                                DropdownMenuItem(
                                    text = { Text(preset.name, fontSize = 12.5.sp) },
                                    onClick = {
                                        onProfileChange(
                                            preset.copy(
                                                correctionStandard = profile.correctionStandard,
                                                speedSource = profile.speedSource,
                                                smoothingLevel = profile.smoothingLevel,
                                                showCrankEstimate = profile.showCrankEstimate,
                                                requireLoggedDataForSae = profile.requireLoggedDataForSae,
                                                useLoggedAtmosphere = profile.useLoggedAtmosphere,
                                            )
                                        )
                                        presetMenuOpen = false
                                    },
                                )
                            }
                        }
                    }
                }

                val curbDisp = if (isImp) profile.curbWeightLb else profile.curbWeightKg
                val occDisp = if (isImp) profile.occupantCargoLb else profile.occupantCargoKg
                val areaDisp = if (isImp) profile.frontalAreaM2 * VehicleDynoProfile.M2_TO_FT2 else profile.frontalAreaM2

                SetupFormRow("Curb weight", tq) {
                    PillNumericField(
                        value = fmt0(curbDisp),
                        suffix = units.weightLabel,
                        testTag = "plotter-curb-weight",
                        tq = tq,
                        onCommit = { v ->
                            val kg = if (isImp) v * VehicleDynoProfile.LB_TO_KG else v
                            if (kg in 500.0..4500.0) onProfileChange(profile.copy(curbWeightKg = kg))
                        },
                    )
                }

                SetupFormRow("Driver and fuel", tq) {
                    PillNumericField(
                        value = fmt0(occDisp),
                        suffix = units.weightLabel,
                        testTag = "plotter-driver-weight",
                        tq = tq,
                        onCommit = { v ->
                            val kg = if (isImp) v * VehicleDynoProfile.LB_TO_KG else v
                            if (kg in 0.0..600.0) onProfileChange(profile.copy(occupantCargoKg = kg))
                        },
                    )
                }

                SetupFormRow("Drag Cd", tq) {
                    PillNumericField(
                        value = fmt2(profile.dragCoefficientCd),
                        suffix = "",
                        testTag = "plotter-drag-cd",
                        tq = tq,
                        onCommit = { v -> if (v in 0.15..0.80) onProfileChange(profile.copy(dragCoefficientCd = v)) },
                    )
                }

                SetupFormRow("Frontal area", tq) {
                    PillNumericField(
                        value = fmt1(areaDisp),
                        suffix = if (isImp) "ft²" else "m²",
                        testTag = "plotter-frontal-area",
                        tq = tq,
                        onCommit = { v ->
                            val m2 = if (isImp) v * VehicleDynoProfile.FT2_TO_M2 else v
                            if (m2 in 0.8..5.0) onProfileChange(profile.copy(frontalAreaM2 = m2))
                        },
                    )
                }

                SetupFormRow("Rolling Crr", tq) {
                    PillNumericField(
                        value = fmt3(profile.rollingResistanceCrr),
                        suffix = "",
                        testTag = "plotter-rolling-crr",
                        tq = tq,
                        onCommit = { v -> if (v in 0.005..0.05) onProfileChange(profile.copy(rollingResistanceCrr = v)) },
                    )
                }

                SetupFormRow("Road grade", tq) {
                    PillNumericField(
                        value = fmt1(profile.roadGradePct),
                        suffix = "%",
                        testTag = "plotter-road-grade",
                        tq = tq,
                        onCommit = { v -> if (v in -15.0..15.0) onProfileChange(profile.copy(roadGradePct = v)) },
                    )
                }

                // ── TYRES AND GEARING ────────────────────────────────────
                DrawerSectionKicker("Tyres and gearing", tq)

                var tireText by remember(profile.tireSizeSpec) { mutableStateOf(profile.tireSizeSpec) }
                SetupFormRow("Tyre", tq) {
                    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        PillTextInput(
                            value = tireText,
                            onValueChange = { raw ->
                                tireText = raw
                                VehicleDynoProfile.parseTireDiameterMm(raw)?.let { mm ->
                                    onProfileChange(profile.copy(tireSizeSpec = raw.trim(), tireDiameterMm = mm))
                                }
                            },
                            testTag = "plotter-tire-size",
                            tq = tq,
                        )
                        Text(
                            text = "OD ${fmt1(profile.tireDiameterMm / 25.4)} in (${fmt0(profile.tireDiameterMm)} mm)",
                            fontSize = 10.5.sp,
                            fontFamily = TqFonts.Mono,
                            color = tq.text3,
                            modifier = Modifier.padding(start = 12.dp),
                        )
                    }
                }

                SetupFormRow("Speed from", tq) {
                    PlotterSegmentedPill(
                        options = listOf(
                            DynoSpeedSource.AUTO_GEAR_OR_VSS,
                            DynoSpeedSource.RPM_AND_GEARING,
                            DynoSpeedSource.LOGGED_SPEED,
                        ),
                        selected = profile.speedSource,
                        label = {
                            when (it) {
                                DynoSpeedSource.AUTO_GEAR_OR_VSS -> "Auto"
                                DynoSpeedSource.RPM_AND_GEARING -> "Gears"
                                DynoSpeedSource.LOGGED_SPEED -> "VSS"
                            }
                        },
                        testTagFor = { "plotter-speed-${it.name}" },
                        onSelect = { onProfileChange(profile.copy(speedSource = it)) },
                        tq = tq,
                    )
                }

                val gearCount = maxOf(6, profile.gearRatios.keys.maxOrNull() ?: 6)
                SetupFormRow("Gear ratios", tq) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text("$gearCount gears and final drive", fontSize = 13.sp, color = tq.text)
                        AmberLink(
                            label = if (gearsExpanded) "Done" else "Edit",
                            testTag = "plotter-gears-edit",
                            onClick = { gearsExpanded = !gearsExpanded },
                            tq = tq,
                        )
                    }
                }

                if (gearsExpanded) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(tq.ink.copy(alpha = 0.025f))
                            .border(1.dp, tq.line)
                            .padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            CompactLabeledPillNumber(
                                label = if (profile.secondaryFinalDriveRatio != null) "FD1" else "Final drive",
                                value = fmt3(profile.finalDriveRatio),
                                testTag = "plotter-final-drive",
                                modifier = Modifier.weight(1f),
                                tq = tq,
                                onCommit = { v -> if (v in 1.5..8.0) onProfileChange(profile.copy(finalDriveRatio = v)) },
                            )
                            if (profile.secondaryFinalDriveRatio != null) {
                                CompactLabeledPillNumber(
                                    label = "FD2",
                                    value = fmt3(profile.secondaryFinalDriveRatio),
                                    testTag = "plotter-final-drive-2",
                                    modifier = Modifier.weight(1f),
                                    tq = tq,
                                    onCommit = { v -> if (v in 1.5..8.0) onProfileChange(profile.copy(secondaryFinalDriveRatio = v)) },
                                )
                            }
                            CompactLabeledPillNumber(
                                label = "Default G",
                                value = profile.defaultGear.toString(),
                                testTag = "plotter-default-gear",
                                modifier = Modifier.width(74.dp),
                                tq = tq,
                                onCommit = { v -> onProfileChange(profile.copy(defaultGear = v.toInt().coerceIn(1, 7))) },
                            )
                        }

                        (1..gearCount).toList().chunked(3).forEach { rowGears ->
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                rowGears.forEach { g ->
                                    CompactLabeledPillNumber(
                                        label = "G$g",
                                        value = fmt3(profile.gearRatios[g] ?: 1.0),
                                        testTag = "plotter-gear-ratio-$g",
                                        modifier = Modifier.weight(1f),
                                        tq = tq,
                                        onCommit = { v ->
                                            if (v in 0.4..6.0) {
                                                val updated = profile.gearRatios.toMutableMap()
                                                updated[g] = v
                                                onProfileChange(profile.copy(gearRatios = updated))
                                            }
                                        },
                                    )
                                }
                            }
                        }

                        profile.totalRatioForGear(profile.defaultGear)?.let { total ->
                            Text(
                                text = "G${profile.defaultGear} overall ratio: ${fmt3(profile.gearRatios[profile.defaultGear] ?: 1.0)} × ${fmt3(profile.finalDriveForGear(profile.defaultGear))} = ${fmt3(total)}:1",
                                fontSize = 10.5.sp,
                                fontFamily = TqFonts.Mono,
                                color = tq.text3,
                            )
                        }
                    }
                }

                // ── SMOOTHING ────────────────────────────────────────────
                DrawerSectionKicker("Smoothing", tq)
                Row(
                    modifier = Modifier.fillMaxWidth().heightIn(min = 42.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Row(modifier = Modifier.width(118.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("Strength", fontSize = 13.sp, color = tq.text2)
                        Text(
                            text = profile.smoothingLevel.toString(),
                            fontSize = 13.sp,
                            fontFamily = TqFonts.Mono,
                            fontWeight = FontWeight.SemiBold,
                            color = tq.text,
                        )
                    }
                    Slider(
                        value = profile.smoothingLevel.toFloat(),
                        onValueChange = { onProfileChange(profile.copy(smoothingLevel = it.toInt().coerceIn(0, 7))) },
                        valueRange = 0f..7f,
                        steps = 6,
                        colors = SliderDefaults.colors(
                            thumbColor = tq.violet,
                            activeTrackColor = tq.violet,
                            inactiveTrackColor = tq.line,
                        ),
                        modifier = Modifier.weight(1f).testTag("plotter-smoothing-slider"),
                    )
                }

                // ── TIMES (Custom ET Ranges) ─────────────────────────────
                DrawerSectionKicker("Times", tq)
                Column(modifier = Modifier.fillMaxWidth()) {
                    etRanges.forEach { spec ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 38.dp)
                                .drawBehind {
                                    drawLine(tq.rowLine, Offset(0f, size.height - 0.5f), Offset(size.width, size.height - 0.5f), strokeWidth = 1f)
                                }
                                .testTag("plotter-et-chip-${spec.id}"),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = spec.label,
                                fontSize = 12.5.sp,
                                fontFamily = TqFonts.Mono,
                                color = tq.text,
                                modifier = Modifier.weight(1f),
                            )
                            Box(
                                modifier = Modifier
                                    .size(24.dp)
                                    .clip(CircleShape)
                                    .clickable { onRemoveEtRange(spec.id) }
                                    .testTag("plotter-et-remove-${spec.id}"),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text("×", fontSize = 14.sp, fontFamily = TqFonts.Mono, color = tq.text3)
                            }
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth().height(38.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        AmberLink(
                            label = if (addingEt) "Hide range builder" else "+ Add a speed or rpm range",
                            testTag = "plotter-et-add-toggle",
                            onClick = { addingEt = !addingEt },
                            tq = tq,
                        )
                    }

                    if (addingEt) {
                        var newKind by remember { mutableStateOf(EtRangeKind.SPEED_MPH) }
                        var newStart by remember { mutableStateOf("60") }
                        var newEnd by remember { mutableStateOf("90") }

                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(tq.ink.copy(alpha = 0.025f))
                                .border(1.dp, tq.line)
                                .padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            PlotterSegmentedPill(
                                options = EtRangeKind.entries,
                                selected = newKind,
                                label = { it.unitLabel },
                                testTagFor = { "plotter-et-kind-${it.name}" },
                                onSelect = { newKind = it },
                                tq = tq,
                            )
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                PillTextInput(
                                    value = newStart,
                                    onValueChange = { newStart = it },
                                    placeholder = "From",
                                    testTag = "plotter-et-start",
                                    tq = tq,
                                    modifier = Modifier.weight(1f),
                                )
                                Text("–", fontSize = 13.sp, color = tq.text3)
                                PillTextInput(
                                    value = newEnd,
                                    onValueChange = { newEnd = it },
                                    placeholder = "To",
                                    testTag = "plotter-et-end",
                                    tq = tq,
                                    modifier = Modifier.weight(1f),
                                )
                                val canAdd = run {
                                    val a = newStart.parseDecimalOrNull()
                                    val b = newEnd.parseDecimalOrNull()
                                    a != null && b != null && b > a && a >= 0.0
                                }
                                Box(
                                    modifier = Modifier
                                        .height(34.dp)
                                        .clip(RoundedCornerShape(999.dp))
                                        .background(if (canAdd) tq.violetFill else Color.Transparent)
                                        .border(1.dp, if (canAdd) tq.violet else tq.line, RoundedCornerShape(999.dp))
                                        .clickable(enabled = canAdd) {
                                            val a = newStart.parseDecimalOrNull() ?: return@clickable
                                            val b = newEnd.parseDecimalOrNull() ?: return@clickable
                                            if (b > a && a >= 0.0) {
                                                onAddEtRange(EtRangeSpec.create(newKind, a, b))
                                            }
                                        }
                                        .padding(horizontal = 12.dp)
                                        .testTag("plotter-et-add"),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = "Add",
                                        fontSize = 11.5.sp,
                                        fontFamily = TqFonts.Mono,
                                        fontWeight = FontWeight.SemiBold,
                                        color = if (canAdd) tq.text else tq.text3,
                                    )
                                }
                            }
                        }
                    }
                }

                // ── PULL DETECTION ───────────────────────────────────────
                DrawerSectionKicker("Pull detection", tq)

                SetupFormRow("Min throttle", tq) {
                    PillNumericField(
                        value = fmt0(pullFilter.minThrottlePct),
                        suffix = "%",
                        testTag = "plotter-min-throttle",
                        tq = tq,
                        onCommit = { v -> if (v in 20.0..100.0) onPullFilterChange(pullFilter.copy(minThrottlePct = v)) },
                    )
                }

                SetupFormRow("Min rpm span", tq) {
                    PillNumericField(
                        value = fmt0(pullFilter.minRpmSpan),
                        suffix = "rpm",
                        testTag = "plotter-min-rpm-span",
                        tq = tq,
                        onCommit = { v -> if (v in 200.0..6000.0) onPullFilterChange(pullFilter.copy(minRpmSpan = v)) },
                    )
                }

                SetupFormRow("Clip rpm", tq) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        PillNumericField(
                            value = pullFilter.rpmMinClip?.let { fmt0(it) } ?: "",
                            placeholder = "Min",
                            suffix = "",
                            allowBlank = true,
                            testTag = "plotter-clip-rpm-min",
                            tq = tq,
                            modifier = Modifier.weight(1f),
                            onClear = { onPullFilterChange(pullFilter.copy(rpmMinClip = null)) },
                            onCommit = { v -> onPullFilterChange(pullFilter.copy(rpmMinClip = v.takeIf { it > 0.0 })) },
                        )
                        PillNumericField(
                            value = pullFilter.rpmMaxClip?.let { fmt0(it) } ?: "",
                            placeholder = "Max",
                            suffix = "",
                            allowBlank = true,
                            testTag = "plotter-clip-rpm-max",
                            tq = tq,
                            modifier = Modifier.weight(1f),
                            onClear = { onPullFilterChange(pullFilter.copy(rpmMaxClip = null)) },
                            onCommit = { v -> onPullFilterChange(pullFilter.copy(rpmMaxClip = v.takeIf { it > 0.0 })) },
                        )
                    }
                }

                Spacer(Modifier.height(10.dp))
            }
        }
    }
}

// ─────────────────────────────────────────────────────────────────────────────
// Shared TracQi Micro-Controls matching the Claude Design Spec
// ─────────────────────────────────────────────────────────────────────────────

@Composable
internal fun <T> PlotterSegmentedPill(
    options: List<T>,
    selected: T,
    label: (T) -> String,
    testTagFor: (T) -> String,
    onSelect: (T) -> Unit,
    tq: TqColors,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(999.dp))
            .border(1.dp, tq.outlineBorder, RoundedCornerShape(999.dp))
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        options.forEach { option ->
            val on = option == selected
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(29.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(if (on) tq.violetFill else Color.Transparent)
                    .border(
                        width = 1.dp,
                        color = if (on) tq.violet.copy(alpha = 0.60f) else Color.Transparent,
                        shape = RoundedCornerShape(999.dp),
                    )
                    .clickable { onSelect(option) }
                    .padding(horizontal = 4.dp)
                    .testTag(testTagFor(option)),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = label(option).uppercase(Locale.ROOT),
                    fontSize = 10.5.sp,
                    fontFamily = TqFonts.Mono,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.0.sp,
                    color = if (on) tq.text else tq.text2,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun GearFilterPill(
    label: String,
    selected: Boolean,
    testTag: String,
    tq: TqColors,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .height(26.dp)
            .clip(RoundedCornerShape(999.dp))
            .background(if (selected) tq.violetFill else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp)
            .testTag(testTag),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            fontSize = 11.5.sp,
            fontFamily = TqFonts.Mono,
            fontWeight = FontWeight.SemiBold,
            color = if (selected) tq.text else tq.text2,
            maxLines = 1,
        )
    }
}

@Composable
internal fun AmberLink(
    label: String,
    testTag: String,
    tq: TqColors,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Text(
        text = label,
        fontSize = 12.sp,
        fontFamily = TqFonts.Mono,
        fontWeight = FontWeight.SemiBold,
        color = if (enabled) tq.amber else tq.amber.copy(alpha = 0.45f),
        maxLines = 1,
        modifier = Modifier
            .then(if (enabled) Modifier.clickable(onClick = onClick) else Modifier)
            .testTag(testTag),
    )
}

@Composable
internal fun MutedLink(
    label: String,
    testTag: String,
    tq: TqColors,
    onClick: () -> Unit,
) {
    Text(
        text = label,
        fontSize = 12.sp,
        fontFamily = TqFonts.Mono,
        fontWeight = FontWeight.SemiBold,
        color = tq.text2,
        maxLines = 1,
        modifier = Modifier
            .clickable(onClick = onClick)
            .testTag(testTag),
    )
}

@Composable
private fun DrawerSectionKicker(title: String, tq: TqColors) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 12.dp, bottom = 2.dp)
            .drawBehind {
                drawLine(tq.line, Offset(0f, 0f), Offset(size.width, 0f), strokeWidth = 1f)
            }
            .padding(top = 12.dp),
    ) {
        Kicker(title)
    }
}

@Composable
private fun SetupFormRow(
    label: String,
    tq: TqColors,
    content: @Composable BoxScope.() -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 42.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = label,
            fontSize = 13.sp,
            color = tq.text2,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.width(114.dp),
        )
        Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart, content = content)
    }
}

@Composable
private fun PillTextInput(
    value: String,
    onValueChange: (String) -> Unit,
    testTag: String,
    tq: TqColors,
    placeholder: String = "",
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(35.dp)
            .clip(RoundedCornerShape(999.dp))
            .background(tq.ink.copy(alpha = 0.02f))
            .border(1.dp, tq.outlineBorder, RoundedCornerShape(999.dp))
            .padding(horizontal = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            if (value.isEmpty() && placeholder.isNotEmpty()) {
                Text(placeholder, fontSize = 12.5.sp, fontFamily = TqFonts.Mono, color = tq.text3, maxLines = 1)
            }
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                singleLine = true,
                textStyle = TextStyle(fontSize = 12.5.sp, fontFamily = TqFonts.Mono, fontWeight = FontWeight.Medium, color = tq.text),
                cursorBrush = SolidColor(tq.violet),
                modifier = Modifier.fillMaxWidth().testTag(testTag),
            )
        }
    }
}

@Composable
private fun PillNumericField(
    value: String,
    suffix: String,
    testTag: String,
    tq: TqColors,
    placeholder: String = "",
    allowBlank: Boolean = false,
    onClear: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    onCommit: (Double) -> Unit,
) {
    var text by remember(value) { mutableStateOf(value) }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(35.dp)
            .clip(RoundedCornerShape(999.dp))
            .background(tq.ink.copy(alpha = 0.02f))
            .border(1.dp, tq.outlineBorder, RoundedCornerShape(999.dp))
            .padding(horizontal = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            if (text.isEmpty() && placeholder.isNotEmpty()) {
                Text(placeholder, fontSize = 12.5.sp, fontFamily = TqFonts.Mono, color = tq.text3, maxLines = 1)
            }
            BasicTextField(
                value = text,
                onValueChange = { raw ->
                    text = raw
                    if (raw.isBlank() && allowBlank) {
                        onClear?.invoke()
                    } else {
                        raw.parseDecimalOrNull()?.let(onCommit)
                    }
                },
                singleLine = true,
                textStyle = TextStyle(fontSize = 12.5.sp, fontFamily = TqFonts.Mono, fontWeight = FontWeight.Medium, color = tq.text),
                cursorBrush = SolidColor(tq.violet),
                modifier = Modifier.fillMaxWidth().testTag(testTag),
            )
        }
        if (suffix.isNotBlank()) {
            Text(suffix, fontSize = 11.5.sp, fontFamily = TqFonts.Mono, color = tq.text3, maxLines = 1)
        }
    }
}

@Composable
private fun CompactLabeledPillNumber(
    label: String,
    value: String,
    testTag: String,
    tq: TqColors,
    modifier: Modifier = Modifier,
    onCommit: (Double) -> Unit,
) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(label, fontSize = 10.sp, fontFamily = TqFonts.Mono, color = tq.text3, maxLines = 1)
        PillNumericField(value = value, suffix = "", testTag = testTag, tq = tq, onCommit = onCommit)
    }
}

@Composable
internal fun CompactPill(
    label: String,
    selected: Boolean,
    accent: Color,
    testTag: String? = null,
    onClick: () -> Unit,
) {
    val tq = TqTheme.colors
    val mod = Modifier
        .clip(RoundedCornerShape(999.dp))
        .background(if (selected) accent.copy(alpha = 0.20f) else Color.Transparent)
        .border(1.dp, if (selected) accent.copy(alpha = 0.7f) else tq.outlineBorder, RoundedCornerShape(999.dp))
        .clickable(onClick = onClick)
        .padding(horizontal = 9.dp, vertical = 4.dp)
        .let { if (testTag != null) it.testTag(testTag) else it }
    Text(
        text = label,
        fontSize = 11.sp,
        fontFamily = TqFonts.Mono,
        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
        color = if (selected) tq.text else tq.text2,
        maxLines = 1,
        modifier = mod,
    )
}

internal fun ordinalGear(gear: Int): String = when (gear) {
    1 -> "1st"
    2 -> "2nd"
    3 -> "3rd"
    else -> "${gear}th"
}

internal fun fmtComma(v: Double): String = NumberFormat.getIntegerInstance(Locale.US).format(v.toLong())
internal fun fmt0(v: Double): String = String.format(Locale.US, "%.0f", v)
internal fun fmt1(v: Double): String = String.format(Locale.US, "%.1f", v)
internal fun fmt2(v: Double): String = String.format(Locale.US, "%.2f", v)
internal fun fmt3(v: Double): String = String.format(Locale.US, "%.3f", v)
