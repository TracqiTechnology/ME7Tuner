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
    var preset by remember { mutableStateOf<PlotterPreset?>(PlotterPreset.DYNO) }
    var plotMode by remember { mutableStateOf(PlotMode.WOT_PULLS) }
    var xAxisSelection by remember { mutableStateOf<PlotterXAxisSelection>(PlotterXAxisSelection.Standard(PlotterXAxis.RPM)) }
    var units by remember { mutableStateOf(PlotterUnits.IMPERIAL) }
    var zoomRange by remember { mutableStateOf<Pair<Double, Double>?>(null) }
    var statusNotice by remember { mutableStateOf<String?>(null) }

    // Vehicle dyno profile, pull filters, and custom ET ranges
    var dynoProfile by remember(car.id, car.family) { mutableStateOf(VehicleDynoProfile.defaultFor(car.family)) }
    var pullFilter by remember { mutableStateOf(PullFilterConfig()) }
    var etRanges by remember { mutableStateOf(EtRangeSpec.DEFAULTS) }

    // Unified multi-pane channel selection (every preset & custom parameter flows through this!)
    var paneConfigs by remember(car.id) { mutableStateOf<List<PlotPaneConfig>>(emptyList()) }
    var userCustomizedPanes by remember(car.id) { mutableStateOf(false) }
    var nextPaneId by remember(car.id) { mutableStateOf(2) }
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

    val allCohortTables = remember(cohortTablesById) { cohortTablesById.values.flatten() }
    val allCohortTablesById = remember(allCohortTables) { allCohortTables.associateBy { it.id } }
    val effectiveTables = if (plotMode == PlotMode.AGGREGATE_SETS) allCohortTables else loadedTables

    val parameterCatalog = remember(effectiveTables, units, plotMode) {
        LogChannelCatalog.buildCatalog(
            tables = effectiveTables,
            units = units,
            includeDyno = plotMode != PlotMode.FULL_LOG,
        )
    }
    val catalogById = remember(parameterCatalog) { parameterCatalog.associateBy { it.id } }

    // Populate / adapt unified paneConfigs cleanly when logs load, preset changes, or Imperial/Crank toggles
    LaunchedEffect(effectiveTables, units, dynoProfile.showCrankEstimate, plotMode) {
        val currentPreset = preset
        if (paneConfigs.isEmpty() || (!userCustomizedPanes && currentPreset != null)) {
            if (effectiveTables.isNotEmpty()) {
                val desiredPreset = if (plotMode == PlotMode.FULL_LOG && currentPreset == PlotterPreset.DYNO) {
                    PlotterPreset.BOOST_SPOOL
                } else {
                    currentPreset ?: PlotterPreset.DYNO
                }
                paneConfigs = LogChannelCatalog.presetPaneConfigs(
                    preset = desiredPreset,
                    tables = effectiveTables,
                    units = units,
                    showCrank = dynoProfile.showCrankEstimate,
                )
            }
        } else {
            val adapted = LogChannelCatalog.adaptPaneIdsForDisplaySettings(paneConfigs, units, dynoProfile.showCrankEstimate)
            val cleaned = if (plotMode == PlotMode.FULL_LOG) {
                val dynoIds = LogChannelCatalog.virtualDynoDescriptors(PlotterUnits.IMPERIAL).map { it.id }.toSet() +
                    LogChannelCatalog.virtualDynoDescriptors(PlotterUnits.METRIC).map { it.id }.toSet()
                val stripped = adapted.map { p ->
                    p.copy(
                        leftChannelIds = p.leftChannelIds.filterNot { it in dynoIds },
                        rightChannelIds = p.rightChannelIds.filterNot { it in dynoIds },
                    )
                }
                if (stripped.all { it.totalSelected == 0 } && effectiveTables.isNotEmpty()) {
                    LogChannelCatalog.presetPaneConfigs(PlotterPreset.BOOST_SPOOL, effectiveTables, units, dynoProfile.showCrankEstimate)
                } else stripped
            } else adapted
            if (cleaned != paneConfigs) paneConfigs = cleaned
        }
    }

    fun togglePaneChannel(paneIdx: Int, useRightAxis: Boolean, channelId: String) {
        val base = if (paneConfigs.isEmpty()) listOf(PlotPaneConfig(0), PlotPaneConfig(1)) else paneConfigs
        if (paneIdx !in base.indices) return
        paneConfigs = base.mapIndexed { idx, p ->
            if (idx != paneIdx) p
            else if (useRightAxis) {
                val next = if (channelId in p.rightChannelIds) p.rightChannelIds - channelId else p.rightChannelIds + channelId
                p.copy(rightChannelIds = next)
            } else {
                val next = if (channelId in p.leftChannelIds) p.leftChannelIds - channelId else p.leftChannelIds + channelId
                p.copy(leftChannelIds = next)
            }
        }
        userCustomizedPanes = true
        preset = null
    }

    fun setPaneAxisChannels(paneIdx: Int, useRightAxis: Boolean, channelIds: List<String>) {
        val base = if (paneConfigs.isEmpty()) listOf(PlotPaneConfig(0), PlotPaneConfig(1)) else paneConfigs
        if (paneIdx !in base.indices) return
        val distinctIds = channelIds.distinct()
        paneConfigs = base.mapIndexed { idx, p ->
            if (idx != paneIdx) p
            else if (useRightAxis) p.copy(rightChannelIds = distinctIds)
            else p.copy(leftChannelIds = distinctIds)
        }
        userCustomizedPanes = true
        preset = null
    }

    // Build synchronized PlotPaneSpecs for the active mode from unified paneConfigs
    val panes = remember(
        paneConfigs, plotMode, xAxisSelection, units, dynoProfile.showCrankEstimate,
        activePulls, loadedTables, tablesById,
        nonEmptyCohortResults, allCohortTablesById, showStdBands, showIndividualPullsInSets, catalogById, tq
    ) {
        if (plotMode == PlotMode.AGGREGATE_SETS) {
            buildUnifiedAggregatePlotPanes(
                paneConfigs = paneConfigs,
                units = units,
                cohorts = nonEmptyCohortResults,
                tablesById = allCohortTablesById,
                catalogById = catalogById,
                showStdBands = showStdBands,
                showIndividualPulls = showIndividualPullsInSets,
                palette = tq.chart,
            )
        } else {
            buildUnifiedPlotPanes(
                paneConfigs = paneConfigs,
                plotMode = plotMode,
                xAxisSelection = xAxisSelection,
                units = units,
                pulls = activePulls,
                tables = loadedTables,
                tablesById = tablesById,
                catalogById = catalogById,
                palette = tq.chart,
            )
        }
    }

    val effectiveXAxisSelection = if (plotMode == PlotMode.AGGREGATE_SETS) {
        PlotterXAxisSelection.Standard(PlotterXAxis.RPM)
    } else xAxisSelection
    val effectiveXLabel = effectiveXAxisSelection.chartAxisName
    val xUnit = when (effectiveXAxisSelection) {
        is PlotterXAxisSelection.Standard -> when (effectiveXAxisSelection.axis) {
            PlotterXAxis.RPM -> "RPM"
            PlotterXAxis.PULL_TIME, PlotterXAxis.TIME -> "s"
            PlotterXAxis.SPEED -> units.speedLabel
        }
        is PlotterXAxisSelection.Channel -> effectiveXAxisSelection.unit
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
                        catalog = parameterCatalog,
                        search = channelSearch,
                        onSearchChange = { channelSearch = it },
                        paneConfigs = paneConfigs.ifEmpty { listOf(PlotPaneConfig(0), PlotPaneConfig(1)) },
                        onToggleChannel = { pIdx, right, chId -> togglePaneChannel(pIdx, right, chId) },
                        onClearAllChannels = {
                            paneConfigs = paneConfigs.map { it.copy(leftChannelIds = emptyList(), rightChannelIds = emptyList()) }
                            userCustomizedPanes = true
                            preset = null
                        },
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
                                xAxisSelection = PlotterXAxisSelection.Standard(PlotterXAxis.RPM)
                            } else if (m == PlotMode.FULL_LOG && xAxisSelection == PlotterXAxisSelection.Standard(PlotterXAxis.PULL_TIME)) {
                                xAxisSelection = PlotterXAxisSelection.Standard(PlotterXAxis.TIME)
                            }
                            zoomRange = null
                        },
                    )
                }

                Spacer(Modifier.width(4.dp))

                // Quick starter presets (populate the multi-select channel spinners below so any parameter can be added/removed freely)
                listOf(
                    PlotterPreset.DYNO,
                    PlotterPreset.BOOST_SPOOL,
                    PlotterPreset.FUELING_AFR,
                    PlotterPreset.IGNITION_KNOCK,
                ).forEach { p ->
                    CompactPill(
                        label = p.label,
                        selected = preset == p,
                        accent = tq.amber,
                        testTag = "plotter-preset-${p.name}",
                        onClick = {
                            preset = p
                            userCustomizedPanes = false
                            if (p == PlotterPreset.DYNO && plotMode == PlotMode.FULL_LOG) {
                                plotMode = PlotMode.WOT_PULLS
                                xAxisSelection = PlotterXAxisSelection.Standard(PlotterXAxis.RPM)
                            }
                            if (effectiveTables.isNotEmpty()) {
                                paneConfigs = LogChannelCatalog.presetPaneConfigs(p, effectiveTables, units, dynoProfile.showCrankEstimate)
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
                        val presetSlug = (preset?.name ?: "custom").lowercase(Locale.ROOT)
                        val dest = fileChooser.save("Export Plot PNG", "${car.name.replace(Regex("[^A-Za-z0-9_-]"), "_")}_$presetSlug.png")
                        if (dest != null) {
                            scope.launch {
                                val title = "${car.name} — ${if (plotMode == PlotMode.AGGREGATE_SETS) "Aggregate Comparison" else (preset?.label ?: "Custom Parameters")}"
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
                                        exportPlotterPng(dest, title, subtitle, panes, effectiveXLabel, xUnit, zoomRange)
                                    }.exceptionOrNull()?.message
                                }
                                statusNotice = err?.let { "PNG export failed: $it" } ?: "Saved chart image to ${dest.name}"
                            }
                        }
                    },
                )
            }

            // Categorized Checkbox Spinner Dropdowns + X-Axis Spinner + Live String-Search Autosuggest
            PlotAxesBar(
                catalog = parameterCatalog,
                xAxisSelection = xAxisSelection,
                allowPullTimeX = plotMode == PlotMode.WOT_PULLS,
                forceRpmX = plotMode == PlotMode.AGGREGATE_SETS,
                onXAxisChange = { sel -> xAxisSelection = sel; zoomRange = null },
                paneConfigs = paneConfigs.ifEmpty { listOf(PlotPaneConfig(0), PlotPaneConfig(1)) },
                onToggleChannel = { pIdx, right, chId -> togglePaneChannel(pIdx, right, chId) },
                onSetAxisChannels = { pIdx, right, ids -> setPaneAxisChannels(pIdx, right, ids) },
                onAddPane = {
                    val base = paneConfigs.ifEmpty { listOf(PlotPaneConfig(0), PlotPaneConfig(1)) }
                    if (base.size < 4) {
                        paneConfigs = base + PlotPaneConfig(paneId = nextPaneId++)
                        userCustomizedPanes = true
                        preset = null
                    }
                },
                onRemovePane = { idx ->
                    if (paneConfigs.size > 1 && idx in paneConfigs.indices) {
                        paneConfigs = paneConfigs.filterIndexed { i, _ -> i != idx }
                        userCustomizedPanes = true
                        preset = null
                    }
                },
            )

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
                xAxisLabel = effectiveXLabel,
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
// Unified Multi-Pane Plot Builders (supports EVERY logged, derived & dyno parameter)
// ─────────────────────────────────────────────────────────────────────────────

