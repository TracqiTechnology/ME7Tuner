package ui.screens.plotter

import data.logs.RevisionLogStore
import data.logs.StoredLog
import data.model.EcuPlatform
import data.project.Car
import domain.model.logplotter.*
import domain.model.optimizer.PullSegmenter.PullQuality
import domain.session.CarSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ui.components.PlotPaneSpec
import ui.components.exportPlotterPng
import java.io.Closeable
import java.io.File
import java.util.Locale

/**
 * Immutable presentation state for [LogPlotterScreen].
 *
 * Mapped cleanly from [CarSession]'s [domain.port.LogPlotterRepository] so the Composable
 * never touches `CurrentProject` or `ProjectAccess` directly.
 */
data class LogPlotterUiState(
    val car: Car? = null,
    val otherCars: List<Car> = emptyList(),
    val logsByRevision: List<Pair<Int, List<StoredLog>>> = emptyList(),
    val availableRevisions: List<Int> = emptyList(),
    val allCarLogs: List<StoredLog> = emptyList(),
    val externalLogs: List<ExternalLogSource> = emptyList(),
    val selectedLogIds: Set<String> = emptySet(),
    val dataPanelOpen: Boolean = true,
    val setupDrawerOpen: Boolean = false,
    val activePicker: Pair<Int, Boolean>? = null,
    val exportMenuOpen: Boolean = false,
    val plotMode: PlotMode = PlotMode.WOT_PULLS,
    val activeViewPreset: PlotterPreset = PlotterPreset.DYNO,
    val userCustomizedPanes: Boolean = false,
    val xAxisSelection: PlotterXAxisSelection = PlotterXAxisSelection.Standard(PlotterXAxis.RPM),
    val units: PlotterUnits = PlotterUnits.IMPERIAL,
    val zoomRange: Pair<Double, Double>? = null,
    val statusNotice: String? = null,
    val dynoProfile: VehicleDynoProfile = VehicleDynoProfile.defaultFor(EcuPlatform.ME7),
    val pullFilter: PullFilterConfig = PullFilterConfig(),
    val etRanges: List<EtRangeSpec> = EtRangeSpec.DEFAULTS,
    val paneConfigs: List<PlotPaneConfig> = emptyList(),
    val cohorts: List<LogCohortDefinition> = emptyList(),
    val showStdBands: Boolean = true,
    val showIndividualPullsInSets: Boolean = false,
    val loadedTables: List<LogTable> = emptyList(),
    val tablesById: Map<String, LogTable> = emptyMap(),
    val isLoadingLogs: Boolean = false,
    val cohortTablesById: Map<String, List<LogTable>> = emptyMap(),
    val allCohortTables: List<LogTable> = emptyList(),
    val allCohortTablesById: Map<String, LogTable> = emptyMap(),
    val isLoadingCohorts: Boolean = false,
    val cohortLoadProgress: String? = null,
    val allDetectedPulls: List<PlotterWotPull> = emptyList(),
    val filteredPulls: List<PlotterWotPull> = emptyList(),
    val selectedPullIds: Set<String> = emptySet(),
    val activePulls: List<PlotterWotPull> = emptyList(),
    val cohortResults: List<AggregatedCohortResult> = emptyList(),
    val nonEmptyCohortResults: List<AggregatedCohortResult> = emptyList(),
    val cohortDeltas: List<CohortDeltaSummary> = emptyList(),
    val parameterCatalog: List<PlotParameterDescriptor> = emptyList(),
    val catalogById: Map<String, PlotParameterDescriptor> = emptyMap()
) {
    val effectiveTables: List<LogTable>
        get() = if (plotMode == PlotMode.AGGREGATE_SETS) allCohortTables else loadedTables

    val effectiveXAxisSelection: PlotterXAxisSelection
        get() = if (plotMode == PlotMode.AGGREGATE_SETS) {
            PlotterXAxisSelection.Standard(PlotterXAxis.RPM)
        } else xAxisSelection

    val readoutPillText: String
        get() {
            val basis = if (dynoProfile.showCrankEstimate) "Crank" else "Wheel"
            val corr = when (dynoProfile.correctionStandard) {
                DynoCorrectionStandard.UNCORRECTED -> "Uncorrected"
                DynoCorrectionStandard.SAE_J1349 -> "SAE"
                DynoCorrectionStandard.STD_J607 -> "STD"
            }
            val u = if (units == PlotterUnits.IMPERIAL) "Imperial" else "Metric"
            return "$basis · $corr · $u"
        }
}

private data class LogLoadKey(
    val storedKeys: List<String>,
    val externalPaths: List<String>,
    val hack5120: Boolean
)

private data class CohortLoadKey(
    val carId: String,
    val hack5120: Boolean,
    val members: List<Triple<String, Pair<Set<Int>, Set<String>>, Pair<List<String>, List<String>>>>,
    val repoChangeTick: Long
)

/**
 * Presentation ViewModel for the interactive multi-log plotter, Virtual Dyno, arbitrary ET
 * calculator, and Aggregate Cohort comparison workspace — scoped to [CarSession].
 */
