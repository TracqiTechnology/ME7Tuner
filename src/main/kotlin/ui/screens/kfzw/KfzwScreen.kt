package ui.screens.kfzw

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import data.model.StabilityLevel
import data.parser.xdf.TableDefinition
import data.project.draft.WriteTarget
import di.rememberKfzwViewModel
import domain.math.map.Map3d
import domain.model.kfzw.KfzwKnockOverlay
import domain.model.kfzw.KfzwKnockOverlayResult
import domain.port.BinWriteOutcome
import kotlinx.coroutines.delay
import ui.components.BinWriteStatus
import ui.components.MapAxis
import ui.components.MapPickerDialog
import ui.components.MapTable
import ui.components.ParameterField
import ui.components.SettingsAndComparison
import ui.components.SharedAxisConfirmationText
import ui.components.StabilityBadge
import ui.components.TimingCharts
import ui.components.WriteStatusLine
import ui.components.WriteTargetNote
import ui.components.isWritable
import ui.components.rememberWriteTarget
import ui.components.writeLabel
import ui.screens.logs.LogTool
import ui.screens.logs.ToolLogs
import ui.screens.logs.ToolLogsBar
import ui.screens.logs.rememberToolLogs
import ui.theme.TqTheme
import java.util.Locale

@Composable
fun KfzwScreen(viewModel: KfzwViewModel? = null) {
    val vm = viewModel ?: rememberKfzwViewModel()
    val state by vm.uiState.collectAsState()

    val writeTarget = rememberWriteTarget()
    val toolLogs = rememberToolLogs(LogTool.KFZW)

    var showKfzwPicker by remember { mutableStateOf(false) }
    var showKfmiopPicker by remember { mutableStateOf(false) }
    var showSwitchMapPicker by remember { mutableStateOf(false) }
    var dropdownExpanded by remember { mutableStateOf(false) }
    var selectedTab by remember(state.useMultiSwitchMode) { mutableStateOf(0) }

    // Drive write-success toast auto-dismiss on Compose's frame clock for deterministic UI tests.
    LaunchedEffect(state.writeOutcome) {
        if (state.writeOutcome is BinWriteOutcome.Success) {
            delay(3000)
            vm.clearSuccessWriteOutcome()
        }
    }

    // Refresh knock-retard overlay whenever revision logs or target dimensions change.
    val activeKnockTarget = state.activeKnockTarget
    LaunchedEffect(
        vm,
        toolLogs?.signature,
        activeKnockTarget?.xAxis?.size,
        activeKnockTarget?.yAxis?.size,
        state.knockMarginFactor,
        state.useMultiSwitchMode
    ) {
        vm.refreshKnockOverlay(toolLogs?.files.orEmpty())
    }

    val writeStatus = when (val outcome = state.writeOutcome) {
        null -> BinWriteStatus.Idle
        is BinWriteOutcome.Success -> BinWriteStatus.Success
        is BinWriteOutcome.Error -> BinWriteStatus.Error(outcome.message)
    }

    // ── Map Pickers ───────────────────────────────────────────────────
    if (showKfzwPicker) {
        MapPickerDialog(
            title = "Select KFZW Map",
            tableDefinitions = state.tableDefinitions,
            initialValue = state.kfzwPair?.first,
            onSelected = { vm.selectKfzwMap(it) },
            onDismiss = { showKfzwPicker = false }
        )
    }
    if (showKfmiopPicker) {
        MapPickerDialog(
            title = "Select KFMIOP Map",
            tableDefinitions = state.tableDefinitions,
            initialValue = state.kfmiopPair?.first,
            onSelected = { vm.selectKfmiopMap(it) },
            onDismiss = { showKfmiopPicker = false }
        )
    }
    if (showSwitchMapPicker) {
        MapPickerDialog(
            title = "Add Switch Map",
            tableDefinitions = state.tableDefinitions,
            initialValue = null,
            onSelected = { vm.addSwitchMap(it) },
            onDismiss = { showSwitchMapPicker = false }
        )
    }

    // ── Write Confirmation Dialog ─────────────────────────────────────
    state.pendingWrite?.let { pending ->
        AlertDialog(
            onDismissRequest = { vm.dismissWrite() },
            title = { Text(pending.title) },
            text = {
                Column {
                    SharedAxisConfirmationText(
                        baseText = pending.baseText,
                        impacts = pending.plan.impacts,
                        listedMapsResampled = pending.plan.listedMapsResampled,
                        listEntries = pending.plan.listEntries
                    )
                    if (pending is KfzwPendingWrite.SingleMap) {
                        if (pending.otherDs1SwitchMapsCount > 0) {
                            Text(
                                text = "DS1 Note: Z-only timing changes apply only to this map; " +
                                    "${pending.otherDs1SwitchMapsCount} other DS1 map-switch ignition tables will remain unchanged. " +
                                    "Use Multi-Switch mode to edit multiple slots together.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 8.dp).testTag("kfzw-zonly-switch-warning")
                            )
                        }
                        if (pending.otherAxisWarningText != null) {
                            Text(
                                text = pending.otherAxisWarningText,
                                style = MaterialTheme.typography.bodyMedium,
                                modifier = Modifier.padding(top = 8.dp).testTag("kfzw-other-axis-warning")
                            )
                        }
                    }
                    if (pending.upwardExtrapolationWarning != null) {
                        Text(
                            text = pending.upwardExtrapolationWarning!!,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(top = 8.dp).testTag("kfzw-upward-extrap-dialog-warning")
                        )
                    }
                }
            },
            confirmButton = {
                val requiresWriteAnyway = pending.plan.impacts.isNotEmpty() ||
                    (pending is KfzwPendingWrite.SingleMap && pending.otherAxisWarningText != null)
                TextButton(
                    modifier = Modifier.testTag("write-confirm-yes"),
                    onClick = { vm.confirmWrite() }
                ) { Text(if (!requiresWriteAnyway) "Yes" else "Write anyway") }
            },
            dismissButton = {
                TextButton(onClick = { vm.dismissWrite() }) { Text("No") }
            }
        )
    }

    if (state.useMultiSwitchMode) {
        KfzwMultiSwitchContent(
            state = state,
            toolLogs = toolLogs,
            writeTarget = writeTarget,
            writeStatus = writeStatus,
            selectedTab = selectedTab,
            onTabSelected = { selectedTab = it },
            dropdownExpanded = dropdownExpanded,
            onDropdownExpandedChange = { dropdownExpanded = it },
            onAddMap = { showSwitchMapPicker = true },
            onSwitchToSingleMap = if (state.canToggleMultiSwitch) ({ vm.setForceMultiSwitch(false) }) else null,
            vm = vm
        )
    } else {
        KfzwSingleMapContent(
            state = state,
            toolLogs = toolLogs,
            writeTarget = writeTarget,
            writeStatus = writeStatus,
            selectedTab = selectedTab,
            onTabSelected = { selectedTab = it },
            onSelectKfzw = { showKfzwPicker = true },
            onSelectKfmiop = { showKfmiopPicker = true },
            onSwitchToMultiSwitch = if (state.canToggleMultiSwitch) ({ vm.setForceMultiSwitch(true) }) else null,
            vm = vm
        )
    }
}

