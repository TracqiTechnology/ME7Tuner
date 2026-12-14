package ui.screens.plotter

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import data.project.Car
import di.rememberLogPlotterViewModel
import domain.model.logplotter.*
import domain.model.optimizer.PullSegmenter.PullQuality
import ui.components.InteractiveMultiPaneChart
import ui.components.KnockRailSample
import ui.components.LocalFileChooser
import ui.components.PaneKeySpec
import ui.components.PlotBand
import ui.components.PlotPaneSpec
import ui.components.PlotTrace
import ui.components.tq.Kicker
import ui.components.tq.Plate
import ui.components.tq.PlateVariant
import ui.theme.TqColors
import ui.theme.TqFonts
import ui.theme.TqTheme
import java.util.Locale
import kotlin.math.abs

/**
 * Interactive multi-log plotter, Virtual Dyno, arbitrary ET calculator, and Aggregate Cohort
 * comparison workspace following the TracQi "Plotter: data on the left, channels on the panes" design:
 * - Collapsible 300dp left data panel (`Pulls | Sets | Full log`)
 * - Single-row 44dp top command bar (underline view tabs, command-bar search autosuggest +
 *   `Auto, by unit` pane/axis matrix, dyno readout setup pill, and `EXPORT` menu)
 * - Compact chamfered Summary Plate (6-column single-pull KPI + Times plate, multi-pull overlay
 *   table, or Aggregate Sets cohort comparison table with Welch p-values)
 * - Unified chamfered multi-pane chart plate with live-cursor channel keys directly on the panes,
 *   20dp top Knock impulse rail, anchored two-column categorized channel picker with sparklines
 *   and collapsible cylinder families, and footer X-axis selector
 * - Right-side 380dp chamfered Dyno Setup slide-over drawer
 */