private val DYNO_POWER_OR_TORQUE_IDS = setOf(
    DerivedChannelIds.DYNO_WHP, DerivedChannelIds.DYNO_WKW,
    DerivedChannelIds.DYNO_WTQ_LBFT, DerivedChannelIds.DYNO_WTQ_NM,
    DerivedChannelIds.DYNO_CRANK_HP, DerivedChannelIds.DYNO_CRANK_KW,
    DerivedChannelIds.DYNO_CRANK_TQ_LBFT, DerivedChannelIds.DYNO_CRANK_TQ_NM,
)

private val DYNO_TORQUE_IDS = setOf(
    DerivedChannelIds.DYNO_WTQ_LBFT, DerivedChannelIds.DYNO_WTQ_NM,
    DerivedChannelIds.DYNO_CRANK_TQ_LBFT, DerivedChannelIds.DYNO_CRANK_TQ_NM,
)

private val IMPERIAL_POWER_IDS = setOf(DerivedChannelIds.DYNO_WHP, DerivedChannelIds.DYNO_CRANK_HP)

private fun buildPaneTitleAndAxes(
    paneIdx: Int,
    config: PlotPaneConfig,
    catalogById: Map<String, PlotParameterDescriptor>,
    suffix: String = "",
): Triple<String, String, String> {
    fun nameOf(id: String): String = catalogById[id]?.shortLabel ?: id
    fun unitOf(id: String): String = catalogById[id]?.unit.orEmpty()

    val leftNames = config.leftChannelIds.map(::nameOf)
    val rightNames = config.rightChannelIds.map(::nameOf)

    val titleBody = buildString {
        if (leftNames.isNotEmpty()) {
            append(if (leftNames.size <= 3) leftNames.joinToString(", ") else "${leftNames.take(2).joinToString(", ")} +${leftNames.size - 2}")
        }
        if (rightNames.isNotEmpty()) {
            if (isNotEmpty()) append("  ·  ")
            append(if (rightNames.size <= 2) rightNames.joinToString(", ") else "${rightNames.take(2).joinToString(", ")} +${rightNames.size - 2}")
        }
        if (isEmpty()) append("Pane ${paneIdx + 1}")
        if (suffix.isNotEmpty()) append(" ($suffix)")
    }

    val leftUnit = config.leftChannelIds.map(::unitOf).filter { it.isNotBlank() }.distinct().joinToString(" / ").ifBlank { "Value" }
    val rightUnit = config.rightChannelIds.map(::unitOf).filter { it.isNotBlank() }.distinct().joinToString(" / ")
    return Triple(titleBody, leftUnit, rightUnit)
}