// ============================================================================
// Multi-Switch-Map Mode
// ============================================================================

@Composable
private fun KfzwMultiSwitchContent(
    state: KfzwUiState,
    toolLogs: ToolLogs?,
    writeTarget: WriteTarget,
    writeStatus: BinWriteStatus,
    selectedTab: Int,
    onTabSelected: (Int) -> Unit,
    dropdownExpanded: Boolean,
    onDropdownExpandedChange: (Boolean) -> Unit,
    onAddMap: () -> Unit,
    onSwitchToSingleMap: (() -> Unit)?,
    vm: KfzwViewModel
) {
    Column(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // DS1 info banner
        Surface(
            shape = MaterialTheme.shapes.small,
            tonalElevation = 1.dp,
            color = MaterialTheme.colorScheme.tertiaryContainer,
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    "DS1 Note: DS1 overwrites native KFZW with map-switch ignition tables. " +
                        "Add the switch maps from your XDF below to rescale them all to a new max load.",
                    modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onTertiaryContainer
                )
                if (onSwitchToSingleMap != null) {
                    OutlinedButton(
                        onClick = onSwitchToSingleMap,
                        modifier = Modifier.testTag("kfzw-mode-single-map")
                    ) {
                        Text("Single Map Mode", style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
        }

        SettingsAndComparison(
            modifier = Modifier.weight(1f),
            settings = {
                SwitchMapConfigCard(
                    switchMaps = state.switchMaps,
                    discoveredDs1Maps = state.discoveredDs1Maps,
                    isDs1MapSwitch = state.isDs1MapSwitch,
                    onDiscoverAllDs1 = { vm.discoverAllDs1SwitchMaps() },
                    activeSwitchIndex = state.activeSwitchIndex,
                    dropdownExpanded = dropdownExpanded,
                    onDropdownExpandedChange = onDropdownExpandedChange,
                    onActiveSwitchIndexChange = { vm.setActiveSwitchIndex(it) },
                    onAddMap = onAddMap,
                    onRemoveMap = { vm.removeSwitchMap(it) },
                    kfmiopScalarValue = state.switchKfmiopScalarValue,
                    targetMaxLoad = state.switchTargetMaxLoad,
                    onTargetMaxLoadChange = { vm.updateSwitchTargetMaxLoad(it) },
                    editedXAxis = state.editedSwitchXAxis,
                    onXAxisChanged = { vm.updateSwitchXAxis(it) },
                    editedYAxis = state.editedSwitchYAxis,
                    onYAxisChanged = { vm.updateSwitchYAxis(it) },
                    syncXAxis = state.kfmiopSyncXAxis,
                    syncYAxis = state.kfmiopSyncYAxis,
                    onApplySyncXAxis = { vm.applySyncXAxisToSwitch(it) },
                    onApplySyncYAxis = { vm.applySyncYAxisToSwitch(it) },
                    upwardExtrapolationWarning = state.switchUpwardExtrapolationWarning,
                    onApplyToAll = { vm.applyToAllSwitchMaps() }
                )
            },
            comparison = {
                ComparisonArea(
                    modifier = Modifier.fillMaxSize(),
                    selectedTab = selectedTab,
                    onTabSelected = onTabSelected,
                    editedInputMap = state.activeSwitchEdited,
                    onInputMapChanged = { vm.updateSwitchInputMap(it) },
                    onMapPasted = { vm.pasteSwitchMap(it) },
                    originalKfzw = state.activeSwitchOriginal,
                    outputKfzw = state.activeSwitchOutput,
                    toolLogs = toolLogs,
                    knockOverlay = state.knockOverlay,
                    knockMarginFactor = state.knockMarginFactor,
                    onKnockMarginFactorChange = { vm.setKnockMarginFactor(it) },
                    knockAppliedNote = state.knockAppliedNote,
                    onApplyKnockRetard = { vm.applyKnockRetard() }
                )
            }
        )

        SwitchMapWriteSection(
            binLoaded = state.binLoaded,
            binFileName = state.binFileName,
            switchMapCount = state.resolvedSwitchMapCount,
            canWrite = state.canWriteSwitch,
            writeTarget = writeTarget,
            writeStatus = writeStatus,
            onWriteClick = { vm.requestSwitchWrite(writeTarget) }
        )
    }
}

// ============================================================================
// Single-Map Mode (ME7 + MED17 non-scalar)
// ============================================================================

@Composable
private fun KfzwSingleMapContent(
    state: KfzwUiState,
    toolLogs: ToolLogs?,
    writeTarget: WriteTarget,
    writeStatus: BinWriteStatus,
    selectedTab: Int,
    onTabSelected: (Int) -> Unit,
    onSelectKfzw: () -> Unit,
    onSelectKfmiop: () -> Unit,
    onSwitchToMultiSwitch: (() -> Unit)?,
    vm: KfzwViewModel
) {
    // Main layout: Configure -> Compare -> Write. Tight vertically: the draft bar above takes 32 dp
    // and the table must still show its first row in a 1100x800 window.
    Column(
        modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        if (state.isDs1MapSwitch) {
            Surface(
                shape = MaterialTheme.shapes.small,
                tonalElevation = 1.dp,
                color = MaterialTheme.colorScheme.tertiaryContainer,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        if (state.kfmiopIsScalar)
                            "DS1 Note: KFMIOP is scalar; KFZW rescales to target max load."
                        else
                            "DS1 Note: DS1 uses map-switch KFZW tables — select one or open Multi-Switch.",
                        modifier = Modifier.weight(1f),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onTertiaryContainer
                    )
                    if (onSwitchToMultiSwitch != null && state.switchMapTotalCount > 0) {
                        TextButton(
                            onClick = onSwitchToMultiSwitch,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                            modifier = Modifier.testTag("kfzw-mode-multi-switch")
                        ) {
                            Text("Multi-Switch (${state.switchMapTotalCount})", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
            }
        }

        SettingsAndComparison(
            modifier = Modifier.weight(1f),
            gap = 8.dp,
            settings = {
                if (state.kfmiopIsScalar) {
                    ScalarRescaleConfigCard(
                        kfzwMapName = state.kfzwMapName,
                        onSelectKfzw = onSelectKfzw,
                        currentMaxLoad = state.singleKfmiopScalarValue,
                        targetMaxLoad = state.singleTargetMaxLoad,
                        onTargetMaxLoadChange = { vm.updateSingleTargetMaxLoad(it) }
                    )
                } else {
                    ConfigurationCard(
                        kfzwMapName = state.kfzwMapName,
                        kfmiopMapName = state.kfmiopMapName,
                        isDs1MapSwitch = state.isDs1MapSwitch,
                        onSelectKfzw = onSelectKfzw,
                        onSelectKfmiop = onSelectKfmiop,
                        editedXAxis = state.editedXAxis,
                        onXAxisChanged = { vm.updateSingleXAxis(it) },
                        editedYAxis = state.editedYAxis,
                        onYAxisChanged = { vm.updateSingleYAxis(it) },
                        pastAxisNotice = state.pastAxisNotice,
                        upwardExtrapolationWarning = state.singleUpwardExtrapolationWarning,
                        syncYAxis = state.kfmiopSyncYAxis,
                        onApplySyncYAxis = { vm.applySyncYAxisToSingle(it) },
                        syncXAxis = state.kfmiopSyncXAxis,
                        stretchLoadAxis = !state.isDs1MapSwitch,
                        syncRefusal = state.syncRefusal,
                        onApplySyncXAxis = { vm.applySyncXAxisToSingle(it) }
                    )
                }
            },
            comparison = {
                ComparisonArea(
                    modifier = Modifier.fillMaxSize(),
                    selectedTab = selectedTab,
                    onTabSelected = onTabSelected,
                    editedInputMap = state.editedInputMap,
                    onInputMapChanged = { vm.updateSingleInputMap(it) },
                    onMapPasted = if (state.kfmiopIsScalar) null else { pasted -> vm.pasteSingleMap(pasted) },
                    originalKfzw = state.originalKfzw,
                    outputKfzw = state.outputKfzw,
                    toolLogs = toolLogs,
                    knockOverlay = state.knockOverlay,
                    knockMarginFactor = state.knockMarginFactor,
                    onKnockMarginFactorChange = { vm.setKnockMarginFactor(it) },
                    knockAppliedNote = state.knockAppliedNote,
                    onApplyKnockRetard = { vm.applyKnockRetard() }
                )
            }
        )

        WriteToBinarySection(
            binLoaded = state.binLoaded,
            binFileName = state.binFileName,
            kfzwMapConfigured = state.kfzwMapConfigured,
            kfzwMapName = state.kfzwMapName,
            kfmiopMapConfigured = state.kfmiopMapConfigured,
            kfmiopMapName = state.kfmiopMapName,
            canWrite = state.canWriteSingle,
            writeTarget = writeTarget,
            writeStatus = writeStatus,
            onWriteClick = { vm.requestSingleWrite(writeTarget) }
        )
    }
}

// ============================================================================
// Shared Composables
// ============================================================================

@Composable
private fun SwitchMapConfigCard(
    switchMaps: List<Pair<Int, Pair<TableDefinition, Map3d>?>>,
    discoveredDs1Maps: List<TableDefinition> = emptyList(),
    isDs1MapSwitch: Boolean = false,
    onDiscoverAllDs1: () -> Unit = {},
    activeSwitchIndex: Int,
    dropdownExpanded: Boolean,
    onDropdownExpandedChange: (Boolean) -> Unit,
    onActiveSwitchIndexChange: (Int) -> Unit,
    onAddMap: () -> Unit,
    onRemoveMap: (Int) -> Unit,
    kfmiopScalarValue: Double,
    targetMaxLoad: String,
    onTargetMaxLoadChange: (String) -> Unit,
    editedXAxis: Array<Array<Double>> = arrayOf(emptyArray()),
    onXAxisChanged: (Array<Array<Double>>) -> Unit = {},
    editedYAxis: Array<Array<Double>> = arrayOf(emptyArray()),
    onYAxisChanged: (Array<Array<Double>>) -> Unit = {},
    syncXAxis: Array<Double>? = null,
    syncYAxis: Array<Double>? = null,
    onApplySyncXAxis: (Array<Double>) -> Unit = {},
    onApplySyncYAxis: (Array<Double>) -> Unit = {},
    upwardExtrapolationWarning: String? = null,
    onApplyToAll: () -> Unit
) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        tonalElevation = 2.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = "KFZW \u2014 Rescale Ignition Switch Maps",
                style = MaterialTheme.typography.titleMedium
            )
            Text(
                text = "Manage and rescale DS1 map-switch ignition tables.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 12.dp)
            )

            // Active map dropdown
            if (switchMaps.isNotEmpty()) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text("Active Map:", style = MaterialTheme.typography.bodyMedium)
                    Box {
                        OutlinedButton(onClick = { onDropdownExpandedChange(true) }) {
                            val activeLabel = switchMaps.getOrNull(activeSwitchIndex)?.let { (idx, pair) ->
                                "Map $idx: ${pair?.first?.tableName ?: "Not found"}"
                            } ?: "None"
                            Text(activeLabel, style = MaterialTheme.typography.bodySmall)
                        }
                        DropdownMenu(
                            expanded = dropdownExpanded,
                            onDismissRequest = { onDropdownExpandedChange(false) }
                        ) {
                            switchMaps.forEachIndexed { listIdx, (idx, pair) ->
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            "Map $idx: ${pair?.first?.tableName ?: "Not found in XDF"}",
                                            style = MaterialTheme.typography.bodySmall
                                        )
                                    },
                                    onClick = {
                                        onActiveSwitchIndexChange(listIdx)
                                        onDropdownExpandedChange(false)
                                    }
                                )
                            }
                        }
                    }
                }
            }

            // Switch map list with remove buttons
            switchMaps.forEach { (idx, pair) ->
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = if (pair != null) Icons.Default.Check else Icons.Default.Warning,
                        contentDescription = null,
                        tint = if (pair != null) MaterialTheme.colorScheme.tertiary
                        else MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(14.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "Map $idx: ${pair?.first?.tableName ?: "Not found in XDF"}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(
                        onClick = { onRemoveMap(idx) },
                        modifier = Modifier.size(24.dp)
                    ) {
                        Icon(
                            Icons.Default.Close,
                            contentDescription = "Remove",
                            modifier = Modifier.size(14.dp)
                        )
                    }
                }
            }

            // Add & Auto-Discover buttons
            val resolvedCount = switchMaps.count { it.second != null }
            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(top = 4.dp)
            ) {
                OutlinedButton(onClick = onAddMap) {
                    Text("+ Add Switch Map")
                }
                if (discoveredDs1Maps.isNotEmpty() && discoveredDs1Maps.size > resolvedCount) {
                    OutlinedButton(
                        onClick = onDiscoverAllDs1,
                        modifier = Modifier.testTag("kfzw-switch-discover-all")
                    ) {
                        Text("Load All DS1 Switch Maps (${discoveredDs1Maps.size})")
                    }
                }
                if (discoveredDs1Maps.isNotEmpty()) {
                    Text(
                        text = "$resolvedCount of ${discoveredDs1Maps.size} DS1 switch maps active",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("kfzw-switch-coverage-note")
                    )
                }
            }

            HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))

            // Target max load row
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("KFMIOP Value (current):", style = MaterialTheme.typography.bodySmall)
                Text(
                    "%.2f%%".format(Locale.ROOT, kfmiopScalarValue),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Spacer(Modifier.weight(1f))

                Text("Target Max Load:", style = MaterialTheme.typography.bodySmall)
                ParameterField(
                    value = targetMaxLoad,
                    onValueChange = onTargetMaxLoadChange,
                    label = "%",
                    tooltip = "Target max load for KFZW axis rescale. " +
                        "Defaults to the KFMIOP scalar. Increase for higher-power builds.",
                    readOnly = false,
                    textStyle = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.width(130.dp).testTag("kfzw-switch-target-max-load")
                )

                OutlinedButton(onClick = onApplyToAll) {
                    Text("Apply to All")
                }
            }

            if (editedXAxis.isNotEmpty() && editedXAxis[0].isNotEmpty()) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "KFZW Load Axis (Editable)",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(bottom = 4.dp)
                )
                MapAxis(
                    data = editedXAxis,
                    editable = true,
                    onDataChanged = onXAxisChanged,
                    testTagPrefix = "kfzw-switch-x"
                )
                AxisSyncBanner(
                    label = "KFMIOP load axis was recalculated.",
                    mapLabel = "KFZW",
                    syncAxis = syncXAxis,
                    editedAxis = editedXAxis,
                    onApply = onApplySyncXAxis,
                    testTagPrefix = "kfzw-switch-sync-x",
                    stretchWhenSizesDiffer = !isDs1MapSwitch
                )
            }
            if (editedYAxis.isNotEmpty() && editedYAxis[0].isNotEmpty()) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "KFZW RPM Axis (Editable)",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(bottom = 4.dp)
                )
                MapAxis(
                    data = editedYAxis,
                    editable = true,
                    onDataChanged = onYAxisChanged,
                    testTagPrefix = "kfzw-switch-y"
                )
                AxisSyncBanner(
                    label = "KFMIOP RPM axis was edited.",
                    mapLabel = "KFZW",
                    syncAxis = syncYAxis,
                    editedAxis = editedYAxis,
                    onApply = onApplySyncYAxis,
                    testTagPrefix = "kfzw-switch-sync-y"
                )
            }
            if (upwardExtrapolationWarning != null) {
                Spacer(modifier = Modifier.height(8.dp))
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.errorContainer,
                    modifier = Modifier.fillMaxWidth().testTag("kfzw-switch-upward-extrap-warning")
                ) {
                    Row(
                        modifier = Modifier.padding(10.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            Icons.Default.Warning,
                            contentDescription = "Warning",
                            tint = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = upwardExtrapolationWarning,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SwitchMapWriteSection(
    binLoaded: Boolean,
    binFileName: String?,
    switchMapCount: Int,
    canWrite: Boolean,
    writeTarget: WriteTarget,
    writeStatus: BinWriteStatus,
    onWriteClick: () -> Unit
) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        tonalElevation = 1.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = "Write to Binary",
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(bottom = 12.dp)
            )

            PrerequisiteRow(
                label = "BIN file",
                detail = if (binLoaded) binFileName!! else "Not loaded",
                met = binLoaded
            )

            PrerequisiteRow(
                label = "Switch maps",
                detail = if (switchMapCount > 0) "$switchMapCount map(s) configured" else "None configured",
                met = switchMapCount > 0
            )

            Spacer(modifier = Modifier.height(12.dp))

            Row(verticalAlignment = Alignment.CenterVertically) {
                Button(
                    onClick = onWriteClick,
                    enabled = canWrite && writeTarget.isWritable,
                    modifier = Modifier.testTag("kfzw-switch-write-button")
                ) {
                    Text(writeTarget.writeLabel("All Switch Maps"))
                }

                Spacer(modifier = Modifier.width(12.dp))

                WriteStatusLine(
                    status = writeStatus,
                    modifier = Modifier.testTag("kfzw-switch-write-status")
                )
            }

            WriteTargetNote(writeTarget)

            if (!canWrite) {
                Text(
                    text = when {
                        !binLoaded -> "Load a BIN file to write."
                        switchMapCount == 0 -> "Add at least one switch map above."
                        else -> "Configure all prerequisites above."
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp)
                )
            }
        }
    }
}