@Composable
fun LogPlotterScreen(
    car: Car,
    initialLogId: String? = null,
) {
    val tq = TqTheme.colors
    val fileChooser = LocalFileChooser.current
    val vm = rememberLogPlotterViewModel()
    vm.bindCar(car, initialLogId)
    val state by vm.uiState.collectAsState()

    // Entity colors ordered for maximum contrast on dark & light backgrounds (Amber, Blue, Lime, Violet, Mint, Pink)
    val entityPalette = remember(tq) {
        listOf(tq.amber, tq.blue, tq.lime, tq.chart[5], tq.mint, tq.chart[6])
    }
    val channelPalette = remember(tq) {
        listOf(tq.amber, tq.blue, tq.mint, tq.lime, tq.chart[5], tq.chart[6], tq.chart[7], tq.chart[8])
    }

    val plotMode = state.plotMode
    val units = state.units
    val dynoProfile = state.dynoProfile
    val pullFilter = state.pullFilter
    val etRanges = state.etRanges
    val paneConfigs = state.paneConfigs
    val activePulls = state.activePulls
    val filteredPulls = state.filteredPulls
    val loadedTables = state.loadedTables
    val tablesById = state.tablesById
    val nonEmptyCohortResults = state.nonEmptyCohortResults
    val allCohortTables = state.allCohortTables
    val allCohortTablesById = state.allCohortTablesById
    val effectiveTables = state.effectiveTables
    val parameterCatalog = state.parameterCatalog
    val catalogById = state.catalogById

    // Lazy cached waveform sparkline provider for the two-column channel picker
    val sparklinePull = remember(plotMode, activePulls, filteredPulls, nonEmptyCohortResults) {
        when (plotMode) {
            PlotMode.WOT_PULLS -> activePulls.firstOrNull() ?: filteredPulls.firstOrNull()
            PlotMode.AGGREGATE_SETS -> nonEmptyCohortResults.firstOrNull()?.pulls?.firstOrNull()
            PlotMode.FULL_LOG -> null
        }
    }
    val sparklineTable = remember(plotMode, sparklinePull, tablesById, allCohortTablesById, loadedTables) {
        when (plotMode) {
            PlotMode.WOT_PULLS -> sparklinePull?.let { tablesById[it.logId] } ?: loadedTables.firstOrNull()
            PlotMode.AGGREGATE_SETS -> sparklinePull?.let { allCohortTablesById[it.logId] } ?: allCohortTables.firstOrNull()
            PlotMode.FULL_LOG -> loadedTables.firstOrNull()
        }
    }
    val sparklineCache = remember(sparklinePull?.pullId, sparklineTable?.id, units, dynoProfile.showCrankEstimate) {
        HashMap<String, FloatArray?>()
    }
    val sparklineProvider: (String) -> FloatArray? = remember(sparklineCache, sparklinePull, sparklineTable) {
        { channelId ->
            sparklineCache.getOrPut(channelId) {
                LogChannelCatalog.computeSparkline(channelId, sparklinePull, sparklineTable, sampleCount = 28)
            }
        }
    }

    // Single-pull dedicated Knock Rail impulse samples
    val knockRailSamples: List<KnockRailSample> = remember(plotMode, activePulls, tablesById, state.xAxisSelection, units) {
        if (plotMode != PlotMode.WOT_PULLS || activePulls.size != 1) return@remember emptyList()
        val pull = activePulls.first()
        val table = tablesById[pull.logId] ?: return@remember emptyList()
        val knockCh = table.channel(DerivedChannelIds.MAX_KNOCK_DEG) ?: return@remember emptyList()
        val xs = extractPullXValues(pull, table, state.xAxisSelection, units == PlotterUnits.IMPERIAL)
        val out = ArrayList<KnockRailSample>()
        for (k in pull.dyno.rowIndices.indices) {
            val v = knockCh.values.getOrNull(pull.dyno.rowIndices[k]) ?: Double.NaN
            val x = xs.getOrNull(k) ?: Double.NaN
            if (x.isFinite() && v.isFinite() && v >= 0.1) {
                out += KnockRailSample(x, v)
            }
        }
        out
    }

    // Build synchronized PlotPaneSpecs for the active mode
    val panes = remember(
        paneConfigs, plotMode, state.xAxisSelection, units, dynoProfile.showCrankEstimate,
        activePulls, loadedTables, tablesById,
        nonEmptyCohortResults, allCohortTablesById, state.showStdBands, state.showIndividualPullsInSets,
        catalogById, tq, entityPalette, channelPalette,
    ) {
        if (plotMode == PlotMode.AGGREGATE_SETS) {
            buildUnifiedAggregatePlotPanes(
                paneConfigs = paneConfigs,
                units = units,
                cohorts = nonEmptyCohortResults,
                tablesById = allCohortTablesById,
                catalogById = catalogById,
                showStdBands = state.showStdBands,
                showIndividualPulls = state.showIndividualPullsInSets,
                entityPalette = entityPalette,
                channelPalette = channelPalette,
                coral = tq.coral,
            )
        } else {
            buildUnifiedPlotPanes(
                paneConfigs = paneConfigs,
                plotMode = plotMode,
                xAxisSelection = state.xAxisSelection,
                units = units,
                pulls = activePulls,
                tables = loadedTables,
                tablesById = tablesById,
                catalogById = catalogById,
                entityPalette = entityPalette,
                channelPalette = channelPalette,
                coral = tq.coral,
            )
        }
    }

    val effectiveXAxisSelection = state.effectiveXAxisSelection
    val effectiveXLabel = effectiveXAxisSelection.chartAxisName
    val xUnit = when (effectiveXAxisSelection) {
        is PlotterXAxisSelection.Standard -> when (effectiveXAxisSelection.axis) {
            PlotterXAxis.RPM -> "rpm"
            PlotterXAxis.PULL_TIME, PlotterXAxis.TIME -> "s"
            PlotterXAxis.SPEED -> units.speedLabel
        }
        is PlotterXAxisSelection.Channel -> effectiveXAxisSelection.unit
    }

    Row(
        modifier = Modifier
            .fillMaxSize()
            .background(tq.bg)
            .testTag("log-plotter-screen"),
    ) {
        // ── Left Collapsible Data Panel (`300.dp` ↔ `44.dp`) ─────────────
        PlotterDataPanel(
            expanded = state.dataPanelOpen,
            onToggleExpanded = vm::toggleDataPanel,
            plotMode = plotMode,
            onSelectMode = vm::selectPlotMode,
            logsByRevision = state.logsByRevision,
            externalLogs = state.externalLogs,
            selectedLogIds = state.selectedLogIds,
            onToggleLog = vm::toggleLog,
            onLoadRevisionLogs = vm::loadRevisionLogs,
            onSelectAllLogs = vm::selectAllLogs,
            onClearAllLogs = vm::clearAllLogs,
            onAddExternalCsv = {
                val picked = fileChooser.openMultiple("Open CSV Log Files") { name ->
                    name.endsWith(".csv", ignoreCase = true) || name.endsWith(".log", ignoreCase = true)
                }
                vm.addExternalCsvFiles(picked)
            },
            onRemoveExternal = vm::removeExternalLog,
            allDetectedPulls = state.allDetectedPulls,
            filteredPulls = filteredPulls,
            selectedPullIds = state.selectedPullIds,
            pullFilter = pullFilter,
            onPullFilterChange = vm::updatePullFilter,
            units = units,
            showCrank = dynoProfile.showCrankEstimate,
            entityPalette = entityPalette,
            onTogglePull = vm::togglePull,
            onSelectBestPerLog = vm::selectBestPullPerLog,
            onClearPulls = vm::clearSelectedPulls,
            cohorts = state.cohorts,
            cohortResults = state.cohortResults,
            availableRevisions = state.availableRevisions,
            otherCars = state.otherCars,
            showStdBands = state.showStdBands,
            onShowStdBandsChange = vm::setShowStdBands,
            showIndividualPulls = state.showIndividualPullsInSets,
            onShowIndividualPullsChange = vm::setShowIndividualPullsInSets,
            onAddCohort = vm::addCohort,
            onUpdateCohort = vm::updateCohort,
            onRemoveCohort = vm::removeCohort,
            onPickFolderForCohort = { cohortId ->
                fileChooser.openDirectory("Select Log Folder")?.let { vm.addFolderToCohort(cohortId, it) }
            },
            onPickFilesForCohort = { cohortId ->
                val picked = fileChooser.openMultiple("Select CSV Logs for Set") { name ->
                    name.endsWith(".csv", ignoreCase = true) || name.endsWith(".log", ignoreCase = true)
                }
                vm.addFilesToCohort(cohortId, picked)
            },
        )

        // ── Main Workspace + Floating Dyno Setup Slide-Over ──────────────
        Box(modifier = Modifier.weight(1f).fillMaxHeight()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 20.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                // 1. Single-Row 44dp Top Command Bar
                Row(
                    modifier = Modifier.fillMaxWidth().height(44.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    // Underline View Tabs (Dyno | Boost | Fueling | Ignition)
                    Row(
                        modifier = Modifier.drawBehind {
                            drawLine(tq.line, Offset(0f, size.height - 0.5f), Offset(size.width, size.height - 0.5f), strokeWidth = 1f)
                        },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        listOf(
                            PlotterPreset.DYNO to "Dyno",
                            PlotterPreset.BOOST_SPOOL to "Boost",
                            PlotterPreset.FUELING_AFR to "Fueling",
                            PlotterPreset.IGNITION_KNOCK to "Ignition",
                        ).forEach { (p, label) ->
                            val selected = state.activeViewPreset == p
                            Row(
                                modifier = Modifier
                                    .height(44.dp)
                                    .drawBehind {
                                        if (selected) {
                                            val h = 2.dp.toPx()
                                            drawRect(tq.violet, topLeft = Offset(0f, size.height - h), size = androidx.compose.ui.geometry.Size(size.width, h))
                                        }
                                    }
                                    .clickable { vm.selectViewPreset(p) }
                                    .padding(horizontal = 12.dp)
                                    .testTag("plotter-preset-${p.name}"),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                Text(
                                    text = label,
                                    fontSize = 12.sp,
                                    fontFamily = TqFonts.Mono,
                                    fontWeight = FontWeight.SemiBold,
                                    color = if (selected) tq.text else tq.text2,
                                    maxLines = 1,
                                )
                                if (selected && state.userCustomizedPanes) {
                                    Text("•", fontSize = 12.sp, fontFamily = TqFonts.Mono, fontWeight = FontWeight.Bold, color = tq.amber)
                                }
                            }
                        }
                    }

                    if (state.userCustomizedPanes) {
                        AmberLink(
                            label = "Reset",
                            testTag = "plotter-reset-view",
                            tq = tq,
                            onClick = vm::resetCustomPanes,
                        )
                    }

                    // Pill Channel Search + Split Autosuggest / `Add to` Unit Matrix
                    CommandBarChannelSearch(
                        catalog = parameterCatalog,
                        catalogById = catalogById,
                        paneConfigs = paneConfigs,
                        onToggleFromSearch = vm::handleSearchToggle,
                        onOpened = vm::dismissAxisPicker,
                        modifier = Modifier.weight(1f),
                    )

                    // Dyno Readout Pill Trigger -> opens right-side 380dp Dyno Setup Drawer
                    Row(
                        modifier = Modifier
                            .height(38.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .background(if (state.setupDrawerOpen) tq.violetFill else Color.Transparent)
                            .border(
                                width = 1.dp,
                                color = if (state.setupDrawerOpen) tq.violet else tq.outlineBorder,
                                shape = RoundedCornerShape(999.dp),
                            )
                            .clickable(onClick = vm::toggleSetupDrawer)
                            .padding(start = 14.dp, end = 10.dp)
                            .testTag("plotter-setup-toggle"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = state.readoutPillText,
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.Medium,
                            color = tq.text,
                            maxLines = 1,
                        )
                        Icon(Icons.Default.ArrowDropDown, contentDescription = "Dyno setup", tint = tq.text2, modifier = Modifier.size(16.dp))
                    }

                    // EXPORT Pill Button + Dropdown (Summary CSV / Chart PNG)
                    val canExportCsv = if (plotMode == PlotMode.AGGREGATE_SETS) nonEmptyCohortResults.isNotEmpty() else activePulls.isNotEmpty()
                    val canExportPng = panes.any { pane -> pane.traces.any { it.points.isNotEmpty() } }
                    Box {
                        Box(
                            modifier = Modifier
                                .height(38.dp)
                                .clip(RoundedCornerShape(999.dp))
                                .border(1.dp, tq.outlineBorder, RoundedCornerShape(999.dp))
                                .clickable { vm.setExportMenuOpen(true) }
                                .padding(horizontal = 16.dp)
                                .testTag("plotter-export-menu"),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                text = "EXPORT",
                                fontSize = 12.sp,
                                fontFamily = TqFonts.Mono,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 1.3.sp,
                                color = tq.text,
                            )
                        }
                        DropdownMenu(expanded = state.exportMenuOpen, onDismissRequest = { vm.setExportMenuOpen(false) }) {
                            DropdownMenuItem(
                                text = { Text("Export summary CSV", fontSize = 12.5.sp) },
                                enabled = canExportCsv,
                                modifier = Modifier.testTag("plotter-export-csv"),
                                onClick = {
                                    vm.setExportMenuOpen(false)
                                    val defaultName = if (plotMode == PlotMode.AGGREGATE_SETS) {
                                        "${car.name.replace(Regex("[^A-Za-z0-9_-]"), "_")}_cohort_comparison.csv"
                                    } else {
                                        "${car.name.replace(Regex("[^A-Za-z0-9_-]"), "_")}_dyno_pulls.csv"
                                    }
                                    fileChooser.save("Export Summary CSV", defaultName)?.let(vm::exportSummaryCsv)
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("Export chart PNG", fontSize = 12.5.sp) },
                                enabled = canExportPng,
                                modifier = Modifier.testTag("plotter-export-png"),
                                onClick = {
                                    vm.setExportMenuOpen(false)
                                    val presetSlug = state.activeViewPreset.name.lowercase(Locale.ROOT)
                                    fileChooser.save(
                                        "Export Plot PNG",
                                        "${car.name.replace(Regex("[^A-Za-z0-9_-]"), "_")}_$presetSlug.png"
                                    )?.let { dest ->
                                        vm.exportChartPng(dest, panes, effectiveXLabel, xUnit)
                                    }
                                },
                            )
                        }
                    }
                }

                // Optional status toast (e.g. export saved)
                state.statusNotice?.let { msg ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(tq.plate1)
                            .border(1.dp, tq.line, RoundedCornerShape(8.dp))
                            .padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(msg, fontSize = 11.5.sp, fontFamily = TqFonts.Mono, color = tq.text2, modifier = Modifier.weight(1f))
                        IconButton(onClick = vm::dismissStatusNotice, modifier = Modifier.size(18.dp)) {
                            Icon(Icons.Default.Close, contentDescription = "Dismiss", tint = tq.text3, modifier = Modifier.size(14.dp))
                        }
                    }
                }

                // 2. Compact Chamfered Summary Plate (Single Pull KPIs / Multi-Pull Table / Aggregate Sets Table)
                if (state.isLoadingLogs || state.isLoadingCohorts) {
                    Plate(contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp), modifier = Modifier.fillMaxWidth()) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp, color = tq.amber)
                            Text(state.cohortLoadProgress ?: "Parsing log channels and computing dyno curves…", fontSize = 12.sp, color = tq.text2)
                        }
                    }
                } else if (plotMode == PlotMode.AGGREGATE_SETS) {
                    if (nonEmptyCohortResults.isNotEmpty()) {
                        AggregateComparisonPlate(
                            cohorts = nonEmptyCohortResults,
                            deltas = state.cohortDeltas,
                            etRanges = etRanges,
                            profile = dynoProfile,
                            units = units,
                            entityPalette = entityPalette,
                            tq = tq,
                        )
                    } else {
                        Plate(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp), modifier = Modifier.fillMaxWidth()) {
                            Text(
                                text = "Assign revisions, folders of CSV logs, or cars to your sets on the left to compare mean power, torque, and times.",
                                fontSize = 12.5.sp,
                                color = tq.text2,
                            )
                        }
                    }
                } else if (plotMode == PlotMode.WOT_PULLS && activePulls.size == 1) {
                    val singlePull = activePulls.first()
                    val singleTable = tablesById[singlePull.logId]
                    val knockCylCount = remember(singlePull, singleTable) {
                        countKnockingCylinders(singlePull, singleTable)
                    }
                    SinglePullSummaryPlate(
                        pull = singlePull,
                        knockCylCount = knockCylCount,
                        profile = dynoProfile,
                        etRanges = etRanges,
                        units = units,
                        channelPalette = channelPalette,
                        tq = tq,
                    )
                } else if (plotMode == PlotMode.WOT_PULLS && activePulls.size >= 2) {
                    MultiPullComparisonPlate(
                        pulls = activePulls,
                        etRanges = etRanges,
                        showCrank = dynoProfile.showCrankEstimate,
                        units = units,
                        entityPalette = entityPalette,
                        tq = tq,
                    )
                }

                // 3. Unified Chamfered Multi-Pane Chart Plate ("channels on the panes")
                val emptyText = when {
                    plotMode == PlotMode.AGGREGATE_SETS -> "No sets with pulls yet. Assign sources to a set on the left."
                    plotMode == PlotMode.FULL_LOG -> "Nothing plotted. Check a log on the left."
                    else -> "Nothing plotted. Check a pull on the left."
                }
                InteractiveMultiPaneChart(
                    panes = panes,
                    xAxisLabel = effectiveXLabel,
                    xUnit = xUnit,
                    zoomRange = state.zoomRange,
                    onZoomChange = vm::setZoomRange,
                    knockRailSamples = knockRailSamples,
                    showEmptyPanes = effectiveTables.isNotEmpty() && (plotMode != PlotMode.WOT_PULLS || activePulls.isNotEmpty()),
                    canAddPane = paneConfigs.size < 4,
                    onAddPane = vm::addPane,
                    canRemovePane = paneConfigs.size > 1,
                    onRemovePane = vm::removePane,
                    onOpenAxisPicker = vm::openOrToggleAxisPicker,
                    onRemoveAxisChannels = { paneIdx, right, ids ->
                        vm.toggleChannelsOnAxis(paneIdx, right, ids, force = false)
                    },
                    xAxisFooterControl = {
                        FooterXAxisSpinner(
                            catalog = parameterCatalog,
                            selection = effectiveXAxisSelection,
                            lockedForSets = plotMode == PlotMode.AGGREGATE_SETS,
                            allowPullTime = plotMode == PlotMode.WOT_PULLS,
                            onSelect = vm::selectXAxis,
                        )
                    },
                    emptyMessage = emptyText,
                    overlayContent = state.activePicker?.let { (pIdx, right) ->
                        {
                            PaneChannelPickerOverlay(
                                paneIndex = pIdx,
                                useRightAxis = right,
                                paneCount = paneConfigs.size,
                                paneConfigs = paneConfigs,
                                catalog = parameterCatalog,
                                sparklineProvider = sparklineProvider,
                                onToggleChannels = vm::toggleChannelsOnAxis,
                                onDismiss = vm::dismissAxisPicker,
                            )
                        }
                    },
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                )
            }

            // 4. Floating Right-Side 380dp Chamfered Dyno Setup Slide-Over Drawer
            if (state.setupDrawerOpen) {
                DynoSetupDrawer(
                    profile = dynoProfile,
                    onProfileChange = vm::updateDynoProfile,
                    units = units,
                    onUnitsChange = vm::updateUnits,
                    etRanges = etRanges,
                    onAddEtRange = vm::addEtRange,
                    onRemoveEtRange = vm::removeEtRange,
                    pullFilter = pullFilter,
                    onPullFilterChange = vm::updatePullFilter,
                    onDismiss = vm::dismissSetupDrawer,
                )
            }
        }
    }
}