private fun buildUnifiedAggregatePlotPanes(
    paneConfigs: List<PlotPaneConfig>,
    units: PlotterUnits,
    cohorts: List<AggregatedCohortResult>,
    tablesById: Map<String, LogTable>,
    catalogById: Map<String, PlotParameterDescriptor>,
    showStdBands: Boolean,
    showIndividualPulls: Boolean,
    palette: List<Color>,
): List<PlotPaneSpec> {
    if (cohorts.isEmpty() || paneConfigs.isEmpty()) return emptyList()
    val isImp = units == PlotterUnits.IMPERIAL

    return paneConfigs.mapIndexedNotNull { paneIdx, cfg ->
        if (cfg.totalSelected == 0) return@mapIndexedNotNull null
        val traces = mutableListOf<PlotTrace>()
        val bands = mutableListOf<PlotBand>()

        val channelSlots = cfg.leftChannelIds.map { it to false } + cfg.rightChannelIds.map { it to true }

        channelSlots.forEachIndexed { chIdx, (chId, isRight) ->
            val desc = catalogById[chId]
            val chLabel = desc?.shortLabel ?: chId
            val chUnit = desc?.unit.orEmpty()
            val isTorque = chId in DYNO_TORQUE_IDS
            val isPrimaryChannelOnAxis = (if (isRight) cfg.rightChannelIds.indexOf(chId) else cfg.leftChannelIds.indexOf(chId)) == 0
            val forceZeroBand = chId in DYNO_POWER_OR_TORQUE_IDS || chId == DerivedChannelIds.MAX_KNOCK_DEG

            cohorts.forEach { cohort ->
                val baseColor = if (cohorts.size == 1) {
                    palette[chIdx % palette.size]
                } else {
                    palette[cohort.colorIndex % palette.size]
                }
                val color = if (cohorts.size > 1 && (isRight || !isPrimaryChannelOnAxis)) baseColor.copy(alpha = 0.78f) else baseColor

                // Optional faint raw individual pulls behind the primary left channel of each cohort
                if (showIndividualPulls && !isRight && isPrimaryChannelOnAxis) {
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
                                color = baseColor.copy(alpha = 0.18f),
                                points = pts,
                                strokeWidth = 1.0f,
                                useRightAxis = false,
                            )
                        }
                    }
                }

                val bins = AggregateSetAnalyzer.aggregateChannelByRpm(cohort.pulls, tablesById, chId)
                if (bins.size < 2) return@forEach

                val meanPts = bins.map { it.rpm to it.mean }
                if (showStdBands && cohort.pullCount >= 2 && isPrimaryChannelOnAxis && !isRight) {
                    val loPts = bins.map { b -> b.rpm to if (forceZeroBand) (b.mean - b.std).coerceAtLeast(0.0) else (b.mean - b.std) }
                    val hiPts = bins.map { b -> b.rpm to (b.mean + b.std) }
                    bands += PlotBand("${cohort.cohortId}-$chId-band", baseColor, loPts, hiPts, useRightAxis = false)
                }

                val labelPrefix = if (cohorts.size > 1) "${cohort.name} " else ""
                val nSuffix = if (isPrimaryChannelOnAxis && !isRight) " (n=${cohort.pullCount})" else ""
                traces += PlotTrace(
                    id = "${cohort.cohortId}-$paneIdx-$chId-${if (isRight) "R" else "L"}",
                    label = "$labelPrefix$chLabel$nSuffix",
                    unit = chUnit,
                    color = color,
                    points = meanPts,
                    dashed = isRight || isTorque || (cohorts.size > 1 && !isPrimaryChannelOnAxis),
                    strokeWidth = if (isPrimaryChannelOnAxis && !isRight) 2.6f else 1.9f,
                    useRightAxis = isRight,
                )
            }
        }

        if (traces.isEmpty()) return@mapIndexedNotNull null
        val (title, leftUnit, rightUnit) = buildPaneTitleAndAxes(
            paneIdx = paneIdx,
            config = cfg,
            catalogById = catalogById,
            suffix = if (showStdBands) "Mean ± 1σ" else "Mean",
        )
        val hasImpPower = isImp && cfg.leftChannelIds.any { it in IMPERIAL_POWER_IDS }
        val forceLeftZero = cfg.leftChannelIds.isNotEmpty() && cfg.leftChannelIds.all { it in DYNO_POWER_OR_TORQUE_IDS || it == DerivedChannelIds.MAX_KNOCK_DEG }
        val forceRightZero = cfg.rightChannelIds.isNotEmpty() && cfg.rightChannelIds.all { it in DYNO_POWER_OR_TORQUE_IDS || it == DerivedChannelIds.MAX_KNOCK_DEG }

        PlotPaneSpec(
            title = title,
            leftAxisLabel = leftUnit,
            rightAxisLabel = rightUnit,
            traces = traces,
            bands = bands,
            verticalReferenceX = if (hasImpPower) listOf(5252.0 to "5252 RPM") else emptyList(),
            forceLeftMinZero = forceLeftZero,
            forceRightMinZero = forceRightZero,
        )
    }
}