@Composable
private fun ScalarRescaleConfigCard(
    kfzwMapName: String?,
    onSelectKfzw: () -> Unit,
    currentMaxLoad: Double,
    targetMaxLoad: String,
    onTargetMaxLoadChange: (String) -> Unit,
    editedYAxis: Array<Array<Double>> = arrayOf(emptyArray()),
    onYAxisChanged: (Array<Array<Double>>) -> Unit = {},
    extrapolatedCount: Int = 0,
    totalCells: Int = 0
) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        tonalElevation = 2.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = "KFZW \u2014 Rescale Load Axis",
                style = MaterialTheme.typography.titleMedium
            )
            Text(
                text = "Rescale KFZW's load axis to match a new max load ceiling.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 12.dp)
            )

            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text("KFZW:", style = MaterialTheme.typography.bodyMedium)
                Text(
                    text = kfzwMapName ?: "No Definition Selected",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f)
                )
                OutlinedButton(onClick = onSelectKfzw) { Text("Select Map") }
            }

            HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("KFMIOP Value (current):", style = MaterialTheme.typography.bodySmall)
                Text(
                    "%.2f%%".format(Locale.ROOT, currentMaxLoad),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Spacer(Modifier.weight(1f))

                Text("Target Max Load:", style = MaterialTheme.typography.bodySmall)
                ParameterField(
                    value = targetMaxLoad,
                    onValueChange = onTargetMaxLoadChange,
                    label = "%",
                    tooltip = "Target max load for KFZW axis rescale. " +
                        "Defaults to the KFMIOP scalar. Increase for higher-power builds.",
                    readOnly = false,
                    textStyle = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.width(130.dp)
                )
            }

            // Y-axis (RPM) editing
            if (editedYAxis.isNotEmpty() && editedYAxis[0].isNotEmpty()) {
                HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(bottom = 4.dp)
                ) {
                    Text(
                        text = "KFZW RPM Axis (Editable)",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = "(defines the output RPM breakpoints)",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                MapAxis(
                    data = editedYAxis,
                    editable = true,
                    onDataChanged = onYAxisChanged,
                    testTagPrefix = "kfzw-output-y"
                )
            }

            // Extrapolation warning
            if (extrapolatedCount > 0) {
                Spacer(modifier = Modifier.height(8.dp))
                Surface(
                    color = MaterialTheme.colorScheme.tertiaryContainer,
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(12.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Warning,
                            contentDescription = "Extrapolation notice",
                            tint = MaterialTheme.colorScheme.onTertiaryContainer,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "$extrapolatedCount of $totalCells cells were extrapolated beyond the original axis range — edge values were held constant",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onTertiaryContainer
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ConfigurationCard(
    kfzwMapName: String?,
    kfmiopMapName: String?,
    isDs1MapSwitch: Boolean = false,
    onSelectKfzw: () -> Unit,
    onSelectKfmiop: () -> Unit,
    editedXAxis: Array<Array<Double>>,
    onXAxisChanged: (Array<Array<Double>>) -> Unit,
    editedYAxis: Array<Array<Double>> = arrayOf(emptyArray()),
    onYAxisChanged: (Array<Array<Double>>) -> Unit = {},
    pastAxisNotice: String? = null,
    upwardExtrapolationWarning: String? = null,
    syncYAxis: Array<Double>? = null,
    onApplySyncYAxis: (Array<Double>) -> Unit = {},
    syncXAxis: Array<Double>? = null,
    onApplySyncXAxis: (Array<Double>) -> Unit = {},
    stretchLoadAxis: Boolean = false,
    syncRefusal: String? = null
) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        tonalElevation = 2.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = "KFZW Calculator",
                style = MaterialTheme.typography.titleMedium
            )
            Text(
                text = "Rescale ignition timing for new load axis from KFMIOP",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 12.dp)
            )

            MapSelectorRow(
                label = "KFZW:",
                mapName = kfzwMapName,
                onSelectMap = onSelectKfzw
            )

            MapSelectorRow(
                label = "KFMIOP (X-Axis):",
                mapName = kfmiopMapName,
                onSelectMap = onSelectKfmiop
            )

            HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))

            if (editedXAxis.isNotEmpty() && editedXAxis[0].isNotEmpty()) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(bottom = 4.dp)
                ) {
                    Text(
                        text = if (isDs1MapSwitch) "KFZW Load Axis (Editable)" else "KFMIOP Load Axis (Editable)",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = "(provides the target load breakpoints for rescaling)",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                MapAxis(
                    data = editedXAxis,
                    editable = true,
                    onDataChanged = onXAxisChanged,
                    testTagPrefix = "kfzw-input-x"
                )
            }

            // Y-axis (RPM) editing
            if (editedYAxis.isNotEmpty() && editedYAxis[0].isNotEmpty()) {
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(bottom = 4.dp)
                ) {
                    Text(
                        text = "KFZW RPM Axis (Editable)",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                    Text(
                        text = "(defines the output RPM breakpoints)",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                MapAxis(
                    data = editedYAxis,
                    editable = true,
                    onDataChanged = onYAxisChanged,
                    testTagPrefix = "kfzw-output-y"
                )
            }

            // Extrapolation warning
            if (pastAxisNotice != null) {
                Spacer(modifier = Modifier.height(8.dp))
                Surface(
                    color = MaterialTheme.colorScheme.tertiaryContainer,
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(12.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Warning,
                            contentDescription = "Extrapolation notice",
                            tint = MaterialTheme.colorScheme.onTertiaryContainer,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = pastAxisNotice,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onTertiaryContainer
                        )
                    }
                }
            }
            if (upwardExtrapolationWarning != null) {
                Spacer(modifier = Modifier.height(6.dp))
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier.fillMaxWidth().testTag("kfzw-upward-extrap-warning")
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(10.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Warning,
                            contentDescription = "High ignition advance warning",
                            tint = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = upwardExtrapolationWarning,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer
                        )
                    }
                }
            }
            // Sync banner from KFMIOP — RPM axis. Apply is a direct copy, so it
            // is only offered when the breakpoint counts match (bug #15).
            AxisSyncBanner(
                label = "KFMIOP RPM axis was edited.",
                mapLabel = "KFZW",
                syncAxis = syncYAxis,
                editedAxis = editedYAxis,
                onApply = onApplySyncYAxis,
                testTagPrefix = "kfzw-sync-y",
                refusal = syncRefusal
            )

            // Sync banner from KFMIOP — Load axis. On MED17 the counts differ
            // (KFMIOP 14 vs KFZW 16) and KFZW's axis is shared by dozens of
            // other maps, so the banner is reference-only there (bug #15).
            // Other platforms keep the stretch (ME7 551M: KFMIOP 11 vs KFZW 12).
            AxisSyncBanner(
                label = "KFMIOP load axis was recalculated.",
                mapLabel = "KFZW",
                syncAxis = syncXAxis,
                editedAxis = editedXAxis,
                onApply = onApplySyncXAxis,
                testTagPrefix = "kfzw-sync-x",
                stretchWhenSizesDiffer = stretchLoadAxis,
                refusal = syncRefusal
            )
        }
    }
}