// ─────────────────────────────────────────────────────────────────────────────
// Compact Chamfered Summary Plates (PlotterPulls.dc.html & PlotterSets.dc.html)
// ─────────────────────────────────────────────────────────────────────────────

@Composable
private fun SinglePullSummaryPlate(
    pull: PlotterWotPull,
    knockCylCount: Int,
    profile: VehicleDynoProfile,
    etRanges: List<EtRangeSpec>,
    units: PlotterUnits,
    channelPalette: List<Color>,
    tq: TqColors,
) {
    val isImp = units == PlotterUnits.IMPERIAL
    val showCrank = profile.showCrankEstimate
    val primaryPwrRaw = if (showCrank) pull.dyno.peakCrankHp else pull.dyno.peakWhp
    val primaryPwr = if (isImp) primaryPwrRaw else primaryPwrRaw * VehicleDynoProfile.HP_TO_KW
    val primaryPwrUnit = if (showCrank) units.crankPowerLabel.lowercase(Locale.ROOT) else units.wheelPowerLabel.lowercase(Locale.ROOT)

    val primaryTq = if (isImp) {
        if (showCrank) pull.dyno.peakCrankTqLbFt else pull.dyno.peakWtqLbFt
    } else {
        if (showCrank) pull.dyno.peakCrankTqNm else pull.dyno.peakWtqNm
    }
    val primaryTqUnit = units.torqueLabel.lowercase(Locale.ROOT)

    val otherPwrRaw = if (showCrank) pull.dyno.peakWhp else pull.dyno.peakCrankHp
    val otherPwr = if (isImp) otherPwrRaw else otherPwrRaw * VehicleDynoProfile.HP_TO_KW
    val otherTitle = if (showCrank) "At the wheels" else "Crank est."
    val otherUnit = if (showCrank) units.wheelPowerLabel.lowercase(Locale.ROOT) else units.crankPowerLabel.lowercase(Locale.ROOT)

    val saeTag = when {
        profile.correctionStandard == DynoCorrectionStandard.UNCORRECTED -> null
        pull.dyno.correctionApplied -> "${profile.correctionStandard.label} ${fmt2(pull.dyno.correctionFactor)}×"
        else -> "${profile.correctionStandard.label} skipped"
    }
    val peakPsi = pull.metrics.peakBoostPsi
    val peakMbar = pull.metrics.peakBoostMbar
    val boostVal = when {
        isImp && peakPsi != null -> fmt1(peakPsi) to "psi"
        !isImp && peakMbar != null -> fmt0(peakMbar) to "mbar"
        else -> "—" to ""
    }
    val knockVal = pull.metrics.maxKnockRetardDeg
    val knockDisp = when {
        knockVal == null -> "—"
        knockVal < 0.05 -> "0.0°"
        else -> "${fmt1(knockVal)}°"
    }
    val knockSub = when {
        knockVal == null -> "No knock ch"
        knockVal < 0.05 -> "Clean"
        knockCylCount > 0 -> "$knockCylCount ${if (knockCylCount == 1) "cyl" else "cyls"}"
        else -> "Active"
    }
    val knockDotColor = when {
        knockVal == null -> null
        knockVal < 0.05 -> tq.lime
        knockVal < 3.0 -> tq.amber
        else -> tq.coral
    }
    val measuredEts = etRanges.mapNotNull { spec ->
        pull.metrics.customEtsSec[spec.id]?.let { spec to it }
    }

    Plate(
        variant = PlateVariant.Normal,
        contentPadding = PaddingValues(0.dp),
        modifier = Modifier.fillMaxWidth().testTag("plotter-kpi-strip"),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min),
            verticalAlignment = Alignment.Top,
        ) {
            // Col 1: Peak power
            KpiPlateCell(
                kicker = "Peak power",
                value = fmt1(primaryPwr),
                unit = primaryPwrUnit,
                sub = buildString {
                    append("@ ${fmtComma(pull.dyno.peakWhpRpm)} rpm")
                    if (saeTag != null) append(" · $saeTag")
                },
                swatchColor = channelPalette[0],
                swatchDashed = false,
                dotColor = null,
                showLeftBorder = false,
                tq = tq,
                modifier = Modifier.weight(1f).fillMaxHeight().testTag("plotter-kpi-power"),
            )
            // Col 2: Peak torque
            KpiPlateCell(
                kicker = "Peak torque",
                value = fmt1(primaryTq),
                unit = primaryTqUnit,
                sub = "@ ${fmtComma(pull.dyno.peakWtqRpm)} rpm",
                swatchColor = channelPalette[1],
                swatchDashed = true,
                dotColor = null,
                showLeftBorder = true,
                tq = tq,
                modifier = Modifier.weight(1f).fillMaxHeight(),
            )
            // Col 3: Crank est. / At the wheels
            KpiPlateCell(
                kicker = otherTitle,
                value = fmt0(otherPwr),
                unit = otherUnit,
                sub = buildString {
                    append("${fmt0(profile.drivetrainLossPct)}% loss")
                    pull.dyno.peakAirflowHp?.let { af ->
                        val afDisp = if (isImp) af else af * VehicleDynoProfile.HP_TO_KW
                        append(" · MAF ${fmt0(afDisp)}")
                    }
                },
                swatchColor = null,
                swatchDashed = false,
                dotColor = null,
                showLeftBorder = true,
                tq = tq,
                modifier = Modifier.weight(1f).fillMaxHeight(),
            )
            // Col 4: Peak boost
            KpiPlateCell(
                kicker = "Peak boost",
                value = boostVal.first,
                unit = boostVal.second,
                sub = "${ordinalGear(pull.gear)} gear",
                swatchColor = channelPalette[0],
                swatchDashed = false,
                dotColor = null,
                showLeftBorder = true,
                tq = tq,
                modifier = Modifier.weight(0.95f).fillMaxHeight(),
            )
            // Col 5: Knock retard
            KpiPlateCell(
                kicker = "Knock retard",
                value = knockDisp,
                unit = "",
                sub = knockSub,
                swatchColor = tq.coral,
                swatchDashed = false,
                dotColor = knockDotColor,
                showLeftBorder = true,
                tq = tq,
                modifier = Modifier.weight(0.95f).fillMaxHeight(),
            )
            // Col 6: Times (stacked custom ET readouts)
            Column(
                modifier = Modifier
                    .weight(1.45f)
                    .fillMaxHeight()
                    .drawBehind {
                        drawLine(tq.line, Offset(0f, 0f), Offset(0f, size.height), strokeWidth = 1f)
                    }
                    .padding(horizontal = 14.dp, vertical = 9.dp)
                    .testTag("plotter-et-results-bar"),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Kicker("Times")
                if (measuredEts.isEmpty()) {
                    Text("No ET window crossed", fontSize = 11.5.sp, color = tq.text3)
                } else {
                    measuredEts.forEach { (spec, sec) ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = spec.label.substringBefore(" ("),
                                fontSize = 11.5.sp,
                                fontFamily = TqFonts.Mono,
                                color = tq.text2,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = "${fmt2(sec)} s",
                                fontSize = 11.5.sp,
                                fontFamily = TqFonts.Mono,
                                fontWeight = FontWeight.SemiBold,
                                color = tq.text,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun KpiPlateCell(
    kicker: String,
    value: String,
    unit: String,
    sub: String,
    swatchColor: Color?,
    swatchDashed: Boolean,
    dotColor: Color?,
    showLeftBorder: Boolean,
    tq: TqColors,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .then(
                if (showLeftBorder) {
                    Modifier.drawBehind {
                        drawLine(tq.line, Offset(0f, 0f), Offset(0f, size.height), strokeWidth = 1f)
                    }
                } else Modifier
            )
            .padding(horizontal = 11.dp, vertical = 9.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            if (swatchColor != null) {
                Canvas(modifier = Modifier.width(12.dp).height(8.dp)) {
                    val y = size.height / 2f
                    drawLine(
                        color = swatchColor,
                        start = Offset(0f, y),
                        end = Offset(size.width, y),
                        strokeWidth = 2.dp.toPx(),
                        pathEffect = if (swatchDashed) PathEffect.dashPathEffect(floatArrayOf(5f, 3f)) else null,
                    )
                }
            }
            Text(
                text = kicker.uppercase(Locale.ROOT),
                fontSize = 9.5.sp,
                fontFamily = TqFonts.Mono,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.1.sp,
                color = tq.text3,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(
                text = value,
                fontFamily = TqFonts.Display,
                fontWeight = FontWeight.Bold,
                fontSize = 20.sp,
                lineHeight = 22.sp,
                color = tq.text,
                maxLines = 1,
            )
            if (unit.isNotBlank()) {
                Text(
                    text = unit,
                    fontFamily = TqFonts.Mono,
                    fontSize = 11.5.sp,
                    color = tq.text3,
                    maxLines = 1,
                    modifier = Modifier.padding(bottom = 1.dp),
                )
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (dotColor != null) {
                Box(Modifier.size(6.dp).clip(CircleShape).background(dotColor))
            }
            Text(
                text = sub,
                fontSize = 11.5.sp,
                color = tq.text2,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun MultiPullComparisonPlate(
    pulls: List<PlotterWotPull>,
    etRanges: List<EtRangeSpec>,
    showCrank: Boolean,
    units: PlotterUnits,
    entityPalette: List<Color>,
    tq: TqColors,
) {
    val isImp = units == PlotterUnits.IMPERIAL
    val base = pulls.first()
    val pwrUnit = if (showCrank) units.crankPowerLabel.lowercase(Locale.ROOT) else units.wheelPowerLabel.lowercase(Locale.ROOT)
    val tqUnit = units.torqueLabel.lowercase(Locale.ROOT)
    val boostUnit = if (isImp) "psi" else "mbar"
    val firstEtSpec = etRanges.firstOrNull { spec -> pulls.any { it.metrics.customEtsSec[spec.id] != null } }

    Plate(
        variant = PlateVariant.Normal,
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
        modifier = Modifier.fillMaxWidth().testTag("plotter-comparison-table"),
    ) {
        // Header
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TableHeaderCell("PULL (${pulls.size})", TextAlign.Start, tq, Modifier.weight(1.9f))
            TableHeaderCell("POWER $pwrUnit", TextAlign.End, tq, Modifier.weight(1.0f))
            TableHeaderCell("TORQUE $tqUnit", TextAlign.End, tq, Modifier.weight(1.0f))
            TableHeaderCell("Δ POWER", TextAlign.End, tq, Modifier.weight(0.95f))
            TableHeaderCell("BOOST $boostUnit", TextAlign.End, tq, Modifier.weight(0.85f))
            if (firstEtSpec != null) {
                TableHeaderCell("${firstEtSpec.label.substringBefore(" (")} s", TextAlign.End, tq, Modifier.weight(1.0f))
            }
            TableHeaderCell("KNOCK", TextAlign.End, tq, Modifier.weight(0.65f))
        }

        pulls.forEachIndexed { idx, p ->
            val col = entityPalette[idx % entityPalette.size]
            val pwrRaw = if (showCrank) p.dyno.peakCrankHp else p.dyno.peakWhp
            val baseRaw = if (showCrank) base.dyno.peakCrankHp else base.dyno.peakWhp
            val pwr = if (isImp) pwrRaw else pwrRaw * VehicleDynoProfile.HP_TO_KW
            val deltaPwr = if (idx == 0) null else (if (isImp) (pwrRaw - baseRaw) else (pwrRaw - baseRaw) * VehicleDynoProfile.HP_TO_KW)
            val tqVal = if (isImp) {
                if (showCrank) p.dyno.peakCrankTqLbFt else p.dyno.peakWtqLbFt
            } else {
                if (showCrank) p.dyno.peakCrankTqNm else p.dyno.peakWtqNm
            }
            val rowPeakPsi = p.metrics.peakBoostPsi
            val rowPeakMbar = p.metrics.peakBoostMbar
            val boostStr = when {
                isImp && rowPeakPsi != null -> fmt1(rowPeakPsi)
                !isImp && rowPeakMbar != null -> fmt0(rowPeakMbar)
                else -> "—"
            }
            val knockStr = p.metrics.maxKnockRetardDeg?.let { if (it < 0.05) "0.0°" else "${fmt1(it)}°" } ?: "—"

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .drawBehind { drawLine(tq.rowLine, Offset(0f, 0f), Offset(size.width, 0f), strokeWidth = 1f) }
                    .padding(horizontal = 6.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    modifier = Modifier.weight(1.9f),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(Modifier.size(9.dp).background(col))
                    Text(
                        text = "${p.revision?.let { "R$it · " } ?: ""}Pull ${p.pullNumber} · ${ordinalGear(p.gear)}",
                        fontSize = 12.sp,
                        fontFamily = TqFonts.Mono,
                        fontWeight = FontWeight.SemiBold,
                        color = tq.text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                TableMonoCell(fmt1(pwr), tq.text, TextAlign.End, Modifier.weight(1.0f))
                TableMonoCell(fmt1(tqVal), tq.text, TextAlign.End, Modifier.weight(1.0f))
                TableMonoCell(
                    text = if (deltaPwr == null) "Baseline" else "${if (deltaPwr >= 0) "+" else ""}${fmt1(deltaPwr)}",
                    color = when {
                        deltaPwr == null -> tq.text3
                        deltaPwr >= 0 -> tq.lime
                        else -> tq.coral
                    },
                    align = TextAlign.End,
                    modifier = Modifier.weight(0.95f),
                )
                TableMonoCell(boostStr, tq.text, TextAlign.End, Modifier.weight(0.85f))
                if (firstEtSpec != null) {
                    val v = p.metrics.customEtsSec[firstEtSpec.id]
                    TableMonoCell(v?.let { fmt2(it) } ?: "—", tq.text, TextAlign.End, Modifier.weight(1.0f))
                }
                TableMonoCell(
                    text = knockStr,
                    color = if ((p.metrics.maxKnockRetardDeg ?: 0.0) >= 3.0) tq.coral else tq.text2,
                    align = TextAlign.End,
                    modifier = Modifier.weight(0.65f),
                )
            }
        }
    }
}

@Composable
private fun AggregateComparisonPlate(
    cohorts: List<AggregatedCohortResult>,
    deltas: List<CohortDeltaSummary>,
    etRanges: List<EtRangeSpec>,
    profile: VehicleDynoProfile,
    units: PlotterUnits,
    entityPalette: List<Color>,
    tq: TqColors,
) {
    val isImp = units == PlotterUnits.IMPERIAL
    val showCrank = profile.showCrankEstimate
    val pScale = if (isImp) 1.0 else VehicleDynoProfile.HP_TO_KW
    val pwrUnit = if (showCrank) units.crankPowerLabel.lowercase(Locale.ROOT) else units.wheelPowerLabel.lowercase(Locale.ROOT)
    val tqUnit = units.torqueLabel.lowercase(Locale.ROOT)
    val deltasById = remember(deltas) { deltas.associateBy { it.compareCohortId } }
    val primaryEtSpec = etRanges.firstOrNull { spec -> cohorts.any { it.etStats[spec.id] != null } }

    Plate(
        variant = PlateVariant.Normal,
        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
        modifier = Modifier.fillMaxWidth().testTag("plotter-aggregate-table"),
    ) {
        // Header row matching PlotterSets.dc.html
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TableHeaderCell("SET", TextAlign.Start, tq, Modifier.weight(1.55f))
            TableHeaderCell("POWER $pwrUnit", TextAlign.End, tq, Modifier.weight(1.0f))
            TableHeaderCell("TORQUE $tqUnit", TextAlign.End, tq, Modifier.weight(1.0f))
            TableHeaderCell("Δ POWER", TextAlign.End, tq, Modifier.weight(1.5f))
            if (primaryEtSpec != null) {
                TableHeaderCell("${primaryEtSpec.label.substringBefore(" (")} s", TextAlign.End, tq, Modifier.weight(1.0f))
                TableHeaderCell("Δ TIME", TextAlign.End, tq, Modifier.weight(1.5f))
            }
        }

        cohorts.forEachIndexed { idx, cohort ->
            val color = entityPalette[cohort.colorIndex % entityPalette.size]
            val pwrStats = if (showCrank) cohort.peakCrankHp else cohort.peakWhp
            val tqStats = if (isImp) {
                if (showCrank) cohort.peakCrankTqLbFt else cohort.peakWtqLbFt
            } else {
                if (showCrank) cohort.peakCrankTqNm else cohort.peakWtqNm
            }
            val delta = deltasById[cohort.cohortId]
            val pwrDelta = delta?.let { d ->
                (if (showCrank) d.peakCrankHpMeanDelta else d.peakWhpMeanDelta)?.times(pScale)
            }
            val saeSub = when {
                profile.correctionStandard == DynoCorrectionStandard.UNCORRECTED -> "${cohort.pullCount} pulls"
                else -> "${cohort.pullCount} pulls · SAE data ${cohort.saeAppliedCount}/${cohort.pullCount}"
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .drawBehind { drawLine(tq.rowLine, Offset(0f, 0f), Offset(size.width, 0f), strokeWidth = 1f) }
                    .padding(horizontal = 6.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // Set name + swatch + pulls/SAE sub
                Column(modifier = Modifier.weight(1.55f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Box(Modifier.size(10.dp).background(color))
                        Text(
                            text = cohort.name,
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = tq.text,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Text(
                        text = saeSub,
                        fontSize = 11.sp,
                        color = if (profile.correctionStandard != DynoCorrectionStandard.UNCORRECTED && cohort.saeSkippedMissingDataCount > 0) tq.amber else tq.text3,
                        modifier = Modifier.padding(start = 18.dp),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                // Power mean ± σ
                Column(modifier = Modifier.weight(1.0f), horizontalAlignment = Alignment.End) {
                    Text(
                        text = pwrStats?.let { fmt1(it.mean * pScale) } ?: "—",
                        fontSize = 12.5.sp,
                        fontFamily = TqFonts.Mono,
                        fontWeight = FontWeight.Medium,
                        color = tq.text,
                    )
                    Text(
                        text = pwrStats?.let { "±${fmt1(it.stdDev * pScale)}" } ?: "",
                        fontSize = 11.sp,
                        color = tq.text3,
                    )
                }

                // Torque mean ± σ
                Column(modifier = Modifier.weight(1.0f), horizontalAlignment = Alignment.End) {
                    Text(
                        text = tqStats?.let { fmt1(it.mean) } ?: "—",
                        fontSize = 12.5.sp,
                        fontFamily = TqFonts.Mono,
                        fontWeight = FontWeight.Medium,
                        color = tq.text,
                    )
                    Text(
                        text = tqStats?.let { "±${fmt1(it.stdDev)}" } ?: "",
                        fontSize = 11.sp,
                        color = tq.text3,
                    )
                }

                // Δ power + Welch p-value
                Column(modifier = Modifier.weight(1.5f), horizontalAlignment = Alignment.End) {
                    if (idx == 0) {
                        Text("Baseline", fontSize = 12.5.sp, fontFamily = TqFonts.Mono, color = tq.text3)
                        Text(" ", fontSize = 11.sp)
                    } else if (pwrDelta != null) {
                        val sign = if (pwrDelta >= 0) "+" else ""
                        Text(
                            text = "$sign${fmt1(pwrDelta)} $pwrUnit",
                            fontSize = 12.5.sp,
                            fontFamily = TqFonts.Mono,
                            fontWeight = FontWeight.SemiBold,
                            color = if (pwrDelta >= 0.0) tq.lime else tq.coral,
                        )
                        val pStr = delta?.whpWelchPValue?.let { p ->
                            when {
                                p < 0.001 -> "p < 0.001 · significant"
                                p < 0.05 -> "p = ${fmt3(p)} · significant"
                                else -> "p = ${fmt2(p)} · not significant"
                            }
                        } ?: ""
                        Text(pStr, fontSize = 11.sp, color = tq.text3, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    } else {
                        Text("—", fontSize = 12.5.sp, fontFamily = TqFonts.Mono, color = tq.text3)
                    }
                }

                // Primary ET + Δ time
                if (primaryEtSpec != null) {
                    val st = cohort.etStats[primaryEtSpec.id]
                    val etD = delta?.etDeltas?.get(primaryEtSpec.id)
                    Column(modifier = Modifier.weight(1.0f), horizontalAlignment = Alignment.End) {
                        Text(
                            text = st?.let { fmt2(it.mean) } ?: "—",
                            fontSize = 12.5.sp,
                            fontFamily = TqFonts.Mono,
                            fontWeight = FontWeight.Medium,
                            color = tq.text,
                        )
                        Text(
                            text = st?.let { "±${fmt2(it.stdDev)}" } ?: "",
                            fontSize = 11.sp,
                            color = tq.text3,
                        )
                    }
                    Column(modifier = Modifier.weight(1.5f), horizontalAlignment = Alignment.End) {
                        if (idx == 0) {
                            Text("Baseline", fontSize = 12.5.sp, fontFamily = TqFonts.Mono, color = tq.text3)
                            Text(" ", fontSize = 11.sp)
                        } else if (etD != null) {
                            val faster = etD.deltaSec < 0.0
                            val sign = if (etD.deltaSec >= 0) "+" else ""
                            Text(
                                text = "$sign${fmt2(etD.deltaSec)} s ${if (faster) "faster" else "slower"}",
                                fontSize = 12.5.sp,
                                fontFamily = TqFonts.Mono,
                                fontWeight = FontWeight.SemiBold,
                                color = if (faster) tq.lime else tq.coral,
                            )
                            val pStr = etD.welchPValue?.let { p ->
                                when {
                                    p < 0.001 -> "p < 0.001 · significant"
                                    p < 0.05 -> "p = ${fmt3(p)} · significant"
                                    else -> "p = ${fmt2(p)} · not significant"
                                }
                            } ?: ""
                            Text(pStr, fontSize = 11.sp, color = tq.text3, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        } else {
                            Text("—", fontSize = 12.5.sp, fontFamily = TqFonts.Mono, color = tq.text3)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TableHeaderCell(text: String, align: TextAlign, tq: TqColors, modifier: Modifier) {
    Text(
        text = text.uppercase(Locale.ROOT),
        fontSize = 10.sp,
        fontFamily = TqFonts.Mono,
        fontWeight = FontWeight.Bold,
        letterSpacing = 1.4.sp,
        color = tq.text3,
        textAlign = align,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier,
    )
}

@Composable
private fun TableMonoCell(text: String, color: Color, align: TextAlign, modifier: Modifier) {
    Text(
        text = text,
        fontSize = 12.sp,
        fontFamily = TqFonts.Mono,
        fontWeight = FontWeight.Medium,
        color = color,
        textAlign = align,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier,
    )
}

// ─────────────────────────────────────────────────────────────────────────────
// Unified Multi-Pane Plot Builders (Channels on the Panes, Families & Dash Styling)
// ─────────────────────────────────────────────────────────────────────────────

private val TRACE_DASHES: List<FloatArray?> = listOf(
    null,                           // solid
    floatArrayOf(7f, 5f),           // dashed
    floatArrayOf(2f, 5f),           // dotted
    floatArrayOf(10f, 4f, 2f, 4f),  // dash-dot
)

private val DYNO_POWER_OR_TORQUE_IDS = setOf(
    DerivedChannelIds.DYNO_WHP, DerivedChannelIds.DYNO_WKW,
    DerivedChannelIds.DYNO_WTQ_LBFT, DerivedChannelIds.DYNO_WTQ_NM,
    DerivedChannelIds.DYNO_CRANK_HP, DerivedChannelIds.DYNO_CRANK_KW,
    DerivedChannelIds.DYNO_CRANK_TQ_LBFT, DerivedChannelIds.DYNO_CRANK_TQ_NM,
)

private val IMPERIAL_POWER_IDS = setOf(DerivedChannelIds.DYNO_WHP, DerivedChannelIds.DYNO_CRANK_HP)

private fun isKnockVisualKey(key: PaneLegendKey): Boolean {
    val fam = key.family?.lowercase(Locale.ROOT)
    val lbl = key.label.lowercase(Locale.ROOT)
    return fam == "dwkrz" || fam == "wkrv" ||
        key.channelIds.any { it == DerivedChannelIds.MAX_KNOCK_DEG } ||
        lbl.startsWith("dwkrz") || lbl.startsWith("max knock")
}

private fun countKnockingCylinders(pull: PlotterWotPull, table: LogTable?): Int {
    if (table == null || table.knockChannelIds.isEmpty()) return 0
    return table.knockChannelIds.count { chId ->
        val ch = table.channel(chId) ?: return@count false
        pull.dyno.rowIndices.any { idx ->
            val v = ch.values.getOrNull(idx) ?: Double.NaN
            v.isFinite() && abs(v) >= 0.1
        }
    }
}

private fun extractPullXValues(
    pull: PlotterWotPull,
    table: LogTable,
    xAxisSelection: PlotterXAxisSelection,
    isImp: Boolean,
): DoubleArray = when (xAxisSelection) {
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

private fun buildPaneTitleAndAxes(
    paneIdx: Int,
    leftKeys: List<PaneLegendKey>,
    rightKeys: List<PaneLegendKey>,
    suffix: String = "",
): Triple<String, String, String> {
    val titleBody = buildString {
        if (leftKeys.isNotEmpty()) append(leftKeys.joinToString(", ") { it.label })
        if (rightKeys.isNotEmpty()) {
            if (isNotEmpty()) append("  ·  ")
            append(rightKeys.joinToString(", ") { it.label })
        }
        if (isEmpty()) append("Pane ${paneIdx + 1}")
        if (suffix.isNotEmpty()) append(" ($suffix)")
    }
    val leftUnit = leftKeys.map { it.unit }.filter { it.isNotBlank() }.distinct().joinToString(" / ")
    val rightUnit = rightKeys.map { it.unit }.filter { it.isNotBlank() }.distinct().joinToString(" / ")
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
    entityPalette: List<Color>,
    channelPalette: List<Color>,
    coral: Color,
): List<PlotPaneSpec> {
    if (cohorts.isEmpty() || paneConfigs.isEmpty()) return emptyList()
    val isImp = units == PlotterUnits.IMPERIAL
    val singleCohort = cohorts.size == 1

    return paneConfigs.mapIndexed { paneIdx, cfg ->
        val leftLegend = LogChannelCatalog.groupPaneKeys(cfg.leftChannelIds, catalogById)
        val rightLegend = LogChannelCatalog.groupPaneKeys(cfg.rightChannelIds, catalogById)
        val allKeySlots = leftLegend.map { it to false } + rightLegend.map { it to true }

        val traces = mutableListOf<PlotTrace>()
        val bands = mutableListOf<PlotBand>()
        val leftKeySpecs = mutableListOf<PaneKeySpec>()
        val rightKeySpecs = mutableListOf<PaneKeySpec>()

        var colorSlot = 0
        allKeySlots.forEachIndexed { keyIdx, (key, isRight) ->
            val isFamily = key.family != null && key.channelIds.size >= 3
            val keyColor = when {
                isKnockVisualKey(key) -> coral
                singleCohort -> channelPalette[(colorSlot++) % channelPalette.size]
                else -> Color(0xFFB4ADC6) // neutral dash legend in multi-set mode (entity squares show color)
            }
            val keyDash = if (isFamily) null else TRACE_DASHES[keyIdx % TRACE_DASHES.size]
            val spec = PaneKeySpec(
                keyId = key.keyId,
                label = key.label,
                unit = key.unit,
                lineColor = keyColor,
                dashIntervals = keyDash,
                isFamily = isFamily,
                channelIds = key.channelIds,
                decimals = key.decimals,
            )
            if (isRight) rightKeySpecs += spec else leftKeySpecs += spec

            val isPrimaryKeyOnLeft = !isRight && keyIdx == 0
            key.channelIds.forEachIndexed { memIdx, chId ->
                val desc = catalogById[chId]
                val chLabel = desc?.shortLabel ?: chId
                val chUnit = desc?.unit.orEmpty()
                val forceZeroBand = chId in DYNO_POWER_OR_TORQUE_IDS || chId == DerivedChannelIds.MAX_KNOCK_DEG

                cohorts.forEach { cohort ->
                    val entityCol = entityPalette[cohort.colorIndex % entityPalette.size]
                    val traceColor = if (singleCohort) keyColor else entityCol

                    // Optional faint individual raw pulls behind the primary left channel
                    if (showIndividualPulls && isPrimaryKeyOnLeft && memIdx == 0) {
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
                                    color = entityCol.copy(alpha = 0.24f),
                                    points = pts,
                                    strokeWidth = 1.1f,
                                    useRightAxis = false,
                                    isBackgroundRaw = true,
                                )
                            }
                        }
                    }

                    val bins = AggregateSetAnalyzer.aggregateChannelByRpm(cohort.pulls, tablesById, chId)
                    if (bins.size < 2) return@forEach

                    val meanPts = bins.map { it.rpm to it.mean }
                    if (showStdBands && cohort.pullCount >= 2 && isPrimaryKeyOnLeft && memIdx == 0) {
                        val loPts = bins.map { b -> b.rpm to if (forceZeroBand) (b.mean - b.std).coerceAtLeast(0.0) else (b.mean - b.std) }
                        val hiPts = bins.map { b -> b.rpm to (b.mean + b.std) }
                        bands += PlotBand("${cohort.cohortId}-$chId-band", entityCol, loPts, hiPts, useRightAxis = false)
                    }

                    traces += PlotTrace(
                        id = "${cohort.cohortId}-$paneIdx-$chId-${if (isRight) "R" else "L"}",
                        label = if (singleCohort) chLabel else "${cohort.name} $chLabel",
                        unit = chUnit,
                        color = traceColor,
                        points = meanPts,
                        dashed = keyDash != null,
                        dashIntervals = keyDash,
                        strokeWidth = if (isFamily) 1.3f else if (isPrimaryKeyOnLeft) 2.4f else 1.85f,
                        useRightAxis = isRight,
                        legendKeyId = key.keyId,
                        entityColor = if (singleCohort) null else entityCol,
                    )
                }
            }
        }

        val (title, leftUnit, rightUnit) = buildPaneTitleAndAxes(
            paneIdx = paneIdx,
            leftKeys = leftLegend,
            rightKeys = rightLegend,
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
            verticalReferenceX = if (hasImpPower) listOf(5252.0 to "5252") else emptyList(),
            forceLeftMinZero = forceLeftZero,
            forceRightMinZero = forceRightZero,
            paneIndex = paneIdx,
            leftKeys = leftKeySpecs,
            rightKeys = rightKeySpecs,
            leftAxisTint = if (singleCohort && leftKeySpecs.size == 1) leftKeySpecs.first().lineColor else null,
            rightAxisTint = if (singleCohort && rightKeySpecs.size == 1) rightKeySpecs.first().lineColor else null,
            isAggregateSets = true,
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
    entityPalette: List<Color>,
    channelPalette: List<Color>,
    coral: Color,
): List<PlotPaneSpec> {
    if (paneConfigs.isEmpty()) return emptyList()
    val isImp = units == PlotterUnits.IMPERIAL
    val singleEntity = if (plotMode == PlotMode.WOT_PULLS) pulls.size <= 1 else tables.size <= 1

    val shouldSortX = when (xAxisSelection) {
        is PlotterXAxisSelection.Standard -> xAxisSelection.axis == PlotterXAxis.RPM || xAxisSelection.axis == PlotterXAxis.SPEED
        is PlotterXAxisSelection.Channel -> !xAxisSelection.channelId.contains("time", ignoreCase = true)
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

    return paneConfigs.mapIndexed { paneIdx, cfg ->
        val leftLegend = LogChannelCatalog.groupPaneKeys(cfg.leftChannelIds, catalogById)
        val rightLegend = LogChannelCatalog.groupPaneKeys(cfg.rightChannelIds, catalogById)
        val allKeySlots = leftLegend.map { it to false } + rightLegend.map { it to true }

        val traces = mutableListOf<PlotTrace>()
        val leftKeySpecs = mutableListOf<PaneKeySpec>()
        val rightKeySpecs = mutableListOf<PaneKeySpec>()

        var colorSlot = 0
        allKeySlots.forEachIndexed { keyIdx, (key, isRight) ->
            val isFamily = key.family != null && key.channelIds.size >= 3
            val keyColor = when {
                isKnockVisualKey(key) -> coral
                singleEntity -> channelPalette[(colorSlot++) % channelPalette.size]
                else -> Color(0xFFB4ADC6)
            }
            val keyDash = if (isFamily) null else TRACE_DASHES[keyIdx % TRACE_DASHES.size]
            val spec = PaneKeySpec(
                keyId = key.keyId,
                label = key.label,
                unit = key.unit,
                lineColor = keyColor,
                dashIntervals = keyDash,
                isFamily = isFamily,
                channelIds = key.channelIds,
                decimals = key.decimals,
            )
            if (isRight) rightKeySpecs += spec else leftKeySpecs += spec

            key.channelIds.forEachIndexed { memIdx, chId ->
                val desc = catalogById[chId]
                val chName = desc?.shortLabel ?: chId
                val chUnit = desc?.unit.orEmpty()
                val showPeak = singleEntity && plotMode == PlotMode.WOT_PULLS && !isFamily && chId in DYNO_POWER_OR_TORQUE_IDS

                if (plotMode == PlotMode.WOT_PULLS) {
                    pulls.forEachIndexed { pIdx, pull ->
                        val table = tablesById[pull.logId] ?: return@forEachIndexed
                        val ys = AggregateSetAnalyzer.pullChannelArray(pull, table, chId) ?: return@forEachIndexed
                        val pts = pairPoints(extractPullXValues(pull, table, xAxisSelection, isImp), ys)
                        if (pts.isEmpty()) return@forEachIndexed

                        val entityCol = entityPalette[pIdx % entityPalette.size]
                        val traceCol = when {
                            singleEntity -> if (isFamily) keyColor.copy(alpha = (0.95f - memIdx * 0.08f).coerceAtLeast(0.55f)) else keyColor
                            else -> if (isFamily) entityCol.copy(alpha = 0.72f) else entityCol
                        }
                        traces += PlotTrace(
                            id = "${pull.pullId}-$paneIdx-$chId-${if (isRight) "R" else "L"}",
                            label = if (singleEntity) chName else "${pull.shortLabel} $chName",
                            unit = chUnit.ifBlank { table.channel(chId)?.unit.orEmpty() },
                            color = traceCol,
                            points = pts,
                            dashed = keyDash != null,
                            dashIntervals = keyDash,
                            strokeWidth = if (isFamily) 1.3f else if (keyIdx == 0 && !isRight) 2.2f else 1.85f,
                            useRightAxis = isRight,
                            showPeakCallout = showPeak,
                            legendKeyId = key.keyId,
                            entityColor = if (singleEntity) null else entityCol,
                        )
                    }
                } else {
                    tables.forEachIndexed { tIdx, table ->
                        val ch = table.channel(chId) ?: return@forEachIndexed
                        val pts = pairPoints(xValuesForFullTable(table), ch.values)
                        if (pts.isEmpty()) return@forEachIndexed

                        val entityCol = entityPalette[tIdx % entityPalette.size]
                        val traceCol = if (singleEntity) keyColor else entityCol
                        traces += PlotTrace(
                            id = "${table.id}-$paneIdx-$chId-${if (isRight) "R" else "L"}",
                            label = if (singleEntity) chName else "${table.label} $chName",
                            unit = chUnit.ifBlank { ch.unit },
                            color = traceCol,
                            points = pts,
                            dashed = keyDash != null,
                            dashIntervals = keyDash,
                            strokeWidth = if (isFamily) 1.3f else if (keyIdx == 0 && !isRight) 2.1f else 1.7f,
                            useRightAxis = isRight,
                            legendKeyId = key.keyId,
                            entityColor = if (singleEntity) null else entityCol,
                        )
                    }
                }
            }
        }

        val (title, leftUnit, rightUnit) = buildPaneTitleAndAxes(paneIdx, leftLegend, rightLegend)
        val isRpmX = xAxisSelection == PlotterXAxisSelection.Standard(PlotterXAxis.RPM)
        val hasImpPower = isImp && isRpmX && cfg.leftChannelIds.any { it in IMPERIAL_POWER_IDS }
        val forceLeftZero = cfg.leftChannelIds.isNotEmpty() && cfg.leftChannelIds.all { it in DYNO_POWER_OR_TORQUE_IDS || it == DerivedChannelIds.MAX_KNOCK_DEG }
        val forceRightZero = cfg.rightChannelIds.isNotEmpty() && cfg.rightChannelIds.all { it in DYNO_POWER_OR_TORQUE_IDS || it == DerivedChannelIds.MAX_KNOCK_DEG }

        PlotPaneSpec(
            title = title,
            leftAxisLabel = leftUnit,
            rightAxisLabel = rightUnit,
            traces = traces,
            verticalReferenceX = if (hasImpPower) listOf(5252.0 to "5252") else emptyList(),
            forceLeftMinZero = forceLeftZero,
            forceRightMinZero = forceRightZero,
            paneIndex = paneIdx,
            leftKeys = leftKeySpecs,
            rightKeys = rightKeySpecs,
            leftAxisTint = if (singleEntity && leftKeySpecs.size == 1) leftKeySpecs.first().lineColor else null,
            rightAxisTint = if (singleEntity && rightKeySpecs.size == 1) rightKeySpecs.first().lineColor else null,
        )
    }
}
