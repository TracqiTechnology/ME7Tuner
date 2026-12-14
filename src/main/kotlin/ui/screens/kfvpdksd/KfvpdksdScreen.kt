package ui.screens.kfvpdksd

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import data.contract.Me7LogFileContract
import data.parser.bin.BinParser
import data.parser.me7log.KfvpdksdLogParser
import data.parser.xdf.SharedAxisQuery
import data.parser.xdf.TableDefinition
import data.preferences.MapPreference
import data.preferences.bin.BinFilePreferences
import data.preferences.kfvpdksd.KfvpdksdPreferences
import data.writer.BinWriter
import data.writer.SharedAxisBatch
import domain.math.RescaleAxis
import domain.math.map.Map3d
import domain.model.kfvpdksd.Kfvpdksd
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.ui.platform.testTag
import ui.components.rememberTableDefinitions
import ui.components.BinWriteStatus
import ui.components.ChartSeries
import ui.components.LineChart
import ui.components.LocalFileChooser
import ui.components.MapPickerDialog
import ui.components.MapTable
import ui.components.SharedAxisConfirmationText
import ui.components.WriteStatusLine
import ui.components.binWriteStatusOf
import ui.components.confirmResamplesListedMaps
import ui.components.refuseUnreliableKpResample
import ui.components.sharedAxisSiblingPairs
import ui.theme.TqTheme
import ui.theme.Primary
import java.io.File
import ui.screens.logs.LogTool
import ui.screens.logs.ToolLogs
import ui.screens.logs.ToolLogsBar
import ui.screens.logs.rememberToolLogs
import ui.components.WriteTargetNote
import ui.components.binWriteStatusToDraft
import ui.components.isWritable
import ui.components.rememberWriteTarget
import ui.components.writeLabel
import ui.components.writeQuestion
import data.project.draft.WriteTarget

private fun findMap(
    mapList: List<Pair<TableDefinition, Map3d>>,
    pref: MapPreference
): Pair<TableDefinition, Map3d>? {
    val selected = pref.getSelectedMap()
    return if (selected != null) {
        mapList.find {
            it.first.tableName == selected.first.tableName &&
                it.first.tableDescription == selected.first.tableDescription &&
                it.first.zAxis.unit == selected.first.zAxis.unit
        }
    } else null
}

/** Why nothing can be calculated from [map], or null: logs are binned onto its rpm axis, its ratio axis is rescaled. */
private fun missingAxisProblem(map: Map3d): String? =
    if (map.xAxis.isNotEmpty() && map.yAxis.isNotEmpty()) null
    else "Nothing can be calculated: this KFVPDKSD map's rpm or pressure ratio axis has no values."

/** What the last log says about the map picked now: the boost for the chart, the achieved ratios, the rows with no WOT sample. */
private class FromLog(val maxPressure: Array<Double>, val achievedRatio: Array<Double>, val unsampledRows: List<Int>)

