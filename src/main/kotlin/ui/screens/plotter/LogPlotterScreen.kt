package ui.screens.plotter

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Image
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import data.logs.ProjectAccess
import data.logs.StoredLog
import data.project.Car
import data.project.CurrentProject
import domain.model.logplotter.*
import domain.model.optimizer.PullSegmenter.PullQuality
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ui.components.InteractiveMultiPaneChart
import ui.components.LocalFileChooser
import ui.components.PlotBand
import ui.components.PlotPaneSpec
import ui.components.PlotTrace
import ui.components.exportPlotterPng
import ui.components.tq.Kicker
import ui.theme.TqColors
import ui.theme.TqFonts
import ui.theme.TqTheme
import java.io.File
import java.util.Locale

private enum class SidebarTab(val label: String) {
    LOGS_AND_PULLS("Logs"),
    SETS("Sets"),
    DYNO_SETUP("Dyno"),
    ETS_AND_CHANNELS("ETs & Ch"),
}

private enum class PlotMode(val label: String) {
    WOT_PULLS("WOT Pulls"),
    AGGREGATE_SETS("Aggregate Sets"),
    FULL_LOG("Full Log"),
}

/**
 * Interactive multi-log plotter, Virtual Dyno, arbitrary ET calculator, and Aggregate Cohort
 * comparison screen (e.g. comparing dozens/hundreds of logs between 2.7T vs 2.8T engines or
 * Tune Set A vs Tune Set B, with or without SAE J1349 atmospheric corrections).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LogPlotterScreen(
    car: Car,
    initialLogId: String? = null,
) {
    val tq = TqTheme.colors
    val scope = rememberCoroutineScope()
    val fileChooser = LocalFileChooser.current
    val store by CurrentProject.store.collectAsState()
    val allCustomerCars by store.cars.collectAsState()
    val otherCars = remember(allCustomerCars, car) {
        allCustomerCars.filter { it.customerId == car.customerId && it.id != car.id }
    }
    val logStore = ProjectAccess.logs()
    val logChanges by logStore.changes.collectAsState()

    // All stored logs across every revision of this car (newest revision first)
    val logsByRevision: List<Pair<Int, List<StoredLog>>> = remember(car, logChanges) {
        logStore.listCar(car)
            .entries
            .filter { it.value.isNotEmpty() }
            .sortedByDescending { it.key }
            .map { it.key to it.value }
    }
    val availableRevisions = remember(logsByRevision) { logsByRevision.map { it.first } }
    val allCarLogs: List<StoredLog> = remember(logsByRevision) { logsByRevision.flatMap { it.second } }

    // External CSVs added directly from disk (individual log mode)
    var externalLogs by remember(car.id) { mutableStateOf<List<ExternalLogSource>>(emptyList()) }

    val defaultLogIds = remember(car.id, initialLogId, allCarLogs) {
        when {
            initialLogId != null && allCarLogs.any { it.id == initialLogId } -> setOf(initialLogId)
            else -> {
                val targetRev = car.activeRevision
                    ?: car.revisions.firstOrNull { it.onTheCar }?.number
                    ?: logsByRevision.firstOrNull()?.first
                val revLogs = logsByRevision.firstOrNull { it.first == targetRev }?.second.orEmpty()
                if (revLogs.isNotEmpty()) revLogs.take(3).map { it.id }.toSet()
                else allCarLogs.take(2).map { it.id }.toSet()
            }
        }
    }
    var selectedLogIds by remember(car.id, initialLogId) { mutableStateOf(defaultLogIds) }
    LaunchedEffect(allCarLogs, initialLogId) {
        if (initialLogId != null && allCarLogs.any { it.id == initialLogId }) {
            selectedLogIds = selectedLogIds + initialLogId
        } else if (selectedLogIds.isEmpty() && defaultLogIds.isNotEmpty()) {
            selectedLogIds = defaultLogIds
        }
    }

    // View controls
    var sidebarTab by remember { mutableStateOf(SidebarTab.LOGS_AND_PULLS) }
    var preset by remember { mutableStateOf(PlotterPreset.DYNO) }
    var plotMode by remember { mutableStateOf(PlotMode.WOT_PULLS) }
    var xAxis by remember { mutableStateOf(PlotterXAxis.RPM) }
    var units by remember { mutableStateOf(PlotterUnits.IMPERIAL) }
    var zoomRange by remember { mutableStateOf<Pair<Double, Double>?>(null) }
    var statusNotice by remember { mutableStateOf<String?>(null) }

    // Vehicle dyno profile, pull filters, and custom ET ranges
    var dynoProfile by remember(car.id, car.family) { mutableStateOf(VehicleDynoProfile.defaultFor(car.family)) }
    var pullFilter by remember { mutableStateOf(PullFilterConfig()) }
    var etRanges by remember { mutableStateOf(EtRangeSpec.DEFAULTS) }

    // Custom channel slots
    var customSlots by remember { mutableStateOf<List<CustomChannelSlot>>(emptyList()) }
    var channelSearch by remember { mutableStateOf("") }

    // Aggregate Sets (Cohorts) state — default splits revisions across Set A & Set B when >= 2 revisions exist
    var cohorts by remember(car.id) {
        val revsAsc = availableRevisions.sorted()
        val setARevs = if (revsAsc.size >= 2) revsAsc.take(revsAsc.size / 2).toSet() else revsAsc.toSet()
        val setBRevs = if (revsAsc.size >= 2) revsAsc.drop(revsAsc.size / 2).toSet() else emptySet()
        mutableStateOf(
            listOf(
                LogCohortDefinition("set-a", "Set A (Baseline)", colorIndex = 0, revisions = setARevs),
                LogCohortDefinition("set-b", "Set B (Compare)", colorIndex = 1, revisions = setBRevs),
            )
        )
    }
    var showStdBands by remember { mutableStateOf(true) }
    var showIndividualPullsInSets by remember { mutableStateOf(false) }

    // Load individual selected logs asynchronously
    val selectedStored = remember(allCarLogs, selectedLogIds) { allCarLogs.filter { it.id in selectedLogIds } }
    val selectedExternal = remember(externalLogs, selectedLogIds) { externalLogs.filter { it.id in selectedLogIds } }

    var loadedTables by remember(car.id) { mutableStateOf<List<LogTable>>(emptyList()) }
    var isLoadingLogs by remember { mutableStateOf(false) }

    LaunchedEffect(selectedStored, selectedExternal, car.hack5120) {
        isLoadingLogs = true
        val tables = withContext(Dispatchers.IO) {
            val out = mutableListOf<LogTable>()
            for (log in selectedStored) {
                runCatching {
                    UniversalLogLoader.load(log.file, log.id, "R${log.revision} · ${log.name}", log.revision, car.hack5120)
                }.getOrNull()?.takeIf { it.rowCount > 0 }?.let { out += it }
            }
            for (ext in selectedExternal) {
                runCatching {
                    UniversalLogLoader.load(ext.file, ext.id, ext.file.name, null, car.hack5120)
                }.getOrNull()?.takeIf { it.rowCount > 0 }?.let { out += it }
            }
            out
        }
        loadedTables = tables
        isLoadingLogs = false
    }

    // Load cohort log tables asynchronously (cached per cohort membership so SAE/ET/smoothing toggles are instant!)
    var cohortTablesById by remember(car.id) { mutableStateOf<Map<String, List<LogTable>>>(emptyMap()) }
    var isLoadingCohorts by remember { mutableStateOf(false) }
    var cohortLoadProgress by remember { mutableStateOf<String?>(null) }

    val cohortMembersKey = remember(cohorts, logChanges, allCustomerCars) {
        cohorts.map { c -> Triple(c.id, c.revisions to c.otherCarIds, c.folders.map { it.absolutePath } to c.files.map { it.absolutePath }) }
    }

    LaunchedEffect(plotMode, sidebarTab, cohortMembersKey, car.hack5120) {
        if (plotMode != PlotMode.AGGREGATE_SETS && sidebarTab != SidebarTab.SETS) return@LaunchedEffect
        isLoadingCohorts = true
        val loaded = withContext(Dispatchers.IO) {
            val result = LinkedHashMap<String, List<LogTable>>()
            val parseCache = HashMap<String, LogTable?>()

            fun loadCached(file: File, id: String, label: String, rev: Int?, hack: Boolean): LogTable? {
                val key = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath) + "|$hack"
                val cached = parseCache.getOrPut(key) {
                    runCatching { UniversalLogLoader.load(file, id, label, rev, hack) }.getOrNull()?.takeIf { it.rowCount > 0 }
                }
                return cached?.copy(id = id, label = label, revision = rev)
            }

            for (cohort in cohorts) {
                val memberFiles = LinkedHashMap<String, CohortLogFile>()
                // 1. Selected revisions of this car
                for (rev in cohort.revisions.sorted()) {
                    for (log in logStore.list(car.id, rev)) {
                        val canon = runCatching { log.file.canonicalPath }.getOrDefault(log.file.absolutePath)
                        memberFiles.putIfAbsent(canon, CohortLogFile(log.id, log.file, "R$rev · ${log.name}", rev, car.hack5120))
                    }
                }
                // 2. Other cars of this customer
                for (otherId in cohort.otherCarIds) {
                    val otherCar = allCustomerCars.firstOrNull { it.id == otherId } ?: continue
                    logStore.listCar(otherCar).forEach { (rev, logs) ->
                        for (log in logs) {
                            val canon = runCatching { log.file.canonicalPath }.getOrDefault(log.file.absolutePath)
                            memberFiles.putIfAbsent(canon, CohortLogFile("${otherCar.id}/${log.id}", log.file, "${otherCar.name} R$rev · ${log.name}", rev, otherCar.hack5120))
                        }
                    }
                }
                // 3. Folders scanned recursively
                for (folder in cohort.folders) {
                    for (f in AggregateSetAnalyzer.scanLogFilesInFolder(folder)) {
                        val canon = runCatching { f.canonicalPath }.getOrDefault(f.absolutePath)
                        memberFiles.putIfAbsent(canon, CohortLogFile("folder:$canon", f, "${folder.name}/${f.name}", null, car.hack5120))
                    }
                }
                // 4. Individual external CSVs
                for (f in cohort.files) {
                    val canon = runCatching { f.canonicalPath }.getOrDefault(f.absolutePath)
                    memberFiles.putIfAbsent(canon, CohortLogFile("file:$canon", f, f.name, null, car.hack5120))
                }

                val list = memberFiles.values.toList()
                val tables = mutableListOf<LogTable>()
                list.forEachIndexed { i, entry ->
                    if (list.size > 10 && i % 5 == 0) {
                        cohortLoadProgress = "Loading ${cohort.name}: ${i + 1}/${list.size} logs…"
                    }
                    loadCached(entry.file, entry.id, entry.label, entry.revision, entry.hack5120)?.let { tables += it }
                }
                result[cohort.id] = tables
            }
            result
        }
        cohortTablesById = loaded
        cohortLoadProgress = null
        isLoadingCohorts = false
    }

    // Individual WOT pulls (recomputed immediately on dynoProfile / pullFilter / etRanges change!)
    val allPulls: List<PlotterWotPull> = remember(loadedTables, dynoProfile, pullFilter, etRanges) {
        loadedTables.flatMap { table ->
            VirtualDynoCalculator.segmentAndAnalyzePulls(table, dynoProfile, pullFilter, etRanges)
        }
    }

    var selectedPullIds by remember(car.id) { mutableStateOf<Set<String>>(emptySet()) }
    var userEditedPullSelection by remember(car.id) { mutableStateOf(false) }

    LaunchedEffect(allPulls) {
        val validIds = allPulls.map { it.pullId }.toSet()
        val kept = selectedPullIds.filter { it in validIds }.toSet()
        if (kept.isEmpty() && allPulls.isNotEmpty() && !userEditedPullSelection) {
            val bestPerLog = allPulls.groupBy { it.logId }.values.mapNotNull { group ->
                group.sortedWith(
                    compareByDescending<PlotterWotPull> { it.quality == PullQuality.GOOD }
                        .thenByDescending { it.rpmEnd - it.rpmStart }
                ).firstOrNull()?.pullId
            }.take(4).toSet()
            selectedPullIds = bestPerLog
        } else if (kept.size != selectedPullIds.size) {
            selectedPullIds = kept
        }
    }

    val activePulls = remember(allPulls, selectedPullIds) { allPulls.filter { it.pullId in selectedPullIds } }
    val tablesById = remember(loadedTables) { loadedTables.associateBy { it.id } }

    // Aggregate Cohort Results (recomputed instantaneously when toggling SAE On/Off, Wheel/Crank, ET ranges, smoothing, or gear filter!)
    val cohortResults: List<AggregatedCohortResult> = remember(cohorts, cohortTablesById, dynoProfile, pullFilter, etRanges) {
        cohorts.map { cohort ->
            val tables = cohortTablesById[cohort.id].orEmpty()
            AggregateSetAnalyzer.aggregateCohort(
                cohortId = cohort.id,
                name = cohort.name,
                colorIndex = cohort.colorIndex,
                tables = tables,
                profile = cohort.profileOverride ?: dynoProfile,
                filter = pullFilter,
                etRanges = etRanges,
            )
        }
    }

    val nonEmptyCohortResults = remember(cohortResults) { cohortResults.filter { it.pullCount > 0 } }
    val cohortDeltas: List<CohortDeltaSummary> = remember(nonEmptyCohortResults, etRanges) {
        if (nonEmptyCohortResults.size < 2) emptyList()
        else {
            val base = nonEmptyCohortResults.first()
            nonEmptyCohortResults.drop(1).map { comp -> AggregateSetAnalyzer.compareCohorts(base, comp, etRanges) }
        }
    }

    val availableChannels = remember(loadedTables) {
        val seen = LinkedHashMap<String, LogChannel>()
        for (t in loadedTables) {
            for (ch in t.channels) {
                if (ch.id !in seen) seen[ch.id] = ch
            }
        }
        seen.values.toList()
    }

    // Build synchronized PlotPaneSpecs for the active mode
    val panes = remember(
        preset, plotMode, xAxis, units, dynoProfile.showCrankEstimate,
        activePulls, loadedTables, tablesById, customSlots,
        nonEmptyCohortResults, showStdBands, showIndividualPullsInSets, tq
    ) {
        if (plotMode == PlotMode.AGGREGATE_SETS) {
            buildAggregatePlotPanes(
                preset = preset,
                units = units,
                showCrank = dynoProfile.showCrankEstimate,
                cohorts = nonEmptyCohortResults,
                showStdBands = showStdBands,
                showIndividualPulls = showIndividualPullsInSets,
                palette = tq.chart,
            )
        } else {
            buildPlotPanes(
                preset = preset,
                plotMode = plotMode,
                xAxis = xAxis,
                units = units,
                showCrank = dynoProfile.showCrankEstimate,
                pulls = activePulls,
                tables = loadedTables,
                tablesById = tablesById,
                customSlots = customSlots,
                palette = tq.chart,
            )
        }
    }

    val effectiveXAxis = if (plotMode == PlotMode.AGGREGATE_SETS) PlotterXAxis.RPM else xAxis
    val xUnit = when (effectiveXAxis) {
        PlotterXAxis.RPM -> "RPM"
        PlotterXAxis.PULL_TIME, PlotterXAxis.TIME -> "s"
        PlotterXAxis.SPEED -> units.speedLabel
    }

    Row(
        modifier = Modifier
            .fillMaxSize()
            .background(tq.bg)
            .padding(12.dp)
            .testTag("log-plotter-screen"),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // ── Left Sidebar ─────────────────────────────────────────────────
        Column(
            modifier = Modifier
                .width(322.dp)
                .fillMaxHeight()
                .clip(RoundedCornerShape(10.dp))
                .background(tq.plate1)
                .border(1.dp, tq.line, RoundedCornerShape(10.dp))
                .padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(tq.plate2)
                    .padding(3.dp),
                horizontalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                SidebarTab.entries.forEach { tab ->
                    val active = sidebarTab == tab
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(6.dp))
                            .background(if (active) tq.violet.copy(alpha = 0.24f) else Color.Transparent)
                            .clickable {
                                sidebarTab = tab
                                if (tab == SidebarTab.SETS) {
                                    plotMode = PlotMode.AGGREGATE_SETS
                                    zoomRange = null
                                }
                            }
                            .padding(vertical = 6.dp)
                            .testTag("plotter-sidebar-${tab.name}"),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = tab.label,
                            fontSize = 10.5.sp,
                            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (active) tq.text else tq.text2,
                            maxLines = 1,
                        )
                    }
                }
            }

            Column(
                modifier = Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                when (sidebarTab) {
                    SidebarTab.LOGS_AND_PULLS -> LogsAndPullsSidebar(
                        logsByRevision = logsByRevision,
                        externalLogs = externalLogs,
                        selectedLogIds = selectedLogIds,
                        onToggleLog = { id ->
                            userEditedPullSelection = false
                            selectedLogIds = if (id in selectedLogIds) selectedLogIds - id else selectedLogIds + id
                            zoomRange = null
                        },
                        onAddExternalCsv = {
                            val picked = fileChooser.openMultiple("Open CSV Log Files") { name ->
                                name.endsWith(".csv", ignoreCase = true) || name.endsWith(".log", ignoreCase = true)
                            }
                            if (picked.isNotEmpty()) {
                                val added = picked.map { f -> ExternalLogSource("ext:${f.absolutePath}", f) }
                                val existingIds = externalLogs.map { it.id }.toSet()
                                externalLogs = externalLogs + added.filter { it.id !in existingIds }
                                selectedLogIds = selectedLogIds + added.map { it.id }
                                userEditedPullSelection = false
                                zoomRange = null
                            }
                        },
                        onRemoveExternal = { id ->
                            externalLogs = externalLogs.filterNot { it.id == id }
                            selectedLogIds = selectedLogIds - id
                        },
                        pulls = allPulls,
                        selectedPullIds = selectedPullIds,
                        pullFilter = pullFilter,
                        onPullFilterChange = { pullFilter = it; zoomRange = null },
                        etRanges = etRanges,
                        units = units,
                        showCrank = dynoProfile.showCrankEstimate,
                        palette = tq.chart,
                        onTogglePull = { pid ->
                            userEditedPullSelection = true
                            selectedPullIds = if (pid in selectedPullIds) selectedPullIds - pid else selectedPullIds + pid
                            if (plotMode == PlotMode.AGGREGATE_SETS) plotMode = PlotMode.WOT_PULLS
                            zoomRange = null
                        },
                        onSelectBestPerLog = {
                            userEditedPullSelection = true
                            selectedPullIds = allPulls.groupBy { it.logId }.values.mapNotNull { grp ->
                                grp.sortedWith(
                                    compareByDescending<PlotterWotPull> { it.quality == PullQuality.GOOD }
                                        .thenByDescending { it.rpmEnd - it.rpmStart }
                                ).firstOrNull()?.pullId
                            }.toSet()
                            zoomRange = null
                        },
                        onSelectAllGood = {
                            userEditedPullSelection = true
                            selectedPullIds = allPulls.filter { it.quality == PullQuality.GOOD }.map { it.pullId }.toSet()
                            zoomRange = null
                        },
                        onClearPulls = {
                            userEditedPullSelection = true
                            selectedPullIds = emptySet()
                        },
                    )

                    SidebarTab.SETS -> AggregateSetsSidebar(
                        cohorts = cohorts,
                        cohortResults = cohortResults,
                        availableRevisions = availableRevisions,
                        otherCars = otherCars,
                        pullFilter = pullFilter,
                        onPullFilterChange = { pullFilter = it; zoomRange = null },
                        showStdBands = showStdBands,
                        onShowStdBandsChange = { showStdBands = it },
                        showIndividualPulls = showIndividualPullsInSets,
                        onShowIndividualPullsChange = { showIndividualPullsInSets = it },
                        palette = tq.chart,
                        onAddCohort = {
                            val nextIdx = cohorts.size
                            val letter = ('A' + nextIdx).toString()
                            cohorts = cohorts + LogCohortDefinition(
                                id = "set-${System.nanoTime()}",
                                name = "Set $letter",
                                colorIndex = nextIdx,
                            )
                        },
                        onUpdateCohort = { updated ->
                            cohorts = cohorts.map { if (it.id == updated.id) updated else it }
                            zoomRange = null
                        },
                        onRemoveCohort = { id ->
                            cohorts = cohorts.filterNot { it.id == id }
                            zoomRange = null
                        },
                        onPickFolderForCohort = { cohortId ->
                            val picked = fileChooser.openDirectory("Select Log Folder")
                            if (picked != null && picked.isDirectory) {
                                cohorts = cohorts.map { c ->
                                    if (c.id == cohortId && c.folders.none { it.absolutePath == picked.absolutePath }) {
                                        c.copy(folders = c.folders + picked)
                                    } else c
                                }
                            }
                        },
                        onPickFilesForCohort = { cohortId ->
                            val picked = fileChooser.openMultiple("Select CSV Logs for Set") { name ->
                                name.endsWith(".csv", ignoreCase = true) || name.endsWith(".log", ignoreCase = true)
                            }
                            if (picked.isNotEmpty()) {
                                cohorts = cohorts.map { c ->
                                    if (c.id == cohortId) {
                                        val existing = c.files.map { it.absolutePath }.toSet()
                                        c.copy(files = c.files + picked.filter { it.absolutePath !in existing })
                                    } else c
                                }
                            }
                        },
                    )

                    SidebarTab.DYNO_SETUP -> DynoSetupSidebar(
                        profile = dynoProfile,
                        units = units,
                        onProfileChange = { dynoProfile = it },
                    )

                    SidebarTab.ETS_AND_CHANNELS -> EtsAndChannelsSidebar(
                        etRanges = etRanges,
                        onAddEtRange = { spec ->
                            if (etRanges.none { it.id == spec.id }) etRanges = etRanges + spec
                        },
                        onRemoveEtRange = { id ->
                            etRanges = etRanges.filterNot { it.id == id }
                        },
                        pullFilter = pullFilter,
                        onPullFilterChange = { pullFilter = it; zoomRange = null },
                        channels = availableChannels,
                        search = channelSearch,
                        onSearchChange = { channelSearch = it },
                        customSlots = customSlots,
                        onToggleSlot = { chId, paneIdx, rightAxis ->
                            val target = CustomChannelSlot(chId, paneIdx, rightAxis)
                            customSlots = if (target in customSlots) {
                                customSlots - target
                            } else {
                                customSlots.filterNot { it.channelId == chId && it.paneIndex == paneIdx } + target
                            }
                            preset = PlotterPreset.CUSTOM
                        },
                        onClearCustom = { customSlots = emptyList() },
                    )
                }
            }
        }

        // ── Main Plotter Workspace ───────────────────────────────────────
        Column(
            modifier = Modifier.weight(1f).fillMaxHeight(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // Top Toolbar: Mode, Presets, Wheel/Crank, SAE toggle, X-Axis, Units, Zoom, Exports
            FlowRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(tq.plate1)
                    .border(1.dp, tq.line, RoundedCornerShape(10.dp))
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                // Mode toggle (WOT Pulls / Aggregate Sets / Full Log)
                PlotMode.entries.forEach { m ->
                    CompactPill(
                        label = m.label,
                        selected = plotMode == m,
                        accent = tq.violet,
                        testTag = "plotter-mode-${m.name}",
                        onClick = {
                            plotMode = m
                            if (m == PlotMode.AGGREGATE_SETS) {
                                sidebarTab = SidebarTab.SETS
                                xAxis = PlotterXAxis.RPM
                                if (preset == PlotterPreset.CUSTOM) preset = PlotterPreset.DYNO
                            } else if (m == PlotMode.FULL_LOG && xAxis == PlotterXAxis.PULL_TIME) {
                                xAxis = PlotterXAxis.TIME
                            }
                            zoomRange = null
                        },
                    )
                }

                Spacer(Modifier.width(4.dp))

                // View presets
                PlotterPreset.entries.forEach { p ->
                    if (plotMode == PlotMode.AGGREGATE_SETS && p == PlotterPreset.CUSTOM) return@forEach
                    CompactPill(
                        label = p.label,
                        selected = preset == p,
                        accent = tq.amber,
                        testTag = "plotter-preset-${p.name}",
                        onClick = {
                            preset = p
                            if (p == PlotterPreset.DYNO && plotMode == PlotMode.FULL_LOG) {
                                plotMode = PlotMode.WOT_PULLS
                                xAxis = PlotterXAxis.RPM
                            }
                            zoomRange = null
                        },
                    )
                }

                Spacer(Modifier.width(4.dp))

                // 1-Click Wheel vs Crank HP toggle right on the toolbar
                CompactPill(
                    label = if (dynoProfile.showCrankEstimate) "Crank (${fmt0(dynoProfile.drivetrainLossPct)}% loss)" else "Wheel (${units.wheelPowerLabel})",
                    selected = dynoProfile.showCrankEstimate,
                    accent = tq.lime,
                    testTag = "plotter-toolbar-crank-toggle",
                    onClick = { dynoProfile = dynoProfile.copy(showCrankEstimate = !dynoProfile.showCrankEstimate) },
                )

                // 1-Click SAE Correction cycle right on the toolbar (Uncorrected -> SAE J1349 -> STD J607)
                CompactPill(
                    label = "Corr: ${dynoProfile.correctionStandard.label}",
                    selected = dynoProfile.correctionStandard != DynoCorrectionStandard.UNCORRECTED,
                    accent = tq.amber,
                    testTag = "plotter-toolbar-sae-toggle",
                    onClick = {
                        val next = when (dynoProfile.correctionStandard) {
                            DynoCorrectionStandard.UNCORRECTED -> DynoCorrectionStandard.SAE_J1349
                            DynoCorrectionStandard.SAE_J1349 -> DynoCorrectionStandard.STD_J607
                            DynoCorrectionStandard.STD_J607 -> DynoCorrectionStandard.UNCORRECTED
                        }
                        dynoProfile = dynoProfile.copy(correctionStandard = next)
                    },
                )

                // X-Axis selector (hidden in Aggregate Sets since sets always align on RPM)
                if (plotMode != PlotMode.AGGREGATE_SETS) {
                    PlotterXAxis.entries.forEach { axis ->
                        val enabled = !(plotMode == PlotMode.FULL_LOG && axis == PlotterXAxis.PULL_TIME)
                        if (enabled) {
                            CompactPill(
                                label = "X: ${axis.label}",
                                selected = xAxis == axis,
                                accent = tq.lime,
                                testTag = "plotter-xaxis-${axis.name}",
                                onClick = { xAxis = axis; zoomRange = null },
                            )
                        }
                    }
                }

                // Unit system toggle
                CompactPill(
                    label = if (units == PlotterUnits.IMPERIAL) "Imperial" else "Metric",
                    selected = true,
                    accent = tq.text2,
                    testTag = "plotter-units-toggle",
                    onClick = {
                        units = if (units == PlotterUnits.IMPERIAL) PlotterUnits.METRIC else PlotterUnits.IMPERIAL
                    },
                )

                if (zoomRange != null) {
                    CompactPill("Reset Zoom", true, tq.coral, "plotter-reset-zoom") { zoomRange = null }
                }

                // Export CSV
                val canExportCsv = if (plotMode == PlotMode.AGGREGATE_SETS) nonEmptyCohortResults.isNotEmpty() else activePulls.isNotEmpty()
                SmallActionChip(
                    icon = Icons.Default.Download,
                    label = "CSV",
                    enabled = canExportCsv,
                    testTag = "plotter-export-csv",
                    onClick = {
                        val defaultName = if (plotMode == PlotMode.AGGREGATE_SETS) {
                            "${car.name.replace(Regex("[^A-Za-z0-9_-]"), "_")}_cohort_comparison.csv"
                        } else {
                            "${car.name.replace(Regex("[^A-Za-z0-9_-]"), "_")}_dyno_pulls.csv"
                        }
                        val dest = fileChooser.save("Export Summary CSV", defaultName)
                        if (dest != null) {
                            scope.launch {
                                val err = withContext(Dispatchers.IO) {
                                    runCatching {
                                        val csvText = if (plotMode == PlotMode.AGGREGATE_SETS) {
                                            AggregateSetAnalyzer.formatAggregateCsv(nonEmptyCohortResults, etRanges, units)
                                        } else {
                                            VirtualDynoCalculator.formatPullsSummaryCsv(activePulls, units, etRanges)
                                        }
                                        dest.writeText(csvText, Charsets.UTF_8)
                                    }.exceptionOrNull()?.message
                                }
                                statusNotice = err?.let { "Export failed: $it" } ?: "Saved summary CSV to ${dest.name}"
                            }
                        }
                    },
                )

                // Export PNG
                SmallActionChip(
                    icon = Icons.Default.Image,
                    label = "PNG",
                    enabled = panes.any { pane -> pane.traces.any { it.points.isNotEmpty() } },
                    testTag = "plotter-export-png",
                    onClick = {
                        val dest = fileChooser.save("Export Plot PNG", "${car.name.replace(Regex("[^A-Za-z0-9_-]"), "_")}_${preset.name.lowercase(Locale.ROOT)}.png")
                        if (dest != null) {
                            scope.launch {
                                val title = "${car.name} — ${if (plotMode == PlotMode.AGGREGATE_SETS) "Aggregate Comparison" else preset.label}"
                                val subtitle = if (plotMode == PlotMode.AGGREGATE_SETS) {
                                    nonEmptyCohortResults.joinToString("  |  ") { c ->
                                        val p = if (units == PlotterUnits.IMPERIAL) "${fmt1(c.peakWhp?.mean ?: 0.0)} WHP" else "${fmt1((c.peakWhp?.mean ?: 0.0) * VehicleDynoProfile.HP_TO_KW)} WkW"
                                        "${c.name} (n=${c.pullCount}): $p (${dynoProfile.correctionStandard.label})"
                                    }
                                } else {
                                    activePulls.joinToString("  |  ") { p ->
                                        val pwr = if (units == PlotterUnits.IMPERIAL) "${fmt1(p.dyno.peakWhp)} WHP" else "${fmt1(p.dyno.peakWhp * VehicleDynoProfile.HP_TO_KW)} WkW"
                                        "${p.shortLabel}: $pwr"
                                    }
                                }
                                val err = withContext(Dispatchers.IO) {
                                    runCatching {
                                        exportPlotterPng(dest, title, subtitle, panes, effectiveXAxis.label, xUnit, zoomRange)
                                    }.exceptionOrNull()?.message
                                }
                                statusNotice = err?.let { "PNG export failed: $it" } ?: "Saved chart image to ${dest.name}"
                            }
                        }
                    },
                )
            }

            statusNotice?.let { msg ->
                Row(
                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(6.dp)).background(tq.plate2).padding(horizontal = 10.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(msg, fontSize = 11.sp, color = tq.text2, modifier = Modifier.weight(1f))
                    IconButton(onClick = { statusNotice = null }, modifier = Modifier.size(18.dp)) {
                        Icon(Icons.Default.Close, contentDescription = "Dismiss", tint = tq.text3, modifier = Modifier.size(14.dp))
                    }
                }
            }

            // Summary strip depending on active mode
            if (isLoadingLogs || isLoadingCohorts) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp, color = tq.amber)
                    Text(cohortLoadProgress ?: "Parsing log channels and computing dyno curves…", fontSize = 11.sp, color = tq.text2)
                }
            } else if (plotMode == PlotMode.AGGREGATE_SETS) {
                if (nonEmptyCohortResults.isNotEmpty()) {
                    AggregateComparisonStrip(
                        cohorts = nonEmptyCohortResults,
                        deltas = cohortDeltas,
                        etRanges = etRanges,
                        profile = dynoProfile,
                        units = units,
                        palette = tq.chart,
                        tq = tq,
                    )
                } else {
                    Row(
                        modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).background(tq.plate2).border(1.dp, tq.line, RoundedCornerShape(8.dp)).padding(10.dp),
                    ) {
                        Text(
                            "Assign revisions, folders of CSV logs, or cars to Set A and Set B in the Sets tab on the left to compare average HP, torque, and custom ETs.",
                            fontSize = 11.sp,
                            color = tq.text2,
                        )
                    }
                }
            } else if (activePulls.size == 1) {
                SinglePullKpiStrip(
                    pull = activePulls.first(),
                    profile = dynoProfile,
                    etRanges = etRanges,
                    units = units,
                    tq = tq,
                )
            } else if (activePulls.size >= 2) {
                MultiPullComparisonStrip(
                    pulls = activePulls,
                    etRanges = etRanges,
                    showCrank = dynoProfile.showCrankEstimate,
                    units = units,
                    palette = tq.chart,
                    tq = tq,
                )
            }

            // Synchronized Multi-Pane Chart (with shaded ±1σ bands in Aggregate Sets mode)
            InteractiveMultiPaneChart(
                panes = panes,
                xAxisLabel = effectiveXAxis.label,
                xUnit = xUnit,
                zoomRange = zoomRange,
                onZoomChange = { zoomRange = it },
                modifier = Modifier.weight(1f).fillMaxWidth(),
            )
        }
    }
}

// ─────────────────────────────────────────────────────────────────────────────
// Logs & Pulls Sidebar
// ─────────────────────────────────────────────────────────────────────────────

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LogsAndPullsSidebar(
    logsByRevision: List<Pair<Int, List<StoredLog>>>,
    externalLogs: List<ExternalLogSource>,
    selectedLogIds: Set<String>,
    onToggleLog: (String) -> Unit,
    onAddExternalCsv: () -> Unit,
    onRemoveExternal: (String) -> Unit,
    pulls: List<PlotterWotPull>,
    selectedPullIds: Set<String>,
    pullFilter: PullFilterConfig,
    onPullFilterChange: (PullFilterConfig) -> Unit,
    etRanges: List<EtRangeSpec>,
    units: PlotterUnits,
    showCrank: Boolean,
    palette: List<Color>,
    onTogglePull: (String) -> Unit,
    onSelectBestPerLog: () -> Unit,
    onSelectAllGood: () -> Unit,
    onClearPulls: () -> Unit,
) {
    val tq = TqTheme.colors

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Kicker("Car Logs")
        SmallActionChip(Icons.Default.Add, "Add CSV…", true, "plotter-add-csv", onAddExternalCsv)
    }

    if (logsByRevision.isEmpty() && externalLogs.isEmpty()) {
        Text(
            "No logs stored on this car yet. Import logs into a revision or click Add CSV… above.",
            fontSize = 11.sp,
            color = tq.text3,
            modifier = Modifier.padding(vertical = 4.dp),
        )
    } else {
        logsByRevision.forEach { (rev, revLogs) ->
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("R$rev (${revLogs.size})", fontSize = 10.sp, fontWeight = FontWeight.SemiBold, color = tq.text3)
                revLogs.forEach { log ->
                    val checked = log.id in selectedLogIds
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(6.dp))
                            .background(if (checked) tq.plate2 else Color.Transparent)
                            .clickable { onToggleLog(log.id) }
                            .padding(horizontal = 6.dp, vertical = 4.dp)
                            .testTag("plotter-log-row-${log.id}"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Checkbox(checked = checked, onCheckedChange = { onToggleLog(log.id) }, modifier = Modifier.size(18.dp))
                        Text(
                            text = log.name,
                            fontSize = 11.sp,
                            fontFamily = TqFonts.Mono,
                            color = if (checked) tq.text else tq.text2,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
        if (externalLogs.isNotEmpty()) {
            Text("External CSVs", fontSize = 10.sp, fontWeight = FontWeight.SemiBold, color = tq.text3)
            externalLogs.forEach { ext ->
                val checked = ext.id in selectedLogIds
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(6.dp))
                        .background(if (checked) tq.plate2 else Color.Transparent)
                        .clickable { onToggleLog(ext.id) }
                        .padding(horizontal = 6.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Checkbox(checked = checked, onCheckedChange = { onToggleLog(ext.id) }, modifier = Modifier.size(18.dp))
                    Text(ext.file.name, fontSize = 11.sp, fontFamily = TqFonts.Mono, color = if (checked) tq.text else tq.text2, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    IconButton(onClick = { onRemoveExternal(ext.id) }, modifier = Modifier.size(18.dp)) {
                        Icon(Icons.Default.Close, contentDescription = "Remove", tint = tq.text3, modifier = Modifier.size(12.dp))
                    }
                }
            }
        }
    }

    HorizontalDivider(color = tq.line)

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Kicker("WOT Pulls (${pulls.size})")
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            MiniTextAction("Best", onSelectBestPerLog, "plotter-pulls-best")
            MiniTextAction("Good", onSelectAllGood, "plotter-pulls-good")
            MiniTextAction("Clear", onClearPulls, "plotter-pulls-clear")
        }
    }

    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        CompactPill("All G", pullFilter.gearFilter == null, tq.violet, "plotter-gear-filter-all") {
            onPullFilterChange(pullFilter.copy(gearFilter = null))
        }
        listOf(2, 3, 4, 5).forEach { g ->
            CompactPill("G$g", pullFilter.gearFilter == g, tq.violet, "plotter-gear-filter-$g") {
                onPullFilterChange(pullFilter.copy(gearFilter = if (pullFilter.gearFilter == g) null else g))
            }
        }
        CompactPill("Good only", pullFilter.goodPullsOnly, tq.lime, "plotter-good-only") {
            onPullFilterChange(pullFilter.copy(goodPullsOnly = !pullFilter.goodPullsOnly))
        }
    }

    if (pulls.isEmpty()) {
        Text("No WOT pulls found in selected logs.", fontSize = 11.sp, color = tq.text3, modifier = Modifier.padding(vertical = 4.dp))
    } else {
        val activeOrdered = pulls.filter { it.pullId in selectedPullIds }
        val isImp = units == PlotterUnits.IMPERIAL
        pulls.forEach { pull ->
            val checked = pull.pullId in selectedPullIds
            val activeIdx = activeOrdered.indexOfFirst { it.pullId == pull.pullId }
            val swatchColor = if (activeIdx >= 0) palette[activeIdx % palette.size] else tq.text3
            val rawPwr = if (showCrank) pull.dyno.peakCrankHp else pull.dyno.peakWhp
            val pwrVal = if (isImp) rawPwr else rawPwr * VehicleDynoProfile.HP_TO_KW
            val pwrUnit = if (showCrank) units.crankPowerLabel else units.wheelPowerLabel
            val tqVal = if (isImp) {
                if (showCrank) pull.dyno.peakCrankTqLbFt else pull.dyno.peakWtqLbFt
            } else {
                if (showCrank) pull.dyno.peakCrankTqNm else pull.dyno.peakWtqNm
            }
            val firstEt = etRanges.firstNotNullOfOrNull { spec ->
                pull.metrics.customEtsSec[spec.id]?.let { spec.label to it }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(if (checked) tq.plate2 else Color.Transparent)
                    .border(1.dp, if (checked) swatchColor.copy(alpha = 0.65f) else tq.line.copy(alpha = 0.5f), RoundedCornerShape(8.dp))
                    .clickable { onTogglePull(pull.pullId) }
                    .padding(8.dp)
                    .testTag("plotter-pull-card-${pull.pullNumber}"),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Checkbox(checked = checked, onCheckedChange = { onTogglePull(pull.pullId) }, modifier = Modifier.size(16.dp))
                    Box(Modifier.size(8.dp).clip(CircleShape).background(swatchColor))
                    Text(pull.shortLabel, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = tq.text, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    QualityBadge(pull.quality, tq)
                }
                Text(
                    text = "${fmt0(pull.rpmStart)}–${fmt0(pull.rpmEnd)} RPM · ${fmt1(pull.durationSec)}s · ${pull.logLabel}",
                    fontSize = 10.sp,
                    color = tq.text3,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("${fmt0(pwrVal)} $pwrUnit", fontSize = 11.sp, fontFamily = TqFonts.Mono, fontWeight = FontWeight.SemiBold, color = tq.amber)
                    Text("${fmt0(tqVal)} ${units.torqueLabel}", fontSize = 11.sp, fontFamily = TqFonts.Mono, color = tq.text2)
                    firstEt?.let { (lbl, sec) ->
                        val short = lbl.substringBefore(" (")
                        Text("$short ${fmt2(sec)}s", fontSize = 10.sp, fontFamily = TqFonts.Mono, color = tq.lime, maxLines = 1)
                    }
                }
            }
        }
    }
}

// ─────────────────────────────────────────────────────────────────────────────
// KPI, Multi-Pull Comparison, and Aggregate Cohort Comparison Strips
// ─────────────────────────────────────────────────────────────────────────────

@Composable
private fun SinglePullKpiStrip(
    pull: PlotterWotPull,
    profile: VehicleDynoProfile,
    etRanges: List<EtRangeSpec>,
    units: PlotterUnits,
    tq: TqColors,
) {
    val isImp = units == PlotterUnits.IMPERIAL
    val showCrank = profile.showCrankEstimate
    val primaryPwrRaw = if (showCrank) pull.dyno.peakCrankHp else pull.dyno.peakWhp
    val primaryPwr = if (isImp) primaryPwrRaw else primaryPwrRaw * VehicleDynoProfile.HP_TO_KW
    val primaryPwrUnit = if (showCrank) units.crankPowerLabel else units.wheelPowerLabel

    val primaryTq = if (isImp) {
        if (showCrank) pull.dyno.peakCrankTqLbFt else pull.dyno.peakWtqLbFt
    } else {
        if (showCrank) pull.dyno.peakCrankTqNm else pull.dyno.peakWtqNm
    }

    val otherPwrRaw = if (showCrank) pull.dyno.peakWhp else pull.dyno.peakCrankHp
    val otherPwr = if (isImp) otherPwrRaw else otherPwrRaw * VehicleDynoProfile.HP_TO_KW
    val otherLabel = if (showCrank) "Wheel (${units.wheelPowerLabel})" else "Crank Est."
    val otherUnit = if (showCrank) units.wheelPowerLabel else units.crankPowerLabel

    val saeNote = when {
        profile.correctionStandard == DynoCorrectionStandard.UNCORRECTED -> "Uncorrected"
        pull.dyno.correctionApplied -> "${profile.correctionStandard.label} ${fmt2(pull.dyno.correctionFactor)}× (${fmt0(pull.dyno.baroUsedMbar)} mbar)"
        else -> "${profile.correctionStandard.label} skipped (${pull.dyno.saeAvailability.label})"
    }

    val boostStr = when {
        isImp && pull.metrics.peakBoostPsi != null -> "${fmt1(pull.metrics.peakBoostPsi)} psi"
        !isImp && pull.metrics.peakBoostMbar != null -> "${fmt0(pull.metrics.peakBoostMbar)} mbar"
        else -> "—"
    }

    val measuredEts = etRanges.mapNotNull { spec ->
        pull.metrics.customEtsSec[spec.id]?.let { spec to it }
    }
    val knockVal = pull.metrics.maxKnockRetardDeg
    val knockStr = when {
        knockVal == null -> "—"
        knockVal < 0.05 -> "0.0°"
        else -> "-${fmt1(knockVal)}°"
    }

    Column(verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth().testTag("plotter-kpi-strip")) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            KpiCard(
                label = if (showCrank) "Peak Crank Power" else "Peak Wheel Power",
                value = "${fmt1(primaryPwr)} $primaryPwrUnit",
                sub = "@ ${fmt0(pull.dyno.peakWhpRpm)} RPM · $saeNote",
                accent = tq.amber,
                modifier = Modifier.weight(1.1f).testTag("plotter-kpi-power"),
            )
            KpiCard(
                label = if (showCrank) "Peak Crank TQ" else "Peak Wheel TQ",
                value = "${fmt1(primaryTq)} ${units.torqueLabel}",
                sub = "@ ${fmt0(pull.dyno.peakWtqRpm)} RPM · ${pull.dyno.speedSourceUsed}",
                accent = tq.violet,
                modifier = Modifier.weight(1f),
            )
            KpiCard(
                label = otherLabel,
                value = "${fmt0(otherPwr)} $otherUnit",
                sub = buildString {
                    append("${fmt0(profile.drivetrainLossPct)}% loss")
                    pull.dyno.peakAirflowHp?.let { af ->
                        val afDisp = if (isImp) af else af * VehicleDynoProfile.HP_TO_KW
                        append(" · MAF ~${fmt0(afDisp)} ${units.powerLabel}")
                    }
                },
                accent = tq.lime,
                modifier = Modifier.weight(1f),
            )
            KpiCard(
                label = "Peak Boost",
                value = boostStr,
                sub = "Gear ${pull.gear} · Max Knock $knockStr",
                accent = if (knockVal != null && knockVal > 3.0) tq.coral else tq.text,
                modifier = Modifier.weight(0.9f),
            )
        }

        // Custom ET strip (shows all computed ETs like 60–90 mph, FATS, 60–130 mph, 100–200 km/h)
        if (measuredEts.isNotEmpty()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(6.dp))
                    .background(tq.plate1)
                    .border(1.dp, tq.line, RoundedCornerShape(6.dp))
                    .padding(horizontal = 10.dp, vertical = 5.dp)
                    .testTag("plotter-et-results-bar"),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("ETs:", fontSize = 10.sp, fontWeight = FontWeight.SemiBold, color = tq.text3)
                measuredEts.forEach { (spec, sec) ->
                    Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(spec.label, fontSize = 10.5.sp, color = tq.text2)
                        Text("${fmt2(sec)} s", fontSize = 11.5.sp, fontFamily = TqFonts.Mono, fontWeight = FontWeight.Bold, color = tq.lime)
                    }
                }
            }
        }
    }
}

@Composable
private fun MultiPullComparisonStrip(
    pulls: List<PlotterWotPull>,
    etRanges: List<EtRangeSpec>,
    showCrank: Boolean,
    units: PlotterUnits,
    palette: List<Color>,
    tq: TqColors,
) {
    val isImp = units == PlotterUnits.IMPERIAL
    val base = pulls.first()
    val pwrUnit = if (showCrank) units.crankPowerLabel else units.wheelPowerLabel
    val visibleEts = etRanges.filter { spec -> pulls.any { it.metrics.customEtsSec[spec.id] != null } }.take(3)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(tq.plate1)
            .border(1.dp, tq.line, RoundedCornerShape(8.dp))
            .padding(horizontal = 10.dp, vertical = 6.dp)
            .testTag("plotter-comparison-table"),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Pull Overlay (${pulls.size})", fontSize = 10.sp, fontWeight = FontWeight.SemiBold, color = tq.text3, modifier = Modifier.weight(1.4f))
            Text("Peak $pwrUnit", fontSize = 10.sp, color = tq.text3, modifier = Modifier.weight(0.95f))
            Text("Peak TQ", fontSize = 10.sp, color = tq.text3, modifier = Modifier.weight(0.9f))
            Text("Δ vs Base", fontSize = 10.sp, color = tq.text3, modifier = Modifier.weight(0.95f))
            Text("Boost", fontSize = 10.sp, color = tq.text3, modifier = Modifier.weight(0.65f))
            visibleEts.forEach { spec ->
                Text(spec.label.substringBefore(" ("), fontSize = 10.sp, color = tq.text3, maxLines = 1, modifier = Modifier.weight(0.75f))
            }
            Text("Knock", fontSize = 10.sp, color = tq.text3, modifier = Modifier.weight(0.55f))
        }
        HorizontalDivider(color = tq.line)
        pulls.forEachIndexed { idx, p ->
            val col = palette[idx % palette.size]
            val pwrRaw = if (showCrank) p.dyno.peakCrankHp else p.dyno.peakWhp
            val baseRaw = if (showCrank) base.dyno.peakCrankHp else base.dyno.peakWhp
            val pwr = if (isImp) pwrRaw else pwrRaw * VehicleDynoProfile.HP_TO_KW
            val deltaPwr = if (idx == 0) null else (if (isImp) (pwrRaw - baseRaw) else (pwrRaw - baseRaw) * VehicleDynoProfile.HP_TO_KW)
            val tqVal = if (isImp) {
                if (showCrank) p.dyno.peakCrankTqLbFt else p.dyno.peakWtqLbFt
            } else {
                if (showCrank) p.dyno.peakCrankTqNm else p.dyno.peakWtqNm
            }
            val boostStr = when {
                isImp && p.metrics.peakBoostPsi != null -> "${fmt1(p.metrics.peakBoostPsi)} psi"
                !isImp && p.metrics.peakBoostMbar != null -> "${fmt0(p.metrics.peakBoostMbar)}"
                else -> "—"
            }
            val knockStr = p.metrics.maxKnockRetardDeg?.let { if (it < 0.05) "0.0°" else "-${fmt1(it)}°" } ?: "—"

            Row(modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                Row(modifier = Modifier.weight(1.4f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Box(Modifier.size(8.dp).clip(CircleShape).background(col))
                    Text("${p.shortLabel} (${fmt0(p.rpmStart)}–${fmt0(p.rpmEnd)})", fontSize = 11.sp, color = tq.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                Text("${fmt1(pwr)} @ ${fmt0(p.dyno.peakWhpRpm)}", fontSize = 11.sp, fontFamily = TqFonts.Mono, color = tq.text, modifier = Modifier.weight(0.95f))
                Text(fmt1(tqVal), fontSize = 11.sp, fontFamily = TqFonts.Mono, color = tq.text2, modifier = Modifier.weight(0.9f))
                Text(
                    text = if (deltaPwr == null) "Baseline" else "${if (deltaPwr >= 0) "+" else ""}${fmt1(deltaPwr)} $pwrUnit",
                    fontSize = 11.sp,
                    fontFamily = TqFonts.Mono,
                    fontWeight = FontWeight.SemiBold,
                    color = when {
                        deltaPwr == null -> tq.text3
                        deltaPwr >= 0.0 -> tq.lime
                        else -> tq.coral
                    },
                    modifier = Modifier.weight(0.95f),
                )
                Text(boostStr, fontSize = 11.sp, fontFamily = TqFonts.Mono, color = tq.text2, modifier = Modifier.weight(0.65f))
                visibleEts.forEach { spec ->
                    val v = p.metrics.customEtsSec[spec.id]
                    Text(v?.let { "${fmt2(it)}s" } ?: "—", fontSize = 11.sp, fontFamily = TqFonts.Mono, color = tq.text2, modifier = Modifier.weight(0.75f))
                }
                Text(knockStr, fontSize = 11.sp, fontFamily = TqFonts.Mono, color = if ((p.metrics.maxKnockRetardDeg ?: 0.0) > 3.0) tq.coral else tq.text2, modifier = Modifier.weight(0.55f))
            }
        }
    }
}

@Composable
private fun AggregateComparisonStrip(
    cohorts: List<AggregatedCohortResult>,
    deltas: List<CohortDeltaSummary>,
    etRanges: List<EtRangeSpec>,
    profile: VehicleDynoProfile,
    units: PlotterUnits,
    palette: List<Color>,
    tq: TqColors,
) {
    val isImp = units == PlotterUnits.IMPERIAL
    val showCrank = profile.showCrankEstimate
    val pScale = if (isImp) 1.0 else VehicleDynoProfile.HP_TO_KW
    val pwrUnit = if (showCrank) units.crankPowerLabel else units.wheelPowerLabel
    val deltasById = remember(deltas) { deltas.associateBy { it.compareCohortId } }
    val visibleEts = etRanges.filter { spec -> cohorts.any { it.etStats[spec.id] != null } }.take(3)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(8.dp))
            .background(tq.plate1)
            .border(1.dp, tq.line, RoundedCornerShape(8.dp))
            .padding(horizontal = 10.dp, vertical = 7.dp)
            .testTag("plotter-aggregate-table"),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        // Header row
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                "Sets (${profile.correctionStandard.label})",
                fontSize = 10.sp,
                fontWeight = FontWeight.SemiBold,
                color = tq.text3,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1.45f),
            )
            Text("Mean ± σ $pwrUnit", fontSize = 10.sp, color = tq.text3, modifier = Modifier.weight(1.05f))
            Text("Mean TQ (${units.torqueLabel})", fontSize = 10.sp, color = tq.text3, modifier = Modifier.weight(0.95f))
            Text("Δ vs ${cohorts.first().name}", fontSize = 10.sp, color = tq.text3, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1.25f))
            visibleEts.forEach { spec ->
                Text(spec.label.substringBefore(" ("), fontSize = 10.sp, color = tq.text3, maxLines = 1, modifier = Modifier.weight(1.0f))
            }
            Text("SAE Data", fontSize = 10.sp, color = tq.text3, modifier = Modifier.weight(0.7f))
        }
        HorizontalDivider(color = tq.line)

        cohorts.forEachIndexed { idx, cohort ->
            val color = palette[cohort.colorIndex % palette.size]
            val pwrStats = if (showCrank) cohort.peakCrankHp else cohort.peakWhp
            val tqStats = if (isImp) {
                if (showCrank) cohort.peakCrankTqLbFt else cohort.peakWtqLbFt
            } else {
                if (showCrank) cohort.peakCrankTqNm else cohort.peakWtqNm
            }
            val delta = deltasById[cohort.cohortId]
            val pwrDelta = delta?.let { d ->
                val raw = if (showCrank) d.peakCrankHpMeanDelta else d.peakWhpMeanDelta
                raw?.times(pScale)
            }
            val saeStatus = when {
                profile.correctionStandard == DynoCorrectionStandard.UNCORRECTED -> "Off"
                cohort.saeSkippedMissingDataCount == 0 -> "${cohort.saeAppliedCount}/${cohort.pullCount} (${fmt2(cohort.correctionFactor?.mean ?: 1.0)}×)"
                else -> "${cohort.saeAppliedCount}/${cohort.pullCount} (!)"
            }

            Row(modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                Row(modifier = Modifier.weight(1.45f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Box(Modifier.size(9.dp).clip(CircleShape).background(color))
                    Column {
                        Text(cohort.name, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, color = tq.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text("${cohort.logCount} logs · ${cohort.pullCount} pulls", fontSize = 9.5.sp, color = tq.text3)
                    }
                }
                Text(
                    text = pwrStats?.let { "${fmt1(it.mean * pScale)} ± ${fmt1(it.stdDev * pScale)}" } ?: "—",
                    fontSize = 11.sp,
                    fontFamily = TqFonts.Mono,
                    color = tq.text,
                    modifier = Modifier.weight(1.05f),
                )
                Text(
                    text = tqStats?.let { "${fmt1(it.mean)} ± ${fmt1(it.stdDev)}" } ?: "—",
                    fontSize = 11.sp,
                    fontFamily = TqFonts.Mono,
                    color = tq.text2,
                    modifier = Modifier.weight(0.95f),
                )
                Column(modifier = Modifier.weight(1.25f)) {
                    if (idx == 0) {
                        Text("Baseline", fontSize = 11.sp, color = tq.text3)
                    } else if (pwrDelta != null) {
                        val sign = if (pwrDelta >= 0) "+" else ""
                        val pct = delta?.peakWhpPctDelta?.let { " (${if (it >= 0) "+" else ""}${fmt1(it)}%)" } ?: ""
                        Text(
                            text = "$sign${fmt1(pwrDelta)} $pwrUnit$pct",
                            fontSize = 11.sp,
                            fontFamily = TqFonts.Mono,
                            fontWeight = FontWeight.SemiBold,
                            color = if (pwrDelta >= 0.0) tq.lime else tq.coral,
                        )
                        val pStr = delta?.whpWelchPValue?.let { p ->
                            if (p < 0.001) "p < 0.001 (sig.)"
                            else if (p < 0.05) "p = ${fmt3(p)} (sig.)"
                            else "p = ${fmt2(p)} (noise)"
                        }
                        if (pStr != null) Text(pStr, fontSize = 9.5.sp, color = tq.text3)
                    } else {
                        Text("—", fontSize = 11.sp, color = tq.text3)
                    }
                }
                visibleEts.forEach { spec ->
                    val st = cohort.etStats[spec.id]
                    val etD = delta?.etDeltas?.get(spec.id)
                    Column(modifier = Modifier.weight(1.0f)) {
                        Text(
                            text = st?.let { "${fmt2(it.mean)} ± ${fmt2(it.stdDev)}s" } ?: "—",
                            fontSize = 10.5.sp,
                            fontFamily = TqFonts.Mono,
                            color = tq.text,
                        )
                        if (etD != null) {
                            val faster = etD.deltaSec < 0.0
                            Text(
                                text = "${if (etD.deltaSec >= 0) "+" else ""}${fmt2(etD.deltaSec)}s (${if (faster) "faster" else "slower"})",
                                fontSize = 9.5.sp,
                                fontFamily = TqFonts.Mono,
                                color = if (faster) tq.lime else tq.coral,
                            )
                        }
                    }
                }
                Text(
                    text = saeStatus,
                    fontSize = 10.sp,
                    fontFamily = TqFonts.Mono,
                    color = if (cohort.saeSkippedMissingDataCount > 0) tq.amber else tq.text2,
                    modifier = Modifier.weight(0.7f),
                )
            }
        }
    }
}

// ─────────────────────────────────────────────────────────────────────────────
// Plot Pane Builders (Aggregate Cohorts & Individual Pulls / Full Log)
// ─────────────────────────────────────────────────────────────────────────────

private fun buildAggregatePlotPanes(
    preset: PlotterPreset,
    units: PlotterUnits,
    showCrank: Boolean,
    cohorts: List<AggregatedCohortResult>,
    showStdBands: Boolean,
    showIndividualPulls: Boolean,
    palette: List<Color>,
): List<PlotPaneSpec> {
    if (cohorts.isEmpty()) return emptyList()
    val isImp = units == PlotterUnits.IMPERIAL
    val pScale = if (isImp) 1.0 else VehicleDynoProfile.HP_TO_KW
    val pwrUnit = if (showCrank) units.crankPowerLabel else units.wheelPowerLabel

    return when (preset) {
        PlotterPreset.DYNO, PlotterPreset.CUSTOM -> {
            val dynoTraces = mutableListOf<PlotTrace>()
            val dynoBands = mutableListOf<PlotBand>()
            val auxTraces = mutableListOf<PlotTrace>()
            val auxBands = mutableListOf<PlotBand>()

            cohorts.forEach { cohort ->
                val color = palette[cohort.colorIndex % palette.size]
                val bins = cohort.rpmBins
                if (bins.size < 2) return@forEach

                // Optional faint individual pulls behind cohort mean
                if (showIndividualPulls) {
                    cohort.pulls.take(25).forEachIndexed { pIdx, pull ->
                        val src = if (showCrank) pull.dyno.crankHp else pull.dyno.whp
                        val pts = pull.dyno.rpm.indices.map { i -> pull.dyno.rpm[i] to (src[i] * pScale) }
                        dynoTraces += PlotTrace(
                            id = "${cohort.cohortId}-raw-$pIdx",
                            label = "",
                            color = color.copy(alpha = 0.18f),
                            points = pts.sortedBy { it.first },
                            strokeWidth = 1.0f,
                        )
                    }
                }

                val pwrMeanPts = bins.map { b -> b.rpm to ((if (showCrank) b.crankHpMean else b.whpMean) * pScale) }
                val tqMeanPts = bins.map { b ->
                    val v = if (isImp) {
                        if (showCrank) b.crankTqLbFtMean else b.wtqLbFtMean
                    } else {
                        if (showCrank) b.crankTqNmMean else b.wtqNmMean
                    }
                    b.rpm to v
                }

                if (showStdBands && cohort.pullCount >= 2) {
                    val pwrLo = bins.map { b ->
                        val m = (if (showCrank) b.crankHpMean else b.whpMean) * pScale
                        val s = (if (showCrank) b.crankHpStd else b.whpStd) * pScale
                        b.rpm to (m - s).coerceAtLeast(0.0)
                    }
                    val pwrHi = bins.map { b ->
                        val m = (if (showCrank) b.crankHpMean else b.whpMean) * pScale
                        val s = (if (showCrank) b.crankHpStd else b.whpStd) * pScale
                        b.rpm to (m + s)
                    }
                    dynoBands += PlotBand("${cohort.cohortId}-pwr-band", color, pwrLo, pwrHi, useRightAxis = false)
                }

                dynoTraces += PlotTrace(
                    id = "${cohort.cohortId}-pwr-mean",
                    label = "${cohort.name} $pwrUnit (n=${cohort.pullCount})",
                    unit = pwrUnit,
                    color = color,
                    points = pwrMeanPts,
                    strokeWidth = 2.8f,
                    useRightAxis = false,
                )
                dynoTraces += PlotTrace(
                    id = "${cohort.cohortId}-tq-mean",
                    label = "${cohort.name} TQ",
                    unit = units.torqueLabel,
                    color = color.copy(alpha = 0.78f),
                    points = tqMeanPts,
                    dashed = true,
                    strokeWidth = 2.0f,
                    useRightAxis = !isImp,
                )

                val boostPts = bins.mapNotNull { b ->
                    val v = if (isImp) b.boostPsiMean else b.boostMbarMean
                    if (v != null) b.rpm to v else null
                }
                if (boostPts.size >= 2) {
                    if (showStdBands && cohort.pullCount >= 2) {
                        val bLo = bins.mapNotNull { b ->
                            val m = if (isImp) b.boostPsiMean else b.boostMbarMean
                            val s = if (isImp) b.boostPsiStd else b.boostMbarStd
                            if (m != null && s != null) b.rpm to (m - s) else null
                        }
                        val bHi = bins.mapNotNull { b ->
                            val m = if (isImp) b.boostPsiMean else b.boostMbarMean
                            val s = if (isImp) b.boostPsiStd else b.boostMbarStd
                            if (m != null && s != null) b.rpm to (m + s) else null
                        }
                        if (bLo.size >= 2) auxBands += PlotBand("${cohort.cohortId}-boost-band", color, bLo, bHi, useRightAxis = false)
                    }
                    auxTraces += PlotTrace(
                        id = "${cohort.cohortId}-boost-mean",
                        label = "${cohort.name} Boost",
                        unit = units.boostLabel,
                        color = color,
                        points = boostPts,
                        strokeWidth = 2.4f,
                    )
                }
                val timPts = bins.mapNotNull { b -> b.timingDegMean?.let { b.rpm to it } }
                if (timPts.size >= 2) {
                    auxTraces += PlotTrace(
                        id = "${cohort.cohortId}-tim-mean",
                        label = "${cohort.name} Timing",
                        unit = "°",
                        color = color.copy(alpha = 0.72f),
                        points = timPts,
                        dashed = true,
                        strokeWidth = 1.8f,
                        useRightAxis = true,
                    )
                }
            }

            val refLines = if (isImp) listOf(5252.0 to "5252 RPM") else emptyList()
            val p1 = PlotPaneSpec(
                title = "Aggregate Virtual Dyno — Mean${if (showStdBands) " ± 1σ" else ""} ${if (showCrank) "Crank" else "Wheel"} Power & Torque",
                leftAxisLabel = if (isImp) "$pwrUnit / ${units.torqueLabel}" else pwrUnit,
                rightAxisLabel = if (!isImp) units.torqueLabel else "",
                traces = dynoTraces,
                bands = dynoBands,
                verticalReferenceX = refLines,
                forceLeftMinZero = true,
                forceRightMinZero = !isImp,
            )
            val p2 = PlotPaneSpec(
                title = "Aggregate Boost & Ignition Timing (Mean)",
                leftAxisLabel = units.boostLabel,
                rightAxisLabel = "°BTDC",
                traces = auxTraces,
                bands = auxBands,
            )
            listOfNotNull(p1, p2.takeIf { it.traces.isNotEmpty() })
        }

        PlotterPreset.BOOST_SPOOL -> {
            val traces = mutableListOf<PlotTrace>()
            val bands = mutableListOf<PlotBand>()
            cohorts.forEach { cohort ->
                val color = palette[cohort.colorIndex % palette.size]
                val pts = cohort.rpmBins.mapNotNull { b -> (if (isImp) b.boostPsiMean else b.boostMbarMean)?.let { b.rpm to it } }
                if (pts.size >= 2) {
                    traces += PlotTrace("${cohort.cohortId}-boost", "${cohort.name} Boost (n=${cohort.pullCount})", units.boostLabel, color, pts, strokeWidth = 2.6f)
                    if (showStdBands && cohort.pullCount >= 2) {
                        val lo = cohort.rpmBins.mapNotNull { b ->
                            val m = if (isImp) b.boostPsiMean else b.boostMbarMean
                            val s = if (isImp) b.boostPsiStd else b.boostMbarStd
                            if (m != null && s != null) b.rpm to (m - s) else null
                        }
                        val hi = cohort.rpmBins.mapNotNull { b ->
                            val m = if (isImp) b.boostPsiMean else b.boostMbarMean
                            val s = if (isImp) b.boostPsiStd else b.boostMbarStd
                            if (m != null && s != null) b.rpm to (m + s) else null
                        }
                        if (lo.size >= 2) bands += PlotBand("${cohort.cohortId}-b-band", color, lo, hi)
                    }
                }
            }
            listOf(PlotPaneSpec("Aggregate Boost Pressure (Mean ± 1σ)", units.boostLabel, traces = traces, bands = bands))
        }

        PlotterPreset.FUELING_AFR -> {
            val traces = cohorts.mapNotNull { cohort ->
                val color = palette[cohort.colorIndex % palette.size]
                val pts = cohort.rpmBins.mapNotNull { b -> b.afrMean?.let { b.rpm to it } }
                if (pts.size >= 2) PlotTrace("${cohort.cohortId}-afr", "${cohort.name} AFR (n=${cohort.pullCount})", "AFR", color, pts, strokeWidth = 2.5f) else null
            }
            listOf(PlotPaneSpec("Aggregate WOT AFR (Mean)", "AFR", traces = traces))
        }

        PlotterPreset.IGNITION_KNOCK -> {
            val timTraces = cohorts.mapNotNull { cohort ->
                val color = palette[cohort.colorIndex % palette.size]
                val pts = cohort.rpmBins.mapNotNull { b -> b.timingDegMean?.let { b.rpm to it } }
                if (pts.size >= 2) PlotTrace("${cohort.cohortId}-tim", "${cohort.name} Timing", "°", color, pts, strokeWidth = 2.5f) else null
            }
            val knockTraces = cohorts.mapNotNull { cohort ->
                val color = palette[cohort.colorIndex % palette.size]
                val pts = cohort.rpmBins.mapNotNull { b -> b.knockDegMean?.let { b.rpm to it } }
                if (pts.size >= 2) PlotTrace("${cohort.cohortId}-kr", "${cohort.name} Max Knock", "°KW", color, pts, strokeWidth = 2.4f) else null
            }
            listOf(
                PlotPaneSpec("Aggregate Ignition Timing (Mean)", "°BTDC", traces = timTraces),
                PlotPaneSpec("Aggregate Knock Retard (Mean)", "°KW", traces = knockTraces, forceLeftMinZero = true),
            )
        }
    }
}

private fun buildPlotPanes(
    preset: PlotterPreset,
    plotMode: PlotMode,
    xAxis: PlotterXAxis,
    units: PlotterUnits,
    showCrank: Boolean,
    pulls: List<PlotterWotPull>,
    tables: List<LogTable>,
    tablesById: Map<String, LogTable>,
    customSlots: List<CustomChannelSlot>,
    palette: List<Color>,
): List<PlotPaneSpec> {
    val isImp = units == PlotterUnits.IMPERIAL

    fun xValuesForPull(pull: PlotterWotPull, table: LogTable): DoubleArray = when (xAxis) {
        PlotterXAxis.RPM -> pull.dyno.rpm
        PlotterXAxis.PULL_TIME -> pull.dyno.pullTimeSec
        PlotterXAxis.TIME -> DoubleArray(pull.dyno.rowIndices.size) { k -> table.timeSec[pull.dyno.rowIndices[k]] }
        PlotterXAxis.SPEED -> DoubleArray(pull.dyno.speedKmh.size) { k ->
            if (isImp) pull.dyno.speedKmh[k] * VehicleDynoProfile.KMH_TO_MPH else pull.dyno.speedKmh[k]
        }
    }

    fun xValuesForFullTable(table: LogTable): DoubleArray = when (xAxis) {
        PlotterXAxis.RPM -> table.canonical(CanonicalSignal.RPM)?.values ?: table.timeSec
        PlotterXAxis.PULL_TIME, PlotterXAxis.TIME -> table.timeSec
        PlotterXAxis.SPEED -> table.channel(if (isImp) DerivedChannelIds.SPEED_MPH else DerivedChannelIds.SPEED_KMH)?.values ?: table.timeSec
    }

    fun pairPoints(xs: DoubleArray, ys: DoubleArray): List<Pair<Double, Double>> {
        val len = minOf(xs.size, ys.size)
        val out = ArrayList<Pair<Double, Double>>(len)
        for (i in 0 until len) {
            val x = xs[i]
            val y = ys[i]
            if (x.isFinite() && y.isFinite()) out.add(x to y)
        }
        return if (xAxis == PlotterXAxis.RPM || xAxis == PlotterXAxis.SPEED) out.sortedBy { it.first } else out
    }

    fun pullChannelPoints(pull: PlotterWotPull, table: LogTable, channelId: String): List<Pair<Double, Double>> {
        val ch = table.channel(channelId) ?: return emptyList()
        val xs = xValuesForPull(pull, table)
        val ys = DoubleArray(pull.dyno.rowIndices.size) { k -> ch.values[pull.dyno.rowIndices[k]] }
        return pairPoints(xs, ys)
    }

    fun pullKnockX(pull: PlotterWotPull, table: LogTable): List<Double> {
        val knock = table.channel(DerivedChannelIds.MAX_KNOCK_DEG) ?: return emptyList()
        val xs = xValuesForPull(pull, table)
        val out = mutableListOf<Double>()
        for (k in pull.dyno.rowIndices.indices) {
            val v = knock.values[pull.dyno.rowIndices[k]]
            if (v.isFinite() && v >= 1.5 && xs[k].isFinite()) out += xs[k]
        }
        return out
    }

    if (preset == PlotterPreset.DYNO) {
        val dynoTraces = mutableListOf<PlotTrace>()
        val secondaryTraces = mutableListOf<PlotTrace>()
        val knockXs = mutableListOf<Double>()

        pulls.forEachIndexed { idx, pull ->
            val table = tablesById[pull.logId] ?: return@forEachIndexed
            val baseColor = palette[idx % palette.size]
            val xs = xValuesForPull(pull, table)
            val prefix = if (pulls.size > 1) "${pull.shortLabel} " else ""

            val pwrArr = if (isImp) {
                if (showCrank) pull.dyno.crankHp else pull.dyno.whp
            } else {
                val src = if (showCrank) pull.dyno.crankHp else pull.dyno.whp
                DoubleArray(src.size) { src[it] * VehicleDynoProfile.HP_TO_KW }
            }
            val tqArr = if (isImp) {
                if (showCrank) pull.dyno.crankTqLbFt else pull.dyno.wtqLbFt
            } else {
                if (showCrank) pull.dyno.crankTqNm else pull.dyno.wtqNm
            }
            val pwrUnit = if (showCrank) units.crankPowerLabel else units.wheelPowerLabel

            dynoTraces += PlotTrace(
                id = "${pull.pullId}-pwr",
                label = "${prefix}${if (showCrank) "Crank " else ""}$pwrUnit",
                unit = pwrUnit,
                color = baseColor,
                points = pairPoints(xs, pwrArr),
                dashed = false,
                strokeWidth = 2.6f,
                useRightAxis = false,
            )
            dynoTraces += PlotTrace(
                id = "${pull.pullId}-tq",
                label = "${prefix}${if (showCrank) "Crank " else ""}TQ",
                unit = units.torqueLabel,
                color = if (pulls.size == 1) palette[2 % palette.size] else baseColor.copy(alpha = 0.78f),
                points = pairPoints(xs, tqArr),
                dashed = true,
                strokeWidth = 2.1f,
                useRightAxis = !isImp,
            )

            val boostId = if (isImp) DerivedChannelIds.REL_BOOST_PSI else DerivedChannelIds.REL_BOOST_MBAR
            val boostPts = pullChannelPoints(pull, table, boostId)
            if (boostPts.isNotEmpty()) {
                secondaryTraces += PlotTrace("${pull.pullId}-boost", "${prefix}Boost", units.boostLabel, baseColor, boostPts)
            }
            table.canonical(CanonicalSignal.TIMING_DEG)?.let { timCh ->
                val timPts = pullChannelPoints(pull, table, timCh.id)
                if (timPts.isNotEmpty()) {
                    secondaryTraces += PlotTrace(
                        id = "${pull.pullId}-tim",
                        label = "${prefix}Timing",
                        unit = "°",
                        color = if (pulls.size == 1) palette[1 % palette.size] else baseColor.copy(alpha = 0.65f),
                        points = timPts,
                        dashed = true,
                        strokeWidth = 1.7f,
                        useRightAxis = true,
                    )
                }
            }
            knockXs += pullKnockX(pull, table)
        }

        val refLines = if (isImp && xAxis == PlotterXAxis.RPM) listOf(5252.0 to "5252 RPM") else emptyList()
        val pane1 = PlotPaneSpec(
            title = if (showCrank) "Virtual Dyno — Estimated Crank Power & Torque" else "Virtual Dyno — Wheel Power & Torque",
            leftAxisLabel = if (isImp) "${units.wheelPowerLabel} / ${units.torqueLabel}" else units.wheelPowerLabel,
            rightAxisLabel = if (!isImp) units.torqueLabel else "",
            traces = dynoTraces,
            verticalReferenceX = refLines,
            knockMarkersX = knockXs,
            forceLeftMinZero = true,
            forceRightMinZero = !isImp,
        )
        val pane2 = PlotPaneSpec(
            title = "Boost & Ignition Timing",
            leftAxisLabel = units.boostLabel,
            rightAxisLabel = "°BTDC",
            traces = secondaryTraces,
            knockMarkersX = knockXs,
        )
        return listOfNotNull(pane1, pane2.takeIf { it.traces.isNotEmpty() })
    }

    fun buildChannelTraces(
        channelResolver: (LogTable) -> LogChannel?,
        shortName: String,
        unitOverride: String? = null,
        colorIndexOffset: Int = 0,
        dashed: Boolean = false,
        useRightAxis: Boolean = false,
    ): List<PlotTrace> {
        val out = mutableListOf<PlotTrace>()
        if (plotMode == PlotMode.WOT_PULLS) {
            pulls.forEachIndexed { idx, pull ->
                val table = tablesById[pull.logId] ?: return@forEachIndexed
                val ch = channelResolver(table) ?: return@forEachIndexed
                val pts = pullChannelPoints(pull, table, ch.id)
                if (pts.isNotEmpty()) {
                    val col = if (pulls.size == 1) palette[colorIndexOffset % palette.size] else palette[idx % palette.size]
                    val prefix = if (pulls.size > 1) "${pull.shortLabel} " else ""
                    out += PlotTrace("${pull.pullId}-${ch.id}-$colorIndexOffset", "$prefix$shortName", unitOverride ?: ch.unit, col, pts, dashed, useRightAxis = useRightAxis)
                }
            }
        } else {
            tables.forEachIndexed { idx, table ->
                val ch = channelResolver(table) ?: return@forEachIndexed
                val xs = xValuesForFullTable(table)
                val pts = pairPoints(xs, ch.values)
                if (pts.isNotEmpty()) {
                    val col = if (tables.size == 1) palette[colorIndexOffset % palette.size] else palette[idx % palette.size]
                    val prefix = if (tables.size > 1) "${table.label} " else ""
                    out += PlotTrace("${table.id}-${ch.id}-$colorIndexOffset", "$prefix$shortName", unitOverride ?: ch.unit, col, pts, dashed, useRightAxis = useRightAxis)
                }
            }
        }
        return out
    }

    return when (preset) {
        PlotterPreset.BOOST_SPOOL -> {
            val actBoostId = if (isImp) DerivedChannelIds.REL_BOOST_PSI else DerivedChannelIds.REL_BOOST_MBAR
            val reqBoostId = if (isImp) DerivedChannelIds.REQ_BOOST_PSI else DerivedChannelIds.REQ_BOOST_MBAR
            listOf(
                PlotPaneSpec(
                    title = "Boost Pressure (Actual vs Requested)",
                    leftAxisLabel = units.boostLabel,
                    traces = buildChannelTraces({ it.channel(actBoostId) }, "Boost Act", units.boostLabel, 0, dashed = false) +
                        buildChannelTraces({ it.channel(reqBoostId) }, "Boost Req", units.boostLabel, 2, dashed = true),
                ),
                PlotPaneSpec(
                    title = "Wastegate Duty & Cylinder Load",
                    leftAxisLabel = "WGDC %",
                    rightAxisLabel = "Load %",
                    traces = buildChannelTraces({ it.canonical(CanonicalSignal.WGDC_PCT) }, "WGDC", "%", 1, dashed = false, useRightAxis = false) +
                        buildChannelTraces({ it.canonical(CanonicalSignal.ACT_LOAD_PCT) }, "Load Act", "%", 0, dashed = false, useRightAxis = true) +
                        buildChannelTraces({ it.canonical(CanonicalSignal.REQ_LOAD_PCT) }, "Load Req", "%", 5, dashed = true, useRightAxis = true),
                ),
            )
        }

        PlotterPreset.FUELING_AFR -> listOf(
            PlotPaneSpec(
                title = "Air / Fuel Ratio (Actual vs Requested)",
                leftAxisLabel = "AFR",
                traces = buildChannelTraces({ it.channel(DerivedChannelIds.AFR_ACTUAL) }, "AFR Act", "AFR", 0, dashed = false) +
                    buildChannelTraces({ it.channel(DerivedChannelIds.AFR_REQUESTED) }, "AFR Req", "AFR", 2, dashed = true),
            ),
            PlotPaneSpec(
                title = "Fuel Trims & Airflow / Duty",
                leftAxisLabel = "Trim",
                rightAxisLabel = "MAF / IDC",
                traces = buildChannelTraces({ it.canonical(CanonicalSignal.STFT_FACTOR) }, "STFT", "", 1, dashed = false, useRightAxis = false) +
                    buildChannelTraces({ it.canonical(CanonicalSignal.LTFT_FACTOR) }, "LTFT", "", 5, dashed = true, useRightAxis = false) +
                    buildChannelTraces({ it.channel(DerivedChannelIds.IDC_PCT) ?: it.canonical(CanonicalSignal.MAF_GS) ?: it.canonical(CanonicalSignal.RAIL_PRESSURE) }, "Fuel/Air", null, 0, dashed = false, useRightAxis = true),
            ),
        )

        PlotterPreset.IGNITION_KNOCK -> {
            val iatId = if (isImp) DerivedChannelIds.IAT_F else DerivedChannelIds.IAT_C
            listOf(
                PlotPaneSpec(
                    title = "Ignition Timing & Intake Air Temp",
                    leftAxisLabel = "°BTDC",
                    rightAxisLabel = units.tempLabel,
                    traces = buildChannelTraces({ it.canonical(CanonicalSignal.TIMING_DEG) }, "Timing", "°", 0, dashed = false, useRightAxis = false) +
                        buildChannelTraces({ it.channel(iatId) }, "IAT", units.tempLabel, 2, dashed = true, useRightAxis = true),
                ),
                PlotPaneSpec(
                    title = "Knock Retard (Peak Across Cylinders)",
                    leftAxisLabel = "°KW Retard",
                    traces = buildChannelTraces({ it.channel(DerivedChannelIds.MAX_KNOCK_DEG) }, "Max Knock", "°KW", 4, dashed = false),
                    forceLeftMinZero = true,
                ),
            )
        }

        PlotterPreset.CUSTOM -> {
            val grouped = customSlots.groupBy { it.paneIndex }.toSortedMap()
            if (grouped.isEmpty()) {
                listOf(
                    PlotPaneSpec(
                        title = "Custom Plot — Pick channels in the ETs & Ch tab on the left",
                        leftAxisLabel = units.boostLabel,
                        traces = buildChannelTraces({ it.channel(if (isImp) DerivedChannelIds.REL_BOOST_PSI else DerivedChannelIds.REL_BOOST_MBAR) }, "Boost Act", units.boostLabel, 0),
                    )
                )
            } else {
                grouped.map { (paneIdx, slots) ->
                    val traces = slots.flatMapIndexed { sIdx, slot ->
                        buildChannelTraces(
                            channelResolver = { it.channel(slot.channelId) },
                            shortName = tables.firstNotNullOfOrNull { it.channel(slot.channelId)?.name } ?: slot.channelId,
                            colorIndexOffset = sIdx,
                            dashed = slot.useRightAxis,
                            useRightAxis = slot.useRightAxis,
                        )
                    }
                    val leftUnits = slots.filterNot { it.useRightAxis }.mapNotNull { s -> tables.firstNotNullOfOrNull { it.channel(s.channelId)?.unit } }.filter { it.isNotBlank() }.distinct().joinToString(" / ")
                    val rightUnits = slots.filter { it.useRightAxis }.mapNotNull { s -> tables.firstNotNullOfOrNull { it.channel(s.channelId)?.unit } }.filter { it.isNotBlank() }.distinct().joinToString(" / ")
                    PlotPaneSpec("Pane ${paneIdx + 1}", leftUnits.ifBlank { "Value" }, rightUnits, traces)
                }
            }
        }

        PlotterPreset.DYNO -> emptyList()
    }
}