/**
 * Banner shown when KFMIOP emitted an axis edit. When the breakpoint counts
 * match the consumer's native axis, Apply copies it directly (ME7 shared
 * storage keeps working). When they differ, Apply is offered only where the
 * caller can stretch the native axis instead ([stretchWhenSizesDiffer]: the
 * load axis off MED17, unchanged from before bug #15); otherwise the KFMIOP
 * axis is shown as a read-only reference (MED17 load axis, and any RPM
 * mismatch, which the writer always refused). A non-null [refusal] means the
 * synced axis cannot be trusted: the banner gives that reason and no Apply.
 */
@Composable
internal fun AxisSyncBanner(
    label: String,
    mapLabel: String,
    syncAxis: Array<Double>?,
    editedAxis: Array<Array<Double>>,
    onApply: (Array<Double>) -> Unit,
    testTagPrefix: String,
    stretchWhenSizesDiffer: Boolean = false,
    refusal: String? = null
) {
    if (syncAxis == null || syncAxis.isEmpty() ||
        editedAxis.isEmpty() || editedAxis[0].isEmpty() ||
        syncAxis.contentEquals(editedAxis[0])
    ) return

    val applicable = refusal == null && (stretchWhenSizesDiffer || syncAxis.size == editedAxis[0].size)
    Spacer(modifier = Modifier.height(8.dp))
    Surface(
        color = MaterialTheme.colorScheme.tertiaryContainer,
        shape = MaterialTheme.shapes.small,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                    modifier = Modifier.weight(1f)
                )
                if (applicable) {
                    TextButton(
                        onClick = { onApply(syncAxis) },
                        modifier = Modifier.testTag("$testTagPrefix-apply")
                    ) {
                        Text("Apply to $mapLabel")
                    }
                }
            }
            if (refusal != null) {
                Text(
                    text = refusal,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                    modifier = Modifier.testTag("$testTagPrefix-kp-refused")
                )
            } else if (!applicable) {
                Text(
                    text = "Reference only — KFMIOP has ${syncAxis.size} breakpoints but this " +
                        "ECU's $mapLabel keeps its own ${editedAxis[0].size}-point axis: " +
                        syncAxis.joinToString(", ") { "%.2f".format(Locale.ROOT, it) },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                    modifier = Modifier.testTag("$testTagPrefix-reference")
                )
            }
        }
    }
}

