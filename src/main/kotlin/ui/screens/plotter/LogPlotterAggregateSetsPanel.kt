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

// ─────────────────────────────────────────────────────────────────────────────
// Aggregate Sets Mode Body (Claude Design PlotterSets.dc.html)
// ─────────────────────────────────────────────────────────────────────────────

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AggregateSetsPanelBody(
    cohorts: List<LogCohortDefinition>,
    cohortResults: List<AggregatedCohortResult>,
    isLoadingCohorts: Boolean,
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
                val hasSources = cohort.revisions.isNotEmpty() || cohort.otherCarIds.isNotEmpty() ||
                    cohort.folders.isNotEmpty() || cohort.files.isNotEmpty()
                if (isLoadingCohorts && hasSources) {
                    PlotterLoadingRow(
                        label = "Loading set logs…",
                        testTag = "plotter-cohort-loading-$idx",
                        tq = tq,
                    )
                } else {
                    val countText = if (res != null && (res.logCount > 0 || res.pullCount > 0)) {
                        "${res.logCount} ${if (res.logCount == 1) "log" else "logs"} · ${res.pullCount} pulls used"
                    } else if (hasSources) {
                        "No WOT pulls detected"
                    } else {
                        "No logs assigned yet"
                    }
                    Text(countText, style = TqTheme.typography.bodySmall, color = tq.text2)
                }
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