private fun buildUnifiedPlotPanes(
    paneConfigs: List<PlotPaneConfig>,
    plotMode: PlotMode,
    xAxisSelection: PlotterXAxisSelection,
    units: PlotterUnits,
    pulls: List<PlotterWotPull>,
    tables: List<LogTable>,
    tablesById: Map<String, LogTable>,
    catalogById: Map<String, PlotParameterDescriptor>,
    palette: List<Color>,
): List<PlotPaneSpec> {
    if (paneConfigs.isEmpty()) return emptyList()
    val isImp = units == PlotterUnits.IMPERIAL

    val shouldSortX = when (xAxisSelection) {
        is PlotterXAxisSelection.Standard -> xAxisSelection.axis == PlotterXAxis.RPM || xAxisSelection.axis == PlotterXAxis.SPEED
        is PlotterXAxisSelection.Channel -> !xAxisSelection.channelId.contains("time", ignoreCase = true)
    }

    fun xValuesForPull(pull: PlotterWotPull, table: LogTable): DoubleArray = when (xAxisSelection) {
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

    val allKnockXs = if (plotMode == PlotMode.WOT_PULLS) {
        pulls.flatMap { p -> tablesById[p.logId]?.let { pullKnockX(p, it) }.orEmpty() }
    } else emptyList()

    return paneConfigs.mapIndexedNotNull { paneIdx, cfg ->
        if (cfg.totalSelected == 0) return@mapIndexedNotNull null
        val traces = mutableListOf<PlotTrace>()
        val channelSlots = cfg.leftChannelIds.map { it to false } + cfg.rightChannelIds.map { it to true }

        channelSlots.forEachIndexed { chIdx, (chId, isRight) ->
            val desc = catalogById[chId]
            val chName = desc?.shortLabel ?: chId
            val chUnit = desc?.unit.orEmpty()
            val isTorque = chId in DYNO_TORQUE_IDS
            val isPrimary = (if (isRight) cfg.rightChannelIds.indexOf(chId) else cfg.leftChannelIds.indexOf(chId)) == 0

            if (plotMode == PlotMode.WOT_PULLS) {
                pulls.forEachIndexed { pIdx, pull ->
                    val table = tablesById[pull.logId] ?: return@forEachIndexed
                    val ys = AggregateSetAnalyzer.pullChannelArray(pull, table, chId) ?: return@forEachIndexed
                    val pts = pairPoints(xValuesForPull(pull, table), ys)
                    if (pts.isEmpty()) return@forEachIndexed

                    val baseColor = if (pulls.size == 1) palette[chIdx % palette.size] else palette[pIdx % palette.size]
                    val col = if (pulls.size > 1 && (isRight || !isPrimary)) baseColor.copy(alpha = 0.76f) else baseColor
                    val prefix = if (pulls.size > 1) "${pull.shortLabel} " else ""
                    traces += PlotTrace(
                        id = "${pull.pullId}-$paneIdx-$chId-${if (isRight) "R" else "L"}",
                        label = "$prefix$chName",
                        unit = chUnit.ifBlank { table.channel(chId)?.unit.orEmpty() },
                        color = col,
                        points = pts,
                        dashed = isRight || isTorque || (pulls.size > 1 && !isPrimary),
                        strokeWidth = if (isPrimary && !isRight) 2.5f else 1.9f,
                        useRightAxis = isRight,
                    )
                }
            } else {
                tables.forEachIndexed { tIdx, table ->
                    val ch = table.channel(chId) ?: return@forEachIndexed
                    val pts = pairPoints(xValuesForFullTable(table), ch.values)
                    if (pts.isEmpty()) return@forEachIndexed

                    val baseColor = if (tables.size == 1) palette[chIdx % palette.size] else palette[tIdx % palette.size]
                    val col = if (tables.size > 1 && (isRight || !isPrimary)) baseColor.copy(alpha = 0.76f) else baseColor
                    val prefix = if (tables.size > 1) "${table.label} " else ""
                    traces += PlotTrace(
                        id = "${table.id}-$paneIdx-$chId-${if (isRight) "R" else "L"}",
                        label = "$prefix$chName",
                        unit = chUnit.ifBlank { ch.unit },
                        color = col,
                        points = pts,
                        dashed = isRight || (tables.size > 1 && !isPrimary),
                        strokeWidth = if (isPrimary && !isRight) 2.2f else 1.7f,
                        useRightAxis = isRight,
                    )
                }
            }
        }

        if (traces.isEmpty()) return@mapIndexedNotNull null
        val (title, leftUnit, rightUnit) = buildPaneTitleAndAxes(paneIdx, cfg, catalogById)
        val isRpmX = xAxisSelection == PlotterXAxisSelection.Standard(PlotterXAxis.RPM)
        val hasImpPower = isImp && isRpmX && cfg.leftChannelIds.any { it in IMPERIAL_POWER_IDS }
        val forceLeftZero = cfg.leftChannelIds.isNotEmpty() && cfg.leftChannelIds.all { it in DYNO_POWER_OR_TORQUE_IDS || it == DerivedChannelIds.MAX_KNOCK_DEG }
        val forceRightZero = cfg.rightChannelIds.isNotEmpty() && cfg.rightChannelIds.all { it in DYNO_POWER_OR_TORQUE_IDS || it == DerivedChannelIds.MAX_KNOCK_DEG }
        val showKnockMarkers = cfg.leftChannelIds.any { it in DYNO_POWER_OR_TORQUE_IDS || it == DerivedChannelIds.REL_BOOST_PSI || it == DerivedChannelIds.REL_BOOST_MBAR }

        PlotPaneSpec(
            title = title,
            leftAxisLabel = leftUnit,
            rightAxisLabel = rightUnit,
            traces = traces,
            verticalReferenceX = if (hasImpPower) listOf(5252.0 to "5252 RPM") else emptyList(),
            knockMarkersX = if (showKnockMarkers) allKnockXs else emptyList(),
            forceLeftMinZero = forceLeftZero,
            forceRightMinZero = forceRightZero,
        )
    }
}