@Composable
private fun MapSelectorRow(
    label: String,
    mapName: String?,
    onSelectMap: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium
        )
        Text(
            text = mapName ?: "No Definition Selected",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f)
        )
        OutlinedButton(onClick = onSelectMap) {
            Text("Select Map")
        }
    }
}

@Composable
private fun ComparisonArea(
    modifier: Modifier = Modifier,
    selectedTab: Int,
    onTabSelected: (Int) -> Unit,
    editedInputMap: Map3d?,
    onInputMapChanged: (Map3d) -> Unit,
    onMapPasted: ((Map3d) -> String?)? = null,
    originalKfzw: Map3d?,
    outputKfzw: Map3d?,
    toolLogs: ToolLogs? = null,
    knockOverlay: KfzwKnockOverlayResult? = null,
    knockMarginFactor: Double = 1.0,
    onKnockMarginFactorChange: (Double) -> Unit = {},
    knockAppliedNote: String? = null,
    onApplyKnockRetard: () -> Unit = {}
) {
    val knockLabel = if (knockOverlay != null && knockOverlay.affectedCellCount > 0) {
        "Knock (${knockOverlay.affectedCellCount})"
    } else {
        "Knock"
    }
    Column(modifier = modifier) {
        PrimaryTabRow(selectedTabIndex = selectedTab) {
            Tab(
                selected = selectedTab == 0,
                onClick = { onTabSelected(0) },
                text = { Text("KFZW (Input)", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) }
            )
            Tab(
                selected = selectedTab == 1,
                onClick = { onTabSelected(1) },
                text = { Text("KFZW (Comparison)", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) }
            )
            Tab(
                selected = selectedTab == 2,
                onClick = { onTabSelected(2) },
                text = { Text("Charts", maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis) }
            )
            Tab(
                selected = selectedTab == 3,
                onClick = { onTabSelected(3) },
                modifier = Modifier.testTag("kfzw-tab-knock-overlay"),
                text = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Text(knockLabel, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                        StabilityBadge(StabilityLevel.BETA, compact = true)
                    }
                }
            )
        }

        when (selectedTab) {
            0 -> EditableInputSection(
                editedInputMap = editedInputMap,
                onInputMapChanged = onInputMapChanged,
                onMapPasted = onMapPasted,
                knockOverlay = knockOverlay,
                modifier = Modifier.fillMaxWidth().weight(1f)
            )
            1 -> SideBySideTables(
                originalKfzw = originalKfzw,
                calculatedKfzw = outputKfzw,
                modifier = Modifier.fillMaxWidth().weight(1f)
            )
            2 -> Column(modifier = Modifier.fillMaxWidth().weight(1f)) {
                Text(
                    "Chart Guide: Contours map ignition advance (°BTDC) across RPM × Load — look for smooth downward slope as load rises (no sudden ridges or timing jumps in extrapolated high-load columns). " +
                        "The delta plot highlights exactly where axis rescaling shifted timing relative to the original map.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(vertical = 4.dp).testTag("kfzw-chart-guide")
                )
                TimingCharts(
                    originalMap = originalKfzw,
                    calculatedMap = outputKfzw,
                    modifier = Modifier.fillMaxWidth().weight(1f)
                )
            }
            3 -> KnockOverlaySection(
                toolLogs = toolLogs,
                knockOverlay = knockOverlay,
                knockMarginFactor = knockMarginFactor,
                onKnockMarginFactorChange = onKnockMarginFactorChange,
                knockAppliedNote = knockAppliedNote,
                onApplyKnockRetard = onApplyKnockRetard,
                modifier = Modifier.fillMaxWidth().weight(1f)
            )
        }
    }
}