class LogPlotterViewModel(
    private val session: CarSession
) : Closeable {

    private val viewModelScope = CoroutineScope(
        SupervisorJob(session.scope.coroutineContext[Job]) + session.dispatchers.default
    )
    private val stateLock = Any()

    private var boundCar: Car? = null
    private var boundInitialLogId: String? = null
    private var nextPaneId: Int = 3
    private var userEditedPullSelection: Boolean = false
    private var lastLogLoadKey: LogLoadKey? = null
    private var lastCohortLoadKey: CohortLoadKey? = null
    private var logLoadSeq: Long = 0L
    private var cohortLoadSeq: Long = 0L
    private var logLoadJob: Job? = null
    private var cohortLoadJob: Job? = null

    private val _uiState = MutableStateFlow(LogPlotterUiState())
    val uiState: StateFlow<LogPlotterUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.plotter.changes.collect {
                refreshFromRepository()
            }
        }
    }

    /** Bind or refresh the active [car] and optional [initialLogId] requested by navigation. */
    fun bindCar(car: Car, initialLogId: String? = null) {
        val needsRefresh = synchronized(stateLock) {
            if (boundCar == car && boundInitialLogId == initialLogId) {
                false
            } else {
                val carChanged = boundCar?.id != car.id
                val initialChanged = boundInitialLogId != initialLogId
                boundCar = car
                boundInitialLogId = initialLogId

                val (logsByRev, allLogs, otherCars) = readRepositorySnapshot(car)
                val availRevs = logsByRev.map { it.first }
                val defaults = computeDefaultLogIds(car, initialLogId, logsByRev, allLogs)

                if (carChanged) {
                    logLoadSeq++
                    cohortLoadSeq++
                    logLoadJob?.cancel()
                    cohortLoadJob?.cancel()
                    lastLogLoadKey = null
                    lastCohortLoadKey = null
                    nextPaneId = 3
                    userEditedPullSelection = false
                    val defaultCohorts = buildDefaultCohorts(availRevs)
                    val defaultProfile = VehicleDynoProfile.defaultFor(car.family, car.name)
                    _uiState.update { prev ->
                        prev.copy(
                            car = car,
                            otherCars = otherCars,
                            logsByRevision = logsByRev,
                            availableRevisions = availRevs,
                            allCarLogs = allLogs,
                            externalLogs = emptyList(),
                            selectedLogIds = defaults,
                            userCustomizedPanes = false,
                            dynoProfile = defaultProfile,
                            paneConfigs = emptyList(),
                            cohorts = defaultCohorts,
                            loadedTables = emptyList(),
                            tablesById = emptyMap(),
                            isLoadingLogs = false,
                            cohortTablesById = emptyMap(),
                            allCohortTables = emptyList(),
                            allCohortTablesById = emptyMap(),
                            isLoadingCohorts = false,
                            cohortLoadProgress = null,
                            allDetectedPulls = emptyList(),
                            filteredPulls = emptyList(),
                            selectedPullIds = emptySet(),
                            activePulls = emptyList(),
                            cohortResults = emptyList(),
                            nonEmptyCohortResults = emptyList(),
                            cohortDeltas = emptyList(),
                            parameterCatalog = emptyList(),
                            catalogById = emptyMap(),
                            zoomRange = null,
                            activePicker = null
                        )
                    }
                } else {
                    _uiState.update { prev ->
                        val nextSelected = when {
                            initialChanged && initialLogId != null && allLogs.any { it.id == initialLogId } ->
                                setOf(initialLogId)
                            initialLogId != null && allLogs.any { it.id == initialLogId } ->
                                prev.selectedLogIds + initialLogId
                            prev.selectedLogIds.isEmpty() && defaults.isNotEmpty() ->
                                defaults
                            else -> prev.selectedLogIds
                        }
                        prev.copy(
                            car = car,
                            otherCars = otherCars,
                            logsByRevision = logsByRev,
                            availableRevisions = availRevs,
                            allCarLogs = allLogs,
                            selectedLogIds = nextSelected
                        )
                    }
                }
                true
            }
        }
        if (needsRefresh) {
            recomputeDerivedAndMaybeLoad()
        }
    }

    // ── Navigation / Workspace UI Controls ────────────────────────────────

    fun toggleDataPanel() {
        _uiState.update { it.copy(dataPanelOpen = !it.dataPanelOpen) }
    }

    fun toggleSetupDrawer() {
        _uiState.update { prev ->
            val nextOpen = !prev.setupDrawerOpen
            prev.copy(
                setupDrawerOpen = nextOpen,
                activePicker = if (nextOpen) null else prev.activePicker
            )
        }
    }

    fun dismissSetupDrawer() {
        _uiState.update { it.copy(setupDrawerOpen = false) }
    }

    fun setExportMenuOpen(open: Boolean) {
        _uiState.update { it.copy(exportMenuOpen = open) }
    }

    fun dismissStatusNotice() {
        _uiState.update { it.copy(statusNotice = null) }
    }

    fun setZoomRange(range: Pair<Double, Double>?) {
        _uiState.update { it.copy(zoomRange = range) }
    }

    internal fun selectPlotMode(mode: PlotMode) {
        synchronized(stateLock) {
            _uiState.update { prev ->
                val nextXAxis = when {
                    mode == PlotMode.AGGREGATE_SETS -> PlotterXAxisSelection.Standard(PlotterXAxis.RPM)
                    mode == PlotMode.FULL_LOG && prev.xAxisSelection == PlotterXAxisSelection.Standard(PlotterXAxis.PULL_TIME) ->
                        PlotterXAxisSelection.Standard(PlotterXAxis.TIME)
                    else -> prev.xAxisSelection
                }
                prev.copy(
                    plotMode = mode,
                    activePicker = null,
                    xAxisSelection = nextXAxis,
                    zoomRange = null
                )
            }
        }
        recomputeDerivedAndMaybeLoad()
    }

    fun selectViewPreset(preset: PlotterPreset) {
        synchronized(stateLock) {
            _uiState.update { prev ->
                val switchToWot = preset == PlotterPreset.DYNO && prev.plotMode == PlotMode.FULL_LOG
                val nextMode = if (switchToWot) PlotMode.WOT_PULLS else prev.plotMode
                val nextXAxis = if (switchToWot) PlotterXAxisSelection.Standard(PlotterXAxis.RPM) else prev.xAxisSelection
                val effective = if (nextMode == PlotMode.AGGREGATE_SETS) prev.allCohortTables else prev.loadedTables
                val nextPanes = if (effective.isNotEmpty()) {
                    LogChannelCatalog.presetPaneConfigs(
                        preset = preset,
                        tables = effective,
                        units = prev.units,
                        showCrank = prev.dynoProfile.showCrankEstimate,
                        isAggregateSets = nextMode == PlotMode.AGGREGATE_SETS
                    )
                } else prev.paneConfigs
                prev.copy(
                    activeViewPreset = preset,
                    userCustomizedPanes = false,
                    activePicker = null,
                    plotMode = nextMode,
                    xAxisSelection = nextXAxis,
                    paneConfigs = nextPanes,
                    zoomRange = null
                )
            }
        }
        recomputeDerivedAndMaybeLoad()
    }

    fun resetCustomPanes() {
        synchronized(stateLock) {
            _uiState.update { prev ->
                val effective = prev.effectiveTables
                val nextPanes = if (effective.isNotEmpty()) {
                    LogChannelCatalog.presetPaneConfigs(
                        preset = prev.activeViewPreset,
                        tables = effective,
                        units = prev.units,
                        showCrank = prev.dynoProfile.showCrankEstimate,
                        isAggregateSets = prev.plotMode == PlotMode.AGGREGATE_SETS
                    )
                } else prev.paneConfigs
                prev.copy(
                    userCustomizedPanes = false,
                    activePicker = null,
                    paneConfigs = nextPanes
                )
            }
        }
    }

    fun selectXAxis(selection: PlotterXAxisSelection) {
        _uiState.update { it.copy(xAxisSelection = selection, zoomRange = null) }
    }

    // ── Log & Pull Selection ──────────────────────────────────────────────

    fun toggleLog(logId: String) {
        synchronized(stateLock) {
            userEditedPullSelection = false
            _uiState.update { prev ->
                val next = if (logId in prev.selectedLogIds) prev.selectedLogIds - logId else prev.selectedLogIds + logId
                prev.copy(selectedLogIds = next, zoomRange = null)
            }
        }
        recomputeDerivedAndMaybeLoad()
    }

    fun loadRevisionLogs(revision: Int) {
        synchronized(stateLock) {
            _uiState.update { prev ->
                val ids = prev.logsByRevision.firstOrNull { it.first == revision }?.second.orEmpty().map { it.id }
                if (ids.isEmpty()) prev else prev.copy(selectedLogIds = prev.selectedLogIds + ids)
            }
        }
        recomputeDerivedAndMaybeLoad()
    }

    fun selectAllLogs() {
        synchronized(stateLock) {
            userEditedPullSelection = false
            _uiState.update { prev ->
                val allIds = prev.allCarLogs.map { it.id }.toSet() + prev.externalLogs.map { it.id }.toSet()
                prev.copy(selectedLogIds = allIds, zoomRange = null)
            }
        }
        recomputeDerivedAndMaybeLoad()
    }

    fun clearAllLogs() {
        synchronized(stateLock) {
            _uiState.update { prev ->
                prev.copy(selectedLogIds = emptySet(), selectedPullIds = emptySet(), activePulls = emptyList(), zoomRange = null)
            }
        }
        recomputeDerivedAndMaybeLoad()
    }

    fun addExternalCsvFiles(files: List<File>) {
        if (files.isEmpty()) return
        synchronized(stateLock) {
            userEditedPullSelection = false
            val added = files.map { f -> ExternalLogSource("ext:${f.absolutePath}", f) }
            _uiState.update { prev ->
                val existingIds = prev.externalLogs.map { it.id }.toSet()
                val nextExternal = prev.externalLogs + added.filter { it.id !in existingIds }
                prev.copy(
                    externalLogs = nextExternal,
                    selectedLogIds = prev.selectedLogIds + added.map { it.id },
                    zoomRange = null
                )
            }
        }
        recomputeDerivedAndMaybeLoad()
    }

    fun removeExternalLog(id: String) {
        synchronized(stateLock) {
            _uiState.update { prev ->
                prev.copy(
                    externalLogs = prev.externalLogs.filterNot { it.id == id },
                    selectedLogIds = prev.selectedLogIds - id
                )
            }
        }
        recomputeDerivedAndMaybeLoad()
    }

    fun togglePull(pullId: String) {
        synchronized(stateLock) {
            userEditedPullSelection = true
            _uiState.update { prev ->
                val nextSelected = if (pullId in prev.selectedPullIds) prev.selectedPullIds - pullId else prev.selectedPullIds + pullId
                val nextMode = if (prev.plotMode == PlotMode.AGGREGATE_SETS) PlotMode.WOT_PULLS else prev.plotMode
                prev.copy(
                    selectedPullIds = nextSelected,
                    activePulls = prev.filteredPulls.filter { it.pullId in nextSelected },
                    plotMode = nextMode,
                    zoomRange = null
                )
            }
        }
        recomputeDerivedAndMaybeLoad()
    }

    fun selectBestPullPerLog() {
        synchronized(stateLock) {
            userEditedPullSelection = true
            _uiState.update { prev ->
                val bestIds = prev.filteredPulls.groupBy { it.logId }.values.mapNotNull { grp ->
                    grp.sortedWith(
                        compareByDescending<PlotterWotPull> { it.quality == PullQuality.GOOD }
                            .thenByDescending { it.rpmEnd - it.rpmStart }
                    ).firstOrNull()?.pullId
                }.toSet()
                prev.copy(
                    selectedPullIds = bestIds,
                    activePulls = prev.filteredPulls.filter { it.pullId in bestIds },
                    zoomRange = null
                )
            }
        }
    }

    fun clearSelectedPulls() {
        synchronized(stateLock) {
            userEditedPullSelection = true
            _uiState.update { it.copy(selectedPullIds = emptySet(), activePulls = emptyList()) }
        }
    }

    // ── Dyno Setup, Units, Pull Filters & ET Ranges ───────────────────────

    fun updateDynoProfile(profile: VehicleDynoProfile) {
        synchronized(stateLock) {
            _uiState.update { it.copy(dynoProfile = profile) }
        }
        recomputeDerivedAndMaybeLoad()
    }

    fun updateUnits(units: PlotterUnits) {
        synchronized(stateLock) {
            _uiState.update { it.copy(units = units) }
        }
        recomputeDerivedAndMaybeLoad()
    }

    fun updatePullFilter(filter: PullFilterConfig) {
        synchronized(stateLock) {
            _uiState.update { it.copy(pullFilter = filter, zoomRange = null) }
        }
        recomputeDerivedAndMaybeLoad()
    }

    fun addEtRange(spec: EtRangeSpec) {
        synchronized(stateLock) {
            _uiState.update { prev ->
                if (prev.etRanges.any { it.id == spec.id }) prev
                else prev.copy(etRanges = prev.etRanges + spec)
            }
        }
        recomputeDerivedAndMaybeLoad()
    }

    fun removeEtRange(id: String) {
        synchronized(stateLock) {
            _uiState.update { prev ->
                prev.copy(etRanges = prev.etRanges.filterNot { it.id == id })
            }
        }
        recomputeDerivedAndMaybeLoad()
    }

    // ── Aggregate Sets (Cohorts) ──────────────────────────────────────────

    fun setShowStdBands(show: Boolean) {
        _uiState.update { it.copy(showStdBands = show) }
    }

    fun setShowIndividualPullsInSets(show: Boolean) {
        _uiState.update { it.copy(showIndividualPullsInSets = show) }
    }

    fun addCohort() {
        synchronized(stateLock) {
            _uiState.update { prev ->
                if (prev.cohorts.size >= 6) prev
                else {
                    val nextIdx = prev.cohorts.size
                    val letter = ('A' + nextIdx).toString()
                    prev.copy(
                        cohorts = prev.cohorts + LogCohortDefinition(
                            id = "set-${System.nanoTime()}",
                            name = "Set $letter",
                            colorIndex = nextIdx
                        )
                    )
                }
            }
        }
        recomputeDerivedAndMaybeLoad()
    }

    fun updateCohort(updated: LogCohortDefinition) {
        synchronized(stateLock) {
            _uiState.update { prev ->
                prev.copy(
                    cohorts = prev.cohorts.map { if (it.id == updated.id) updated else it },
                    zoomRange = null
                )
            }
        }
        recomputeDerivedAndMaybeLoad()
    }

    fun removeCohort(id: String) {
        synchronized(stateLock) {
            _uiState.update { prev ->
                prev.copy(
                    cohorts = prev.cohorts.filterNot { it.id == id },
                    zoomRange = null
                )
            }
        }
        recomputeDerivedAndMaybeLoad()
    }

    fun addFolderToCohort(cohortId: String, folder: File) {
        if (!folder.isDirectory) return
        synchronized(stateLock) {
            _uiState.update { prev ->
                prev.copy(
                    cohorts = prev.cohorts.map { c ->
                        if (c.id == cohortId && c.folders.none { it.absolutePath == folder.absolutePath }) {
                            c.copy(folders = c.folders + folder)
                        } else c
                    }
                )
            }
        }
        recomputeDerivedAndMaybeLoad()
    }

    fun addFilesToCohort(cohortId: String, files: List<File>) {
        if (files.isEmpty()) return
        synchronized(stateLock) {
            _uiState.update { prev ->
                prev.copy(
                    cohorts = prev.cohorts.map { c ->
                        if (c.id == cohortId) {
                            val existing = c.files.map { it.absolutePath }.toSet()
                            c.copy(files = c.files + files.filter { it.absolutePath !in existing })
                        } else c
                    }
                )
            }
        }
        recomputeDerivedAndMaybeLoad()
    }

    // ── Multi-Pane Channel Config & Pickers ───────────────────────────────

    fun openOrToggleAxisPicker(paneIdx: Int, useRightAxis: Boolean) {
        _uiState.update { prev ->
            val target = paneIdx to useRightAxis
            prev.copy(
                setupDrawerOpen = false,
                activePicker = if (prev.activePicker == target) null else target
            )
        }
    }

    fun dismissAxisPicker() {
        _uiState.update { it.copy(activePicker = null) }
    }

    fun addPane() {
        synchronized(stateLock) {
            val current = _uiState.value
            if (current.paneConfigs.size >= 4) return
            val newPaneId = nextPaneId++
            val newIdx = current.paneConfigs.size
            _uiState.update { prev ->
                if (prev.paneConfigs.size >= 4) prev
                else prev.copy(
                    paneConfigs = prev.paneConfigs + PlotPaneConfig(paneId = newPaneId),
                    userCustomizedPanes = true,
                    activePicker = newIdx to false
                )
            }
        }
    }

    fun removePane(idx: Int) {
        synchronized(stateLock) {
            _uiState.update { prev ->
                if (prev.paneConfigs.size <= 1 || idx !in prev.paneConfigs.indices) prev
                else {
                    val nextPanes = prev.paneConfigs.filterIndexed { i, _ -> i != idx }
                    val pk = prev.activePicker
                    val nextPicker = if (pk != null && (pk.first == idx || pk.first !in nextPanes.indices)) null else pk
                    prev.copy(
                        paneConfigs = nextPanes,
                        userCustomizedPanes = true,
                        activePicker = nextPicker
                    )
                }
            }
        }
    }

    fun toggleChannelsOnAxis(paneIdx: Int, useRightAxis: Boolean, channelIds: List<String>, force: Boolean?) {
        if (channelIds.isEmpty()) return
        synchronized(stateLock) {
            _uiState.update { prev ->
                val base = if (prev.paneConfigs.isEmpty()) listOf(PlotPaneConfig(0)) else prev.paneConfigs
                if (paneIdx !in base.indices) prev
                else {
                    val nextPanes = base.mapIndexed { idx, p ->
                        if (idx != paneIdx) p
                        else {
                            val cur = if (useRightAxis) p.rightChannelIds else p.leftChannelIds
                            val allPresent = channelIds.all { it in cur }
                            val shouldAdd = force ?: !allPresent
                            val next = if (shouldAdd) {
                                (cur + channelIds).distinct()
                            } else {
                                val rm = channelIds.toSet()
                                cur.filterNot { it in rm }
                            }
                            if (useRightAxis) p.copy(rightChannelIds = next) else p.copy(leftChannelIds = next)
                        }
                    }
                    prev.copy(paneConfigs = nextPanes, userCustomizedPanes = true)
                }
            }
        }
    }

    fun handleSearchToggle(desc: PlotParameterDescriptor, target: ChannelTargetAxis) {
        val current = _uiState.value
        val existing = LogChannelCatalog.locateChannel(desc.id, current.paneConfigs)
        if (existing != null) {
            toggleChannelsOnAxis(existing.first, existing.second, listOf(desc.id), force = false)
            return
        }
        when (target) {
            ChannelTargetAxis.NewPane -> {
                synchronized(stateLock) {
                    val cur = _uiState.value
                    if (cur.paneConfigs.size < 4) {
                        val paneId = nextPaneId++
                        _uiState.update { prev ->
                            if (prev.paneConfigs.size >= 4) prev
                            else prev.copy(
                                paneConfigs = prev.paneConfigs + PlotPaneConfig(paneId = paneId, leftChannelIds = listOf(desc.id)),
                                userCustomizedPanes = true
                            )
                        }
                    }
                }
            }
            is ChannelTargetAxis.PaneAxis -> {
                toggleChannelsOnAxis(target.paneIndex, target.useRightAxis, listOf(desc.id), force = true)
            }
            ChannelTargetAxis.Auto -> {
                val auto = LogChannelCatalog.autoTargetAxis(desc, current.paneConfigs, current.catalogById)
                handleSearchToggle(desc, auto)
            }
        }
    }

    // ── Exports ───────────────────────────────────────────────────────────

    fun exportSummaryCsv(dest: File) {
        val snap = _uiState.value
        viewModelScope.launch {
            val err = withContext(session.dispatchers.io) {
                runCatching {
                    val csvText = if (snap.plotMode == PlotMode.AGGREGATE_SETS) {
                        AggregateSetAnalyzer.formatAggregateCsv(snap.nonEmptyCohortResults, snap.etRanges, snap.units)
                    } else {
                        VirtualDynoCalculator.formatPullsSummaryCsv(snap.activePulls, snap.units, snap.etRanges)
                    }
                    dest.writeText(csvText, Charsets.UTF_8)
                }.exceptionOrNull()?.message
            }
            _uiState.update {
                it.copy(statusNotice = err?.let { msg -> "Export failed: $msg" } ?: "Saved summary CSV to ${dest.name}")
            }
        }
    }

    fun exportChartPng(
        dest: File,
        panes: List<PlotPaneSpec>,
        effectiveXLabel: String,
        xUnit: String
    ) {
        val snap = _uiState.value
        val carName = snap.car?.name ?: "MxT"
        viewModelScope.launch {
            val title = "$carName — ${if (snap.plotMode == PlotMode.AGGREGATE_SETS) "Aggregate Comparison" else snap.activeViewPreset.label}"
            val subtitle = if (snap.plotMode == PlotMode.AGGREGATE_SETS) {
                snap.nonEmptyCohortResults.joinToString("  |  ") { c ->
                    val p = if (snap.units == PlotterUnits.IMPERIAL) {
                        "${fmt1(c.peakWhp?.mean ?: 0.0)} WHP"
                    } else {
                        "${fmt1((c.peakWhp?.mean ?: 0.0) * VehicleDynoProfile.HP_TO_KW)} WkW"
                    }
                    "${c.name} (n=${c.pullCount}): $p (${snap.dynoProfile.correctionStandard.label})"
                }
            } else {
                snap.activePulls.joinToString("  |  ") { p ->
                    val pwr = if (snap.units == PlotterUnits.IMPERIAL) {
                        "${fmt1(p.dyno.peakWhp)} WHP"
                    } else {
                        "${fmt1(p.dyno.peakWhp * VehicleDynoProfile.HP_TO_KW)} WkW"
                    }
                    "${p.shortLabel}: $pwr"
                }
            }
            val err = withContext(session.dispatchers.io) {
                runCatching {
                    exportPlotterPng(dest, title, subtitle, panes, effectiveXLabel, xUnit, snap.zoomRange)
                }.exceptionOrNull()?.message
            }
            _uiState.update {
                it.copy(statusNotice = err?.let { msg -> "PNG export failed: $msg" } ?: "Saved chart image to ${dest.name}")
            }
        }
    }

    override fun close() {
        logLoadJob?.cancel()
        cohortLoadJob?.cancel()
        viewModelScope.cancel()
    }

    // ── Internal Reactive Projection & Async Loaders ──────────────────────

    private fun refreshFromRepository() {
        val hasCar = synchronized(stateLock) {
            val car = boundCar ?: return@synchronized false
            val (logsByRev, allLogs, otherCars) = readRepositorySnapshot(car)
            val availRevs = logsByRev.map { it.first }
            val defaults = computeDefaultLogIds(car, boundInitialLogId, logsByRev, allLogs)
            _uiState.update { prev ->
                val nextSelected = when {
                    boundInitialLogId != null && allLogs.any { it.id == boundInitialLogId } ->
                        prev.selectedLogIds + boundInitialLogId!!
                    prev.selectedLogIds.isEmpty() && defaults.isNotEmpty() -> defaults
                    else -> prev.selectedLogIds
                }
                prev.copy(
                    otherCars = otherCars,
                    logsByRevision = logsByRev,
                    availableRevisions = availRevs,
                    allCarLogs = allLogs,
                    selectedLogIds = nextSelected
                )
            }
            true
        }
        if (hasCar) {
            recomputeDerivedAndMaybeLoad()
        }
    }

    private fun recomputeDerivedAndMaybeLoad() {
        var logLoadRequest: Pair<Long, Triple<List<StoredLog>, List<ExternalLogSource>, Boolean>>? = null
        var cohortLoadRequest: Pair<Long, Triple<Car, List<LogCohortDefinition>, List<Car>>>? = null

        synchronized(stateLock) {
            val car = boundCar ?: return
            val cur = _uiState.value

            // 1. Check whether selected logs need async re-loading
            val selectedStored = cur.allCarLogs.filter { it.id in cur.selectedLogIds }
            val selectedExternal = cur.externalLogs.filter { it.id in cur.selectedLogIds }
            val logKey = LogLoadKey(
                storedKeys = selectedStored.map { "${it.id}:${it.sha256}" },
                externalPaths = selectedExternal.map { it.file.absolutePath },
                hack5120 = car.hack5120
            )
            val launchLogs = logKey != lastLogLoadKey
            if (launchLogs) {
                lastLogLoadKey = logKey
                val seq = ++logLoadSeq
                logLoadRequest = seq to Triple(selectedStored, selectedExternal, car.hack5120)
            }

            // 2. Check whether Aggregate Sets cohorts need async re-loading
            val repoTick = session.plotter.changes.value
            val cohortKey = CohortLoadKey(
                carId = car.id,
                hack5120 = car.hack5120,
                members = cur.cohorts.map { c ->
                    Triple(c.id, c.revisions to c.otherCarIds, c.folders.map { it.absolutePath } to c.files.map { it.absolutePath })
                },
                repoChangeTick = repoTick
            )
            val launchCohorts = cur.plotMode == PlotMode.AGGREGATE_SETS && cohortKey != lastCohortLoadKey
            if (launchCohorts) {
                lastCohortLoadKey = cohortKey
                val seq = ++cohortLoadSeq
                cohortLoadRequest = seq to Triple(car, cur.cohorts, session.plotter.allCars())
            }

            // 3. Recompute derived dyno pulls, cohorts, channel catalog, and paneConfigs synchronously
            val userEditedPulls = userEditedPullSelection
            _uiState.update { prev ->
                val baseFilter = prev.pullFilter.copy(gearFilter = null, goodPullsOnly = false)
                val allDetected = prev.loadedTables.flatMap { table ->
                    VirtualDynoCalculator.segmentAndAnalyzePulls(table, prev.dynoProfile, baseFilter, prev.etRanges)
                }
                val filtered = allDetected.filter { p ->
                    (prev.pullFilter.gearFilter == null || p.gear == prev.pullFilter.gearFilter) &&
                        (!prev.pullFilter.goodPullsOnly || p.quality == PullQuality.GOOD)
                }
                val validPullIds = filtered.map { it.pullId }.toSet()
                val keptPulls = prev.selectedPullIds.filter { it in validPullIds }.toSet()
                val nextSelectedPulls = if (keptPulls.isEmpty() && filtered.isNotEmpty() && !userEditedPulls) {
                    val best = filtered.sortedWith(
                        compareByDescending<PlotterWotPull> { it.quality == PullQuality.GOOD }
                            .thenByDescending { it.revision ?: Int.MIN_VALUE }
                            .thenByDescending { it.rpmEnd - it.rpmStart }
                    ).firstOrNull()
                    if (best != null) setOf(best.pullId) else emptySet()
                } else keptPulls

                val activePulls = filtered.filter { it.pullId in nextSelectedPulls }

                val cohortResults = prev.cohorts.map { cohort ->
                    val tables = prev.cohortTablesById[cohort.id].orEmpty()
                    AggregateSetAnalyzer.aggregateCohort(
                        cohortId = cohort.id,
                        name = cohort.name,
                        colorIndex = cohort.colorIndex,
                        tables = tables,
                        profile = cohort.profileOverride ?: prev.dynoProfile,
                        filter = prev.pullFilter,
                        etRanges = prev.etRanges
                    )
                }
                val nonEmptyCohorts = cohortResults.filter { it.pullCount > 0 }
                val cohortDeltas = if (nonEmptyCohorts.size < 2) emptyList()
                else {
                    val base = nonEmptyCohorts.first()
                    nonEmptyCohorts.drop(1).map { comp ->
                        AggregateSetAnalyzer.compareCohorts(base, comp, prev.etRanges)
                    }
                }

                val effectiveTables = if (prev.plotMode == PlotMode.AGGREGATE_SETS) prev.allCohortTables else prev.loadedTables
                val catalog = LogChannelCatalog.buildCatalog(
                    tables = effectiveTables,
                    units = prev.units,
                    includeDyno = prev.plotMode != PlotMode.FULL_LOG
                )
                val catalogById = catalog.associateBy { it.id }

                val nextPanes = adaptPaneConfigs(prev, effectiveTables)
                val pk = prev.activePicker
                val nextPicker = if (pk != null && pk.first !in nextPanes.indices) null else pk

                prev.copy(
                    isLoadingLogs = if (launchLogs) true else prev.isLoadingLogs,
                    isLoadingCohorts = if (launchCohorts) true else prev.isLoadingCohorts,
                    allDetectedPulls = allDetected,
                    filteredPulls = filtered,
                    selectedPullIds = nextSelectedPulls,
                    activePulls = activePulls,
                    cohortResults = cohortResults,
                    nonEmptyCohortResults = nonEmptyCohorts,
                    cohortDeltas = cohortDeltas,
                    parameterCatalog = catalog,
                    catalogById = catalogById,
                    paneConfigs = nextPanes,
                    activePicker = nextPicker
                )
            }
        }

        logLoadRequest?.let { (seq, payload) ->
            val (stored, external, hack5120) = payload
            logLoadJob?.cancel()
            logLoadJob = viewModelScope.launch {
                val tables = withContext(session.dispatchers.io) {
                    val out = mutableListOf<LogTable>()
                    for (log in stored) {
                        val revNum = log.revision.takeIf { it >= 0 }
                        val label = if (revNum != null) "R$revNum · ${log.name}" else log.name
                        session.plotter.loadLogTable(log.file, log.id, label, revNum, hack5120)?.let { out += it }
                    }
                    for (ext in external) {
                        session.plotter.loadLogTable(ext.file, ext.id, ext.file.name, null, hack5120)?.let { out += it }
                    }
                    out
                }
                val stillCurrent = synchronized(stateLock) {
                    if (seq != logLoadSeq) false
                    else {
                        _uiState.update {
                            it.copy(
                                loadedTables = tables,
                                tablesById = tables.associateBy { t -> t.id },
                                isLoadingLogs = false
                            )
                        }
                        true
                    }
                }
                if (stillCurrent) recomputeDerivedAndMaybeLoad()
            }
        }

        cohortLoadRequest?.let { (seq, payload) ->
            val (car, cohorts, allCustomerCars) = payload
            cohortLoadJob?.cancel()
            cohortLoadJob = viewModelScope.launch {
                val loaded = try {
                    withContext(session.dispatchers.io) {
                        val result = LinkedHashMap<String, List<LogTable>>()
                        val parseCache = HashMap<String, LogTable?>()

                        fun loadCached(file: File, id: String, label: String, rev: Int?, hack: Boolean): LogTable? {
                            val key = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath) + "|$hack"
                            val cached = parseCache.getOrPut(key) {
                                session.plotter.loadLogTable(file, id, label, rev, hack)
                            }
                            return cached?.copy(id = id, label = label, revision = rev)
                        }

                        for (cohort in cohorts) {
                            val memberFiles = LinkedHashMap<String, CohortLogFile>()
                            for (rev in cohort.revisions.sorted()) {
                                val revNum = rev.takeIf { it >= 0 }
                                for (log in session.plotter.listRevisionLogs(car.id, rev)) {
                                    val canon = runCatching { log.file.canonicalPath }.getOrDefault(log.file.absolutePath)
                                    val label = if (revNum != null) "R$revNum · ${log.name}" else log.name
                                    memberFiles.putIfAbsent(canon, CohortLogFile(log.id, log.file, label, revNum, car.hack5120))
                                }
                            }
                            for (otherId in cohort.otherCarIds) {
                                val otherCar = allCustomerCars.firstOrNull { it.id == otherId } ?: continue
                                session.plotter.listCarLogs(otherCar).forEach { (rev, logs) ->
                                    val revNum = rev.takeIf { it >= 0 }
                                    for (log in logs) {
                                        val canon = runCatching { log.file.canonicalPath }.getOrDefault(log.file.absolutePath)
                                        val label = if (revNum != null) "${otherCar.name} R$revNum · ${log.name}" else "${otherCar.name} · ${log.name}"
                                        memberFiles.putIfAbsent(canon, CohortLogFile("${otherCar.id}/${log.id}", log.file, label, revNum, otherCar.hack5120))
                                    }
                                }
                            }
                            for (folder in cohort.folders) {
                                for (f in session.plotter.scanLogFilesInFolder(folder)) {
                                    val canon = runCatching { f.canonicalPath }.getOrDefault(f.absolutePath)
                                    memberFiles.putIfAbsent(canon, CohortLogFile("folder:$canon", f, "${folder.name}/${f.name}", null, car.hack5120))
                                }
                            }
                            for (f in cohort.files) {
                                val canon = runCatching { f.canonicalPath }.getOrDefault(f.absolutePath)
                                memberFiles.putIfAbsent(canon, CohortLogFile("file:$canon", f, f.name, null, car.hack5120))
                            }

                            val list = memberFiles.values.toList()
                            val tables = mutableListOf<LogTable>()
                            list.forEachIndexed { i, entry ->
                                if (list.size > 10 && i % 5 == 0 && seq == cohortLoadSeq) {
                                    _uiState.update { it.copy(cohortLoadProgress = "Loading ${cohort.name}: ${i + 1}/${list.size} logs…") }
                                }
                                loadCached(entry.file, entry.id, entry.label, entry.revision, entry.hack5120)?.let { tables += it }
                            }
                            result[cohort.id] = tables
                        }
                        result
                    }
                } catch (e: CancellationException) {
                    throw e
                }
                val stillCurrent = synchronized(stateLock) {
                    if (seq != cohortLoadSeq) false
                    else {
                        val flattened = loaded.values.flatten()
                        _uiState.update {
                            it.copy(
                                cohortTablesById = loaded,
                                allCohortTables = flattened,
                                allCohortTablesById = flattened.associateBy { t -> t.id },
                                cohortLoadProgress = null,
                                isLoadingCohorts = false
                            )
                        }
                        true
                    }
                }
                if (stillCurrent) recomputeDerivedAndMaybeLoad()
            }
        }
    }

    private fun adaptPaneConfigs(
        prev: LogPlotterUiState,
        effectiveTables: List<LogTable>
    ): List<PlotPaneConfig> {
        if (prev.paneConfigs.isEmpty() || !prev.userCustomizedPanes) {
            if (effectiveTables.isEmpty()) return prev.paneConfigs
            val desiredPreset = if (prev.plotMode == PlotMode.FULL_LOG && prev.activeViewPreset == PlotterPreset.DYNO) {
                PlotterPreset.BOOST_SPOOL
            } else {
                prev.activeViewPreset
            }
            return LogChannelCatalog.presetPaneConfigs(
                preset = desiredPreset,
                tables = effectiveTables,
                units = prev.units,
                showCrank = prev.dynoProfile.showCrankEstimate,
                isAggregateSets = prev.plotMode == PlotMode.AGGREGATE_SETS
            )
        }
        val adapted = LogChannelCatalog.adaptPaneIdsForDisplaySettings(
            prev.paneConfigs,
            prev.units,
            prev.dynoProfile.showCrankEstimate
        )
        return if (prev.plotMode == PlotMode.FULL_LOG) {
            val dynoIds = LogChannelCatalog.virtualDynoDescriptors(PlotterUnits.IMPERIAL).map { it.id }.toSet() +
                LogChannelCatalog.virtualDynoDescriptors(PlotterUnits.METRIC).map { it.id }.toSet()
            val stripped = adapted.map { p ->
                p.copy(
                    leftChannelIds = p.leftChannelIds.filterNot { it in dynoIds },
                    rightChannelIds = p.rightChannelIds.filterNot { it in dynoIds }
                )
            }
            if (stripped.all { it.totalSelected == 0 } && effectiveTables.isNotEmpty()) {
                LogChannelCatalog.presetPaneConfigs(
                    PlotterPreset.BOOST_SPOOL,
                    effectiveTables,
                    prev.units,
                    prev.dynoProfile.showCrankEstimate
                )
            } else stripped
        } else adapted
    }

    private fun readRepositorySnapshot(car: Car): Triple<List<Pair<Int, List<StoredLog>>>, List<StoredLog>, List<Car>> {
        val allCustomerCars = session.plotter.allCars()
        val otherCars = allCustomerCars.filter { it.customerId == car.customerId && it.id != car.id }
        val logsByRevision = session.plotter.listCarLogs(car)
            .entries
            .filter { it.value.isNotEmpty() }
            .sortedByDescending { it.key }
            .map { it.key to it.value }
        val allCarLogs = logsByRevision.flatMap { it.second }
        return Triple(logsByRevision, allCarLogs, otherCars)
    }

    private fun computeDefaultLogIds(
        car: Car,
        initialLogId: String?,
        logsByRevision: List<Pair<Int, List<StoredLog>>>,
        allCarLogs: List<StoredLog>
    ): Set<String> = when {
        initialLogId != null && allCarLogs.any { it.id == initialLogId } -> setOf(initialLogId)
        else -> {
            val preferredRev = car.activeRevision
                ?: car.revisions.firstOrNull { it.onTheCar }?.number
            val orderedRevs = buildList {
                if (preferredRev != null) logsByRevision.firstOrNull { it.first == preferredRev }?.let { add(it) }
                logsByRevision.forEach { entry ->
                    if (entry.first != preferredRev) add(entry)
                }
            }
            orderedRevs.take(2).flatMap { it.second }.take(6).map { it.id }.toSet()
        }
    }

    private fun buildDefaultCohorts(availableRevisions: List<Int>): List<LogCohortDefinition> {
        val revsAsc = availableRevisions.sorted()
        val setARevs = if (revsAsc.size >= 2) revsAsc.take(revsAsc.size / 2).toSet() else revsAsc.toSet()
        val setBRevs = if (revsAsc.size >= 2) revsAsc.drop(revsAsc.size / 2).toSet() else emptySet()
        val setALabel = if (setARevs.size == 1) RevisionLogStore.revisionLabel(setARevs.first()) else "Set A"
        val setBLabel = if (setBRevs.size == 1) RevisionLogStore.revisionLabel(setBRevs.first()) else "Set B"
        return listOf(
            LogCohortDefinition("set-a", setALabel, colorIndex = 0, revisions = setARevs),
            LogCohortDefinition("set-b", setBLabel, colorIndex = 1, revisions = setBRevs)
        )
    }

    private fun fmt1(v: Double): String = if (v.isFinite()) String.format(Locale.ROOT, "%.1f", v) else "—"
}