@Composable
fun KfvpdksdScreen() {
    val tq = TqTheme.colors
    val mapList by BinParser.mapList.collectAsState()
    val tableDefinitions = rememberTableDefinitions()
    val scope = rememberCoroutineScope()

    var showMapPicker by remember { mutableStateOf(false) }

    // The pick is a preference, not part of the map list: follow it as the other calibration screens do (#211).
    var mapVersion by remember { mutableStateOf(0) }
    LaunchedEffect(Unit) {
        KfvpdksdPreferences.mapChanged.collect { mapVersion++ }
    }

    val workflow = ecu.registry.EcuModules.forPlatform(data.preferences.platform.EcuPlatformPreference.platform).workflow
    val mapLabel = workflow.nomenclature.kfvpdksdLabel.substringBefore("/")
    val isDiagnosticRatioTable = mapLabel == "KFVPDKLD"

    // Find the KFVPDKSD/KFVPDKLD map based on preference
    val kfvpdksdPair = remember(mapList, mapVersion) { findMap(mapList, KfvpdksdPreferences) }
    val inputKfvpdksd = kfvpdksdPair?.second

    // PSPVDKUG as the BIN holds it; read again whenever the map list is parsed again (after a write)
    val pspvdkug = remember(mapList) { Kfvpdksd.readPspvdkug(mapList) }

    // Why the selected map cannot hold a KFVPDKSD (or its fill values cannot be known); nothing is suggested then
    val layoutProblem = remember(kfvpdksdPair, pspvdkug, isDiagnosticRatioTable) {
        val baseProblem = kfvpdksdPair?.first?.let {
            Kfvpdksd.layoutProblem(it) ?: (pspvdkug as? Kfvpdksd.Companion.Pspvdkug.Unreadable)?.reason
        }
        baseProblem ?: if (isDiagnosticRatioTable) {
            "MED9 KFVPDKLD is a boost-pressure diagnostic ratio table, not ME7's PSPVDKUG throttle-body delta switch. " +
                "ME7 0.95/1.00 fill calibration is disabled on MED9 to protect boost diagnostics."
        } else null
    }

    // A definition can give the map without an axis (a misread one); nothing is calculated from such a map
    val missingAxis = remember(kfvpdksdPair) { inputKfvpdksd?.let(::missingAxisProblem) }

    // The last log read. What is derived from it follows the map picked now, not the one picked when it arrived.
    var lastLog by remember { mutableStateOf<Map<Me7LogFileContract.Header, List<Double>>?>(null) }
    var logProblem by remember { mutableStateOf<String?>(null) }
    var logFilePath by remember { mutableStateOf("No Directory Selected") }
    var isLoading by remember { mutableStateOf(false) }
    var loadProgress by remember { mutableStateOf(0f) }

    // The open car's logs: its revision's logs are read as soon as the KFVPDKSD map is known.
    val toolLogs = rememberToolLogs(LogTool.KFVPDKSD)

    // Collect log parser results
    LaunchedEffect(Unit) {
        KfvpdksdLogParser.logs.collect { log ->
            lastLog = log
            isLoading = false
        }
    }

    var filterBaseSpringWgdc by remember { mutableStateOf(false) }
    var smoothRamp by remember { mutableStateOf(false) }
    val wgdcSafety = remember(lastLog) { lastLog?.let { Kfvpdksd.analyzeWgdcSafety(it) } }
    val activeMaxWgdc = if (filterBaseSpringWgdc) 5.0 else null

    val fromLog = remember(lastLog, kfvpdksdPair, missingAxis, activeMaxWgdc) {
        val log = lastLog
        val rpmAxis = inputKfvpdksd?.yAxis
        if (log != null && rpmAxis != null && missingAxis == null) {
            FromLog(
                Kfvpdksd.parsePressure(log, rpmAxis, activeMaxWgdc),
                Kfvpdksd.parseRatio(log, rpmAxis, activeMaxWgdc),
                Kfvpdksd.rowsWithoutWotSamples(log, rpmAxis, activeMaxWgdc)
            )
        } else null
    }
    val maxPressure = fromLog?.maxPressure
    val unsampledRows = fromLog?.unsampledRows ?: emptyList()

    // Why the loaded logs give no ratio axis to rescale to
    val axisProblem = remember(fromLog, kfvpdksdPair, layoutProblem, missingAxis) {
        val kfvpdksdMap = inputKfvpdksd
        if (fromLog != null && kfvpdksdMap != null && layoutProblem == null && missingAxis == null) {
            Kfvpdksd.ratioAxisProblem(fromLog.achievedRatio, kfvpdksdMap.xAxis)
        } else null
    }

    // The ratio axis rescaled to end at the highest ratio the logs reached
    val rescaledPressureRatio = remember(fromLog, kfvpdksdPair, layoutProblem, missingAxis, axisProblem) {
        val kfvpdksdMap = inputKfvpdksd
        if (fromLog != null && kfvpdksdMap != null && layoutProblem == null && missingAxis == null && axisProblem == null) {
            RescaleAxis.rescaleAxis(kfvpdksdMap.xAxis, fromLog.achievedRatio.max())
        } else null
    }

    // Compute the KFVPDKSD output from the achieved ratios
    val kfvpdksdResult = remember(fromLog, rescaledPressureRatio, kfvpdksdPair, pspvdkug, smoothRamp) {
        val pair = kfvpdksdPair
        if (fromLog != null && rescaledPressureRatio != null && pair != null) {
            val (definition, kfvpdksdMap) = pair
            val suggestion = Kfvpdksd.generate(
                fromLog.achievedRatio, kfvpdksdMap.yAxis, rescaledPressureRatio,
                throttled = BinWriter.decodeRaw(definition.zAxis, Kfvpdksd.throttledCounts(pspvdkug).toLong()),
                open = BinWriter.decodeRaw(definition.zAxis, Kfvpdksd.OPEN_COUNTS.toLong()),
                smoothTransitionCells = if (smoothRamp) 2 else 0
            )
            // Nothing is invented for an rpm the logs never reached at full throttle
            Kfvpdksd.keepCurrentRows(definition, kfvpdksdMap, rescaledPressureRatio, suggestion, fromLog.unsampledRows)
        } else null
    }

    // Build the output Map3d for display
    val outputMap = remember(kfvpdksdResult, rescaledPressureRatio, inputKfvpdksd) {
        val result = kfvpdksdResult
        val kfvpdksdMap = inputKfvpdksd
        if (result != null && rescaledPressureRatio != null && kfvpdksdMap != null) {
            Map3d(rescaledPressureRatio, kfvpdksdMap.yAxis, result.kfvpdksd)
        } else inputKfvpdksd
    }

    // Build chart series for boost pressure
    val chartSeries = remember(maxPressure, inputKfvpdksd) {
        val pressure = maxPressure
        val kfvpdksdMap = inputKfvpdksd
        if (pressure != null && kfvpdksdMap != null) {
            val rpmAxis = kfvpdksdMap.yAxis
            val points = rpmAxis.indices.map { i ->
                Pair(rpmAxis[i], pressure[i] * 0.0145038)
            }
            listOf(
                ChartSeries(
                    name = "Boost (PSI)",
                    points = points,
                    color = tq.violet,
                    showLine = true,
                    showPoints = true
                )
            )
        } else emptyList()
    }

    // Write state
    val binFile by BinFilePreferences.file.collectAsState()
    val writeTarget = rememberWriteTarget()
    val binLoaded = binFile.exists() && binFile.isFile
    val kfvpdksdConfigured = kfvpdksdPair != null
    val kfvpdksdMapName = kfvpdksdPair?.first?.tableName

    var showWriteConfirmation by remember { mutableStateOf(false) }
    var writeStatus by remember { mutableStateOf<BinWriteStatus>(BinWriteStatus.Idle) }
    var selectedTab by remember { mutableStateOf(0) }

    LaunchedEffect(writeStatus) {
        if (writeStatus == BinWriteStatus.Success) {
            delay(3000)
            writeStatus = BinWriteStatus.Idle
        }
    }

    // Map picker dialog
    if (showMapPicker) {
        MapPickerDialog(
            title = "Select $mapLabel Map",
            tableDefinitions = tableDefinitions,
            initialValue = kfvpdksdPair?.first,
            onSelected = { KfvpdksdPreferences.setSelectedMap(it) },
            onDismiss = { showMapPicker = false }
        )
    }

    // Write confirmation dialog. The rescaled ratio axis is shared with KFVPDKSE, which is rewritten with it.
    if (showWriteConfirmation) {
        val tableDef = kfvpdksdPair?.first
        val sharedAxisImpacts = remember(outputMap, tableDef, tableDefinitions) {
            if (outputMap != null && tableDef != null) {
                SharedAxisQuery.affectedTables(tableDefinitions, tableDef, outputMap, kfvpdksdPair.second)
            } else emptyList()
        }
        // The batch Yes submits; the dialog's wording is derived from it.
        val confirmBatch: (() -> List<Pair<TableDefinition, Map3d>>)? =
            if (outputMap != null && tableDef != null) {
                {
                    val batch = SharedAxisBatch.build(tableDef to outputMap, sharedAxisSiblingPairs(sharedAxisImpacts))
                    refuseUnreliableKpResample(batch, listOf(tableDef))
                }
            } else null
        val listedMapsResampled = remember(sharedAxisImpacts, outputMap, tableDef) {
            confirmResamplesListedMaps(sharedAxisImpacts, confirmBatch)
        }
        AlertDialog(
            onDismissRequest = { showWriteConfirmation = false },
            title = { Text(writeTarget.writeQuestion(mapLabel)) },
            text = {
                SharedAxisConfirmationText(
                    baseText = "Are you sure you want to write $mapLabel to the binary?",
                    impacts = sharedAxisImpacts,
                    listedMapsResampled = listedMapsResampled
                )
            },
            confirmButton = {
                TextButton(
                    modifier = Modifier.testTag("write-confirm-yes"),
                    onClick = {
                        showWriteConfirmation = false
                        if (confirmBatch != null) {
                            writeStatus = binWriteStatusToDraft { draftBin ->
                                BinWriter.writeBatch(draftBin, confirmBatch())
                            }
                        }
                    }
                ) { Text(if (sharedAxisImpacts.isEmpty()) "Yes" else "Write anyway") }
            },
            dismissButton = {
                TextButton(onClick = { showWriteConfirmation = false }) { Text("No") }
            }
        )
    }

    // ── Main layout ───────────────────────────────────────────────────
    Column(modifier = Modifier.fillMaxSize()) {
        // ── Tab row ───────────────────────────────────────────────────
        val tabTitles = listOf("Boost Chart", "$mapLabel Table")
        PrimaryTabRow(selectedTabIndex = selectedTab) {
            tabTitles.forEachIndexed { index, title ->
                val enabled = when (index) {
                    1 -> outputMap != null
                    else -> true
                }
                Tab(
                    selected = selectedTab == index,
                    onClick = { if (enabled) selectedTab = index },
                    enabled = enabled,
                    text = {
                        Text(
                            title,
                            color = if (enabled) MaterialTheme.colorScheme.onSurface
                            else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                        )
                    }
                )
            }
        }

        // ── Tab content + action bar (scrolls together on laptop screens when warnings expand) ──
        BoxWithConstraints(modifier = Modifier.weight(1f).fillMaxWidth()) {
            val contentHeight = maxOf(340.dp, maxHeight - 280.dp)
            Column(modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                when (selectedTab) {
                    0 -> BoostChartTab(
                        maxPressure = maxPressure,
                        inputKfvpdksd = inputKfvpdksd,
                        chartSeries = chartSeries,
                        modifier = Modifier.fillMaxWidth().height(contentHeight)
                    )
                    1 -> KfvpdksdTableTab(
                        mapLabel = mapLabel,
                        inputKfvpdksd = inputKfvpdksd,
                        outputMap = outputMap,
                        hasResult = kfvpdksdResult != null,
                        modifier = Modifier.fillMaxWidth().height(maxOf(380.dp, contentHeight))
                    )
                }

                KfvpdksdLogsEffect(toolLogs, kfvpdksdConfigured, onNoLogs = {
                    // The suggestion of logs no longer read is not this selection's.
                    KfvpdksdLogParser.clear()
                    lastLog = null
                    logProblem = null
                    logFilePath = "No Directory Selected"
                    isLoading = false
                }, onStart = { label ->
                    // Clear stale suggestion while the new log selection parses so the table and Write
                    // button never reflect an earlier selection during background loading.
                    lastLog = null
                    logFilePath = label
                    isLoading = true
                    logProblem = null
                }, onFailure = { reason ->
                    lastLog = null
                    logProblem = reason
                    isLoading = false
                }, onProgress = { value, max ->
                    loadProgress = if (max > 0) value.toFloat() / max.toFloat() else 0f
                    if (value >= max) isLoading = false
                })
                // ── Action bar ────────────────────────────────────────────────
                KfvpdksdActionBar(
                    mapLabel = mapLabel,
                    kfvpdksdConfigured = kfvpdksdConfigured,
                    kfvpdksdMapName = kfvpdksdMapName,
                    binLoaded = binLoaded,
                    binFileName = if (binLoaded) binFile.name else null,
                    toolLogs = toolLogs,
                    isLoading = isLoading,
                    loadProgress = loadProgress,
                    logFilePath = logFilePath,
                    problem = layoutProblem ?: missingAxis ?: logProblem ?: axisProblem,
                    note = unsampledRows.takeIf { kfvpdksdResult != null && it.isNotEmpty() }?.let { rows ->
                        val rpm = inputKfvpdksd?.yAxis ?: return@let null
                        // Their values are kept, but resampled onto the new ratio axis, so their stored words can change (#165).
                        "rpm rows ${rows.joinToString { rpm[it].toInt().toString() }}: no WOT samples, " +
                            "current values kept and resampled onto the new ratio axis"
                    },
                    fillNote = if (kfvpdksdResult != null && pspvdkug is Kfvpdksd.Companion.Pspvdkug.Missing) {
                        "PSPVDKUG is not in these definitions: the FR's 0.95 is assumed (stored ${Kfvpdksd.FR_THROTTLED_COUNTS})."
                    } else null,
                    wgdcWarning = if (!filterBaseSpringWgdc) wgdcSafety?.warningMessage else null,
                    hasWgdcChannel = wgdcSafety?.hasWgdcChannel == true,
                    filterBaseSpringWgdc = filterBaseSpringWgdc,
                    onFilterBaseSpringWgdc = { filterBaseSpringWgdc = it },
                    smoothRamp = smoothRamp,
                    onSmoothRamp = { smoothRamp = it },
                    canWrite = !isLoading && binLoaded && kfvpdksdConfigured && outputMap != null && kfvpdksdResult != null,
                    writeTarget = writeTarget,
                    writeStatus = writeStatus,
                    onSelectMap = { showMapPicker = true },
                    onWrite = { showWriteConfirmation = true }
                )
            }
        }
    }
}