@Composable
private fun KnockOverlaySection(
    toolLogs: ToolLogs?,
    knockOverlay: KfzwKnockOverlayResult?,
    knockMarginFactor: Double,
    onKnockMarginFactorChange: (Double) -> Unit,
    knockAppliedNote: String?,
    onApplyKnockRetard: () -> Unit,
    modifier: Modifier = Modifier
) {
    val tq = TqTheme.colors
    Column(
        modifier = modifier.padding(top = 6.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (toolLogs != null) {
                ToolLogsBar(logs = toolLogs, facts = null, modifier = Modifier.weight(1f))
            } else {
                Text(
                    "Open a car project with ME7/MED17 logs to project knock retard onto KFZW.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f)
                )
            }
            FilterChip(
                selected = knockMarginFactor <= 1.05,
                onClick = { onKnockMarginFactorChange(1.0) },
                label = { Text("1.0× KR", style = MaterialTheme.typography.labelSmall) },
                modifier = Modifier.testTag("kfzw-knock-margin-1x")
            )
            FilterChip(
                selected = knockMarginFactor > 1.05,
                onClick = { onKnockMarginFactorChange(1.25) },
                label = { Text("1.25× Safe", style = MaterialTheme.typography.labelSmall) },
                modifier = Modifier.testTag("kfzw-knock-margin-125x")
            )
            Button(
                onClick = onApplyKnockRetard,
                enabled = knockOverlay != null && knockOverlay.affectedCellCount > 0,
                modifier = Modifier.testTag("kfzw-apply-knock-retard")
            ) {
                Text("Apply Safe Knock Retard")
            }
        }

        Text(
            "Beta: verify affected cells against fuel quality, IAT, and mechanical noise before writing, and confirm knock-free pulls on a fresh log.",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.tertiary,
            modifier = Modifier.testTag("kfzw-knock-beta-note")
        )

        if (knockAppliedNote != null) {
            Text(
                text = knockAppliedNote,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.testTag("kfzw-knock-applied-status")
            )
        }

        if (knockOverlay == null || knockOverlay.totalSamples == 0) {
            Text(
                "No knock-retard samples loaded yet. Import logs with dwkrz_0..5 / dwkrz_1..6 (ME7) or wkrv / wkrv_2..5 (MED17).",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("kfzw-knock-empty")
            )
        } else {
            Text(
                String.format(
                    Locale.ROOT,
                    "Scanned %,d samples (≥40%% load) · %,d knock events · Peak KR %.2f° · %d affected cell(s) — Green = knock-free logged, Amber = 0.75–2.25° KR, Red = ≥3.0° KR",
                    knockOverlay.totalSamples,
                    knockOverlay.knockEventSamples,
                    knockOverlay.maxKrObservedDeg,
                    knockOverlay.affectedCellCount
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("kfzw-knock-summary")
            )
            Box(modifier = Modifier.fillMaxSize()) {
                MapTable(
                    map = knockOverlay.toMaxKrMap3d(),
                    editable = false,
                    testTagPrefix = "kfzw-knock-grid",
                    cellColorProvider = { r, c ->
                        val cell = knockOverlay.cells.getOrNull(r)?.getOrNull(c)
                        when {
                            cell == null || cell.sampleCount == 0 -> null
                            cell.maxKrDeg >= 3.0 -> tq.coral.copy(alpha = 0.35f)
                            cell.maxKrDeg >= KfzwKnockOverlay.DEFAULT_KNOCK_THRESHOLD_DEG -> tq.amber.copy(alpha = 0.30f)
                            else -> tq.lime.copy(alpha = 0.14f)
                        }
                    }
                )
            }
        }
    }
}

@Composable
private fun EditableInputSection(
    editedInputMap: Map3d?,
    onInputMapChanged: (Map3d) -> Unit,
    onMapPasted: ((Map3d) -> String?)? = null,
    knockOverlay: KfzwKnockOverlayResult? = null,
    modifier: Modifier = Modifier
) {
    val tq = TqTheme.colors
    Column(modifier = modifier) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.padding(vertical = 4.dp)
        ) {
            Text(
                text = "KFZW Values",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                text = "Edit values to adjust the interpolation.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (editedInputMap != null) {
            Box(modifier = Modifier.fillMaxSize()) {
                MapTable(
                    map = editedInputMap,
                    editable = true,
                    onMapChanged = onInputMapChanged,
                    onMapPasted = onMapPasted,
                    testTagPrefix = "kfzw-input",
                    cellColorProvider = if (knockOverlay != null && knockOverlay.affectedCellCount > 0) {
                        { r, c ->
                            val kr = knockOverlay.cells.getOrNull(r)?.getOrNull(c)?.maxKrDeg ?: 0.0
                            when {
                                kr >= 3.0 -> tq.coral.copy(alpha = 0.30f)
                                kr >= KfzwKnockOverlay.DEFAULT_KNOCK_THRESHOLD_DEG -> tq.amber.copy(alpha = 0.24f)
                                else -> null
                            }
                        }
                    } else null
                )
            }
        } else {
            Text("No map loaded", style = MaterialTheme.typography.bodyMedium)
        }
    }
}