// ── Tab: Boost Chart ──────────────────────────────────────────────────

@Composable
private fun BoostChartTab(
    maxPressure: Array<Double>?,
    inputKfvpdksd: Map3d?,
    chartSeries: List<ChartSeries>,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Chart
        Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
            LineChart(
                series = chartSeries,
                title = "Maximum Boost vs RPM",
                xAxisLabel = "RPM",
                yAxisLabel = "Boost (PSI)"
            )
        }

        // Boost data table (1-row)
        if (maxPressure != null && inputKfvpdksd != null) {
            Text(
                "Maximum Boost by RPM (PSI)",
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.padding(top = 4.dp)
            )
            val boostData = remember(maxPressure) {
                val psi = maxPressure.map { it * 0.0145038 }.toTypedArray()
                Map3d(
                    inputKfvpdksd.yAxis,
                    arrayOf(0.0),
                    arrayOf(psi)
                )
            }
            Box(modifier = Modifier.fillMaxWidth().height(80.dp)) {
                MapTable(map = boostData, editable = false)
            }
        }
    }
}

// ── Tab: KFVPDKSD Table ───────────────────────────────────────────────

@Composable
private fun KfvpdksdTableTab(
    mapLabel: String = "KFVPDKSD",
    inputKfvpdksd: Map3d?,
    outputMap: Map3d?,
    hasResult: Boolean,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().weight(1f),
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            // Current KFVPDKSD / KFVPDKLD
            Column(
                modifier = Modifier.weight(1f),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    "Current $mapLabel",
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.padding(bottom = 8.dp)
                )
                if (inputKfvpdksd != null) {
                    Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
                        MapTable(map = inputKfvpdksd, editable = false, testTagPrefix = "kfvpdksd-current")
                    }
                } else {
                    Text(
                        "$mapLabel not configured",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            // Suggested KFVPDKSD / KFVPDKLD
            Column(
                modifier = Modifier.weight(1f),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    "Suggested $mapLabel",
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.padding(bottom = 8.dp)
                )
                if (hasResult && outputMap != null) {
                    Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
                        MapTable(map = outputMap, editable = false, testTagPrefix = "kfvpdksd-suggested")
                    }
                } else {
                    Text(
                        "Load log data to generate suggestions",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

/** Reads the open car's chosen logs whenever the choice changes and the map they are matched to is known. */
@Composable
private fun KfvpdksdLogsEffect(
    toolLogs: ToolLogs?,
    configured: Boolean,
    onStart: (String) -> Unit,
    onFailure: (String) -> Unit,
    onProgress: (Int, Int) -> Unit,
    onNoLogs: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    LaunchedEffect(toolLogs?.signature, configured) {
        val logs = toolLogs ?: return@LaunchedEffect
        if (!configured) return@LaunchedEffect onNoLogs()
        if (logs.logs.isEmpty()) return@LaunchedEffect onNoLogs()
        onStart(logs.label)
        KfvpdksdLogParser.loadFiles(logs.files, logs.label, onFailure) { value, max ->
            scope.launch(kotlinx.coroutines.Dispatchers.Main) { onProgress(value, max) }
        }
    }
}

/** The height of the loading line and its progress bar. */
private val LOADING_ROOM = 24.dp

// ── Action Bar ────────────────────────────────────────────────────────

@Composable
private fun KfvpdksdActionBar(
    mapLabel: String = "KFVPDKSD",
    kfvpdksdConfigured: Boolean,
    kfvpdksdMapName: String?,
    binLoaded: Boolean,
    binFileName: String?,
    toolLogs: ToolLogs?,
    isLoading: Boolean,
    loadProgress: Float,
    logFilePath: String,
    problem: String?,
    note: String?,
    fillNote: String?,
    wgdcWarning: String? = null,
    hasWgdcChannel: Boolean = false,
    filterBaseSpringWgdc: Boolean = false,
    onFilterBaseSpringWgdc: (Boolean) -> Unit = {},
    smoothRamp: Boolean = false,
    onSmoothRamp: (Boolean) -> Unit = {},
    canWrite: Boolean,
    writeTarget: WriteTarget,
    writeStatus: BinWriteStatus,
    onSelectMap: () -> Unit,
    onWrite: () -> Unit
) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        tonalElevation = 1.dp,
        modifier = Modifier
            .fillMaxWidth()
            .padding(8.dp)
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            // Prerequisites
            PrerequisiteRow(
                label = "$mapLabel map",
                detail = if (kfvpdksdConfigured) kfvpdksdMapName!! else "Not configured",
                met = kfvpdksdConfigured
            )

            PrerequisiteRow(
                label = "BIN file",
                detail = if (binLoaded) binFileName!! else "Not loaded",
                met = binLoaded
            )

            Spacer(modifier = Modifier.height(12.dp))

            if (toolLogs != null) {
                ToolLogsBar(toolLogs)
                Spacer(modifier = Modifier.height(12.dp))
            }

            // Actions
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedButton(onClick = onSelectMap) {
                    Text("Select Map")
                }

                Spacer(Modifier.width(12.dp))

                Button(
                    onClick = onWrite,
                    enabled = canWrite && writeTarget.isWritable
                ) {
                    Text(writeTarget.writeLabel(mapLabel))
                }

                Spacer(Modifier.width(12.dp))

                WriteStatusLine(
                    status = writeStatus,
                    modifier = Modifier.testTag("kfvpdksd-write-status")
                )
            }
            WriteTargetNote(writeTarget)

            // Loading progress. The bar sits at the bottom of the screen, so its room is kept while nothing
            // loads: a bar that grows and shrinks moves "Change logs" and "Import" under the pointer.
            Spacer(Modifier.height(8.dp))
            Column(
                modifier = Modifier.fillMaxWidth().heightIn(min = LOADING_ROOM),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                if (isLoading) {
                    Text(
                        text = "Loading logs...",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(bottom = 4.dp)
                    )
                    LinearProgressIndicator(
                        progress = { loadProgress },
                        modifier = Modifier.width(300.dp)
                    )
                }
            }

            // Log path
            if (logFilePath != "No Directory Selected") {
                Text(
                    text = logFilePath,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp)
                )
            }

            if (problem != null) {
                Text(
                    text = problem,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.padding(top = 8.dp)
                )
            }

            if (note != null) {
                Text(
                    text = note,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(top = 8.dp)
                )
            }

            if (fillNote != null) {
                Text(
                    text = fillNote,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(top = 8.dp)
                )
            }

            if (wgdcWarning != null) {
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.errorContainer,
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp).testTag("kfvpdksd-wgdc-warning")
                ) {
                    Text(
                        text = wgdcWarning,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.padding(10.dp)
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (hasWgdcChannel) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(
                            checked = filterBaseSpringWgdc,
                            onCheckedChange = onFilterBaseSpringWgdc,
                            modifier = Modifier.testTag("kfvpdksd-filter-wgdc")
                        )
                        Text("Base-spring only (WGDC ≤ 5%)", style = MaterialTheme.typography.bodySmall)
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(
                        checked = smoothRamp,
                        onCheckedChange = onSmoothRamp,
                        modifier = Modifier.testTag("kfvpdksd-smooth-ramp")
                    )
                    Text("Smooth 2-cell transition ramp (PSPVDKUG → 1.0)", style = MaterialTheme.typography.bodySmall)
                }
            }

            if (!kfvpdksdConfigured) {
                Text(
                    text = "Configure the KFVPDKSD map definition in the Configuration screen to begin.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp)
                )
            }
        }
    }
}

// ── Shared Composables ────────────────────────────────────────────────

@Composable
private fun PrerequisiteRow(label: String, detail: String, met: Boolean) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = if (met) Icons.Default.Check else Icons.Default.Warning,
            contentDescription = if (met) "Ready" else "Not ready",
            tint = if (met) MaterialTheme.colorScheme.tertiary
            else MaterialTheme.colorScheme.error,
            modifier = Modifier.size(16.dp)
        )

        Spacer(modifier = Modifier.width(8.dp))

        Text(
            text = "$label:",
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.width(100.dp)
        )

        Text(
            text = detail,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