@Composable
private fun SideBySideTables(
    originalKfzw: Map3d?,
    calculatedKfzw: Map3d?,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Column(modifier = Modifier.weight(1f).fillMaxHeight()) {
            Text(
                text = "KFZW (Original)",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 4.dp)
            )
            if (originalKfzw != null) {
                Box(modifier = Modifier.fillMaxSize()) {
                    MapTable(
                        map = originalKfzw,
                        editable = false,
                        testTagPrefix = "kfzw-original"
                    )
                }
            } else {
                Text("No map loaded", style = MaterialTheme.typography.bodyMedium)
            }
        }

        Column(modifier = Modifier.weight(1f).fillMaxHeight()) {
            Text(
                text = "KFZW (Calculated)",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(vertical = 4.dp)
            )
            if (calculatedKfzw != null) {
                Box(modifier = Modifier.fillMaxSize()) {
                    MapTable(
                        map = calculatedKfzw,
                        editable = false,
                        testTagPrefix = "kfzw-calculated"
                    )
                }
            } else {
                Text("No data", style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

@Composable
private fun WriteToBinarySection(
    binLoaded: Boolean,
    binFileName: String?,
    kfzwMapConfigured: Boolean,
    kfzwMapName: String?,
    kfmiopMapConfigured: Boolean,
    kfmiopMapName: String?,
    canWrite: Boolean,
    writeTarget: WriteTarget,
    writeStatus: BinWriteStatus,
    onWriteClick: () -> Unit
) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        tonalElevation = 1.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = "Write to Binary",
                style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(bottom = 12.dp)
            )

            PrerequisiteRow(
                label = "BIN file",
                detail = if (binLoaded) binFileName!! else "Not loaded",
                met = binLoaded
            )

            PrerequisiteRow(
                label = "KFZW map",
                detail = if (kfzwMapConfigured) kfzwMapName!! else "Not configured",
                met = kfzwMapConfigured
            )

            PrerequisiteRow(
                label = "KFMIOP map",
                detail = if (kfmiopMapConfigured) kfmiopMapName!! else "Not configured",
                met = kfmiopMapConfigured
            )

            Spacer(modifier = Modifier.height(12.dp))

            Row(verticalAlignment = Alignment.CenterVertically) {
                Button(
                    onClick = onWriteClick,
                    enabled = canWrite && writeTarget.isWritable,
                    modifier = Modifier.testTag("kfzw-write-button")
                ) {
                    Text(writeTarget.writeLabel("KFZW"))
                }

                Spacer(modifier = Modifier.width(12.dp))

                Column(modifier = Modifier.weight(1f)) {
                    WriteStatusLine(
                        status = writeStatus,
                        modifier = Modifier.testTag("kfzw-write-status"),
                        maxErrorLines = if (writeTarget.isWritable) Int.MAX_VALUE else 2
                    )
                    WriteTargetNote(writeTarget, topPadding = 0.dp, maxLines = 1)
                }
            }

            if (!canWrite) {
                val message = when {
                    !binLoaded && !kfzwMapConfigured && !kfmiopMapConfigured ->
                        "Load a BIN file and select both KFZW and KFMIOP map definitions."
                    !binLoaded -> "Load a BIN file to write."
                    !kfzwMapConfigured && !kfmiopMapConfigured ->
                        "Select both KFZW and KFMIOP map definitions above."
                    !kfzwMapConfigured -> "Select the KFZW map definition above."
                    !kfmiopMapConfigured -> "Select the KFMIOP map definition above."
                    else -> "Configure all prerequisites above."
                }
                Text(
                    text = message,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp)
                )
            }
        }
    }
}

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
