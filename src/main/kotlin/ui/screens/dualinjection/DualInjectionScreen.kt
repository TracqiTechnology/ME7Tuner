package ui.screens.dualinjection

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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import data.project.draft.WriteTarget
import di.rememberDualInjectionViewModel
import domain.math.map.Map3d
import domain.model.pfi.InjectorStatus
import domain.model.pfi.PfiShareCalculator
import domain.model.presets.InjectorPresets
import domain.model.presets.InjectorType
import domain.port.BinWriteOutcome
import kotlinx.coroutines.delay
import ui.components.BinWriteStatus
import ui.components.MapTable
import ui.components.WriteStatusLine
import ui.components.WriteTargetNote
import ui.components.isWritable
import ui.components.rememberWriteTarget
import ui.components.writeLabel
import ui.screens.logs.LogTool
import ui.screens.logs.ToolLogsBar
import ui.screens.logs.rememberToolLogs
import ui.theme.TqTheme
import java.io.File
import java.util.Locale

/**
 * MED17-only screen for dual injection (port + direct) calibration.
 *
 * Three tabs:
 * 1. Port Injector Scaling — KRKTE_PFI ratio calculator + TVUB_PFI dead time
 * 2. Direct Injector Scaling — KRKTE_GDI ratio calculator
 * 3. Split Calculator — port vs DI fuel share at given load/RPM
 */
@Composable
fun DualInjectionScreen(
    initialTab: Int = 0,
    initialKrktePfi: String? = null,
    initialKrkteGdi: String? = null,
    preloadedPfiLogFile: File? = null,
    viewModel: DualInjectionViewModel? = null
) {
    val vm = viewModel ?: rememberDualInjectionViewModel()
    val state by vm.uiState.collectAsState()
    val writeTarget = rememberWriteTarget()

    var selectedTab by remember { mutableStateOf(initialTab) }
    val tabTitles = listOf("Port Injector", "Direct Injector", "Split Calculator")

    // Compose-clock 3-second auto-dismiss for write-success banners
    LaunchedEffect(state.port.writeOutcome) {
        if (state.port.writeOutcome is BinWriteOutcome.Success) { delay(3000); vm.clearPortWriteSuccess() }
    }
    LaunchedEffect(state.port.ds1WriteOutcome) {
        if (state.port.ds1WriteOutcome is BinWriteOutcome.Success) { delay(3000); vm.clearPortDs1WriteSuccess() }
    }
    LaunchedEffect(state.port.tvubWriteOutcome) {
        if (state.port.tvubWriteOutcome is BinWriteOutcome.Success) { delay(3000); vm.clearPortTvubWriteSuccess() }
    }
    LaunchedEffect(state.direct.writeOutcome) {
        if (state.direct.writeOutcome is BinWriteOutcome.Success) { delay(3000); vm.clearDirectWriteSuccess() }
    }
    LaunchedEffect(state.direct.ds1WriteOutcome) {
        if (state.direct.ds1WriteOutcome is BinWriteOutcome.Success) { delay(3000); vm.clearDirectDs1WriteSuccess() }
    }
    LaunchedEffect(state.split.splitWriteOutcome) {
        if (state.split.splitWriteOutcome is BinWriteOutcome.Success) { delay(3000); vm.clearSplitWriteSuccess() }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        PrimaryTabRow(selectedTabIndex = selectedTab) {
            tabTitles.forEachIndexed { index, title ->
                Tab(
                    selected = selectedTab == index,
                    onClick = { selectedTab = index },
                    text = { Text(title) }
                )
            }
        }

        when (selectedTab) {
            0 -> PortInjectorTab(state = state, writeTarget = writeTarget, vm = vm)
            1 -> DirectInjectorTab(state = state, writeTarget = writeTarget, vm = vm)
            2 -> SplitCalculatorTab(
                state = state,
                writeTarget = writeTarget,
                initialKrktePfi = initialKrktePfi,
                initialKrkteGdi = initialKrkteGdi,
                preloadedPfiLogFile = preloadedPfiLogFile,
                vm = vm
            )
        }
    }

    state.pendingWrite?.let { pending ->
        AlertDialog(
            onDismissRequest = { vm.dismissWrite() },
            title = { Text(pending.title) },
            text = { Text(pending.message) },
            confirmButton = {
                TextButton(
                    modifier = Modifier.testTag("write-confirm-yes"),
                    onClick = { vm.confirmWrite() }
                ) { Text("Yes") }
            },
            dismissButton = {
                TextButton(onClick = { vm.dismissWrite() }) { Text("No") }
            }
        )
    }
}

private fun BinWriteOutcome?.toWriteStatus(): BinWriteStatus = when (this) {
    null -> BinWriteStatus.Idle
    is BinWriteOutcome.Success -> BinWriteStatus.Success
    is BinWriteOutcome.Error -> BinWriteStatus.Error(message)
}

// ── Port Injector Scaling Tab ─────────────────────────────────────────

@Composable
private fun PortInjectorTab(
    state: DualInjectionUiState,
    writeTarget: WriteTarget,
    vm: DualInjectionViewModel
) {
    val scrollState = rememberScrollState()
    val port = state.port

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Surface(
            shape = MaterialTheme.shapes.medium,
            tonalElevation = 1.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("Port Injector (PFI) Scaling", style = MaterialTheme.typography.titleMedium)
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    "MED17 2.5T dual-fuel: port injectors deliver fuel into the intake manifold. " +
                        "Compute KRKATE_PFI scale factor when upgrading port injectors.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    "te_pfi = rk_w × KRKATE_PFI × portShare + TVUB_PFI(ubat)",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace
                )
            }
        }

        // Old injector
        Surface(
            shape = MaterialTheme.shapes.medium,
            tonalElevation = 1.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Stock Port Injector", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    var pfiPresetExpanded by remember { mutableStateOf(false) }
                    Box {
                        OutlinedButton(onClick = { pfiPresetExpanded = true }) { Text("Presets") }
                        DropdownMenu(expanded = pfiPresetExpanded, onDismissRequest = { pfiPresetExpanded = false }) {
                            InjectorPresets.engines.forEach { engine ->
                                val presets = InjectorPresets.byEngineAndType(engine, InjectorType.PFI)
                                if (presets.isNotEmpty()) {
                                    DropdownMenuItem(text = { Text(engine, fontWeight = FontWeight.Bold) }, onClick = {}, enabled = false)
                                    presets.forEach { preset ->
                                        DropdownMenuItem(
                                            text = { Text("  ${preset.name} (${preset.flowRateCcPerMin} cc/min @ ${preset.fuelPressureBar} bar gauge)") },
                                            onClick = {
                                                vm.applyPortPreset(preset.flowRateCcPerMin, preset.fuelPressureBar)
                                                pfiPresetExpanded = false
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedTextField(value = port.oldFlowRate, onValueChange = { vm.updatePortOldFlowRate(it) }, label = { Text("Flow Rate (cc/min)") }, modifier = Modifier.weight(1f), singleLine = true)
                    OutlinedTextField(value = port.oldPressure, onValueChange = { vm.updatePortOldPressure(it) }, label = { Text("Fuel Pressure (bar, gauge)") }, modifier = Modifier.weight(1f), singleLine = true)
                    OutlinedTextField(value = port.oldDeadTime, onValueChange = { vm.updatePortOldDeadTime(it) }, label = { Text("Dead Time @ 14V (ms)") }, modifier = Modifier.weight(1f), singleLine = true)
                }
            }
        }

        // New injector
        Surface(
            shape = MaterialTheme.shapes.medium,
            tonalElevation = 1.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("New Port Injector", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                Spacer(modifier = Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedTextField(value = port.newFlowRate, onValueChange = { vm.updatePortNewFlowRate(it) }, label = { Text("Flow Rate (cc/min)") }, modifier = Modifier.weight(1f), singleLine = true)
                    OutlinedTextField(value = port.newPressure, onValueChange = { vm.updatePortNewPressure(it) }, label = { Text("Fuel Pressure (bar, gauge)") }, modifier = Modifier.weight(1f), singleLine = true)
                    OutlinedTextField(value = port.newDeadTime, onValueChange = { vm.updatePortNewDeadTime(it) }, label = { Text("Dead Time @ 14V (ms)") }, modifier = Modifier.weight(1f), singleLine = true)
                }
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedTextField(
                    value = port.newTvubPairs,
                    onValueChange = { vm.updatePortNewTvubPairs(it) },
                    label = { Text("TVUB_PFI Voltage Table (optional, e.g. 8:1.8, 12:1.0, 14:0.78)") },
                    modifier = Modifier.fillMaxWidth().testTag("dual-injection-tvub-pairs"),
                    singleLine = true
                )
            }
        }

        // Calculate button
        Button(onClick = { vm.calculatePortScaling() }) {
            Text("Calculate Port KRKATE Scale Factor")
        }
        port.errorMessage?.let {
            Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
        port.scalingResult?.let { result ->
            Surface(
                shape = MaterialTheme.shapes.medium,
                tonalElevation = 2.dp,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("Result", style = MaterialTheme.typography.titleSmall)
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        "KRKATE_PFI scale factor: %.6f".format(Locale.ROOT, result.scaleFactor),
                        style = MaterialTheme.typography.bodyMedium,
                        fontFamily = FontFamily.Monospace
                    )
                    val cur = port.currentKrktePfi
                    if (cur != null) {
                        val newValue = cur * result.scaleFactor
                        Text(
                            "Current KRKATE_PFI: %.6f  →  New: %.6f".format(Locale.ROOT, cur, newValue),
                            style = MaterialTheme.typography.bodyMedium,
                            fontFamily = FontFamily.Monospace
                        )
                    } else {
                        Text(
                            "KRKATE_PFI_new = KRKATE_PFI_old × %.6f".format(Locale.ROOT, result.scaleFactor),
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                    if (result.warnings.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(8.dp))
                        result.warnings.forEach { warning ->
                            Text(warning, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }

        // Write to Binary
        Surface(
            shape = MaterialTheme.shapes.medium,
            tonalElevation = 1.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("Write to Binary", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(bottom = 12.dp))

                WritePfiPrerequisiteRow("BIN file", if (state.binLoaded) state.binFileName!! else "Not loaded", state.binLoaded)
                WritePfiPrerequisiteRow("KRKATE_PFI map", if (port.pfiMapConfigured) port.pfiMap!!.first.tableName else "Not configured", port.pfiMapConfigured)
                WritePfiPrerequisiteRow("Scale factor", if (port.scalingResult != null) "%.6f".format(Locale.ROOT, port.scalingResult.scaleFactor) else "Not calculated", port.scalingResult != null)
                if (port.currentKrktePfi != null) {
                    Text(
                        "KRKATE_PFI in BIN: %.6f ms/%%".format(Locale.ROOT, port.currentKrktePfi),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(top = 4.dp).testTag("dual-injection-pfi-current")
                    )
                }

                Spacer(modifier = Modifier.height(12.dp))

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Button(
                        onClick = { vm.requestPortKrkteWrite(writeTarget) },
                        enabled = state.canWritePortKrkte && writeTarget.isWritable
                    ) {
                        Text(writeTarget.writeLabel("KRKATE_PFI"))
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    WriteStatusLine(
                        status = port.writeOutcome.toWriteStatus(),
                        modifier = Modifier.testTag("dual-injection-write-status")
                    )
                }
                WriteTargetNote(writeTarget)

                if (port.ds1Slots.hasSlots) {
                    HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp))
                    Text(
                        "DS1 Map-Switch KRKATE_PFI Slots (${port.ds1Slots.totalCount} detected: " +
                            "${port.ds1Slots.gasolineSlots.size} Gasoline + ${port.ds1Slots.ethanolSlots.size} Ethanol)",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        "On DS1, map-switch KRKATE_PFI scalars overwrite the native scalar. Each slot scales " +
                            "from its own current BIN value × scaleFactor, preserving E0 vs E100 ratios.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 2.dp, bottom = 6.dp)
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = port.ds1Scope == Ds1KrkateSlotScope.ALL_GASOLINE,
                            onClick = { vm.setPortDs1Scope(Ds1KrkateSlotScope.ALL_GASOLINE) },
                            label = { Text("Gasoline (${port.ds1Slots.gasolineSlots.size})") },
                            modifier = Modifier.testTag("dual-injection-pfi-ds1-scope-gas")
                        )
                        FilterChip(
                            selected = port.ds1Scope == Ds1KrkateSlotScope.ALL_ETHANOL,
                            onClick = { vm.setPortDs1Scope(Ds1KrkateSlotScope.ALL_ETHANOL) },
                            label = { Text("Ethanol (${port.ds1Slots.ethanolSlots.size})") },
                            modifier = Modifier.testTag("dual-injection-pfi-ds1-scope-eth")
                        )
                        FilterChip(
                            selected = port.ds1Scope == Ds1KrkateSlotScope.ALL_SWITCH_AND_NATIVE,
                            onClick = { vm.setPortDs1Scope(Ds1KrkateSlotScope.ALL_SWITCH_AND_NATIVE) },
                            label = { Text("All Slots + Native (${port.ds1TargetCount})") },
                            modifier = Modifier.testTag("dual-injection-pfi-ds1-scope-all")
                        )
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        OutlinedButton(
                            onClick = { vm.requestPortDs1Write(writeTarget) },
                            enabled = state.binLoaded && port.scalingResult != null && port.ds1TargetCount > 0 && writeTarget.isWritable,
                            modifier = Modifier.testTag("dual-injection-pfi-write-ds1")
                        ) {
                            Text(writeTarget.writeLabel("DS1 KRKATE_PFI (${port.ds1TargetCount})"))
                        }
                        WriteStatusLine(
                            status = port.ds1WriteOutcome.toWriteStatus(),
                            modifier = Modifier.testTag("dual-injection-pfi-ds1-status")
                        )
                    }
                }

                if (port.tvubResult != null && port.tvubPfiMap != null) {
                    HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp))
                    Text(
                        "TVUB_PFI table in BIN: ${port.tvubPfiMap.first.tableName}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Button(
                            onClick = { vm.requestPortTvubWrite(writeTarget) },
                            enabled = state.binLoaded && writeTarget.isWritable,
                            modifier = Modifier.testTag("dual-injection-write-tvub")
                        ) {
                            Text(writeTarget.writeLabel("TVUB_PFI"))
                        }
                        WriteStatusLine(
                            status = port.tvubWriteOutcome.toWriteStatus(),
                            modifier = Modifier.testTag("dual-injection-tvub-write-status")
                        )
                    }
                }

                if (!state.canWritePortKrkte) {
                    val message = when {
                        !state.binLoaded -> "Load a BIN file to write."
                        !port.pfiMapConfigured -> "Configure the KRKATE_PFI map definition in the Configuration screen."
                        port.scalingResult == null -> "Calculate a scale factor first."
                        else -> ""
                    }
                    if (message.isNotEmpty()) {
                        Text(message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun WritePfiPrerequisiteRow(label: String, detail: String, met: Boolean) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = if (met) Icons.Default.Check else Icons.Default.Warning,
            contentDescription = if (met) "Ready" else "Not ready",
            tint = if (met) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.error,
            modifier = Modifier.size(16.dp)
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text("$label:", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.width(100.dp))
        Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

// ── Direct Injector Scaling Tab ───────────────────────────────────────

@Composable
private fun DirectInjectorTab(
    state: DualInjectionUiState,
    writeTarget: WriteTarget,
    vm: DualInjectionViewModel
) {
    val scrollState = rememberScrollState()
    val direct = state.direct

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        Surface(
            shape = MaterialTheme.shapes.medium,
            tonalElevation = 1.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("Direct Injector (GDI) Scaling", style = MaterialTheme.typography.titleMedium)
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    "MED17 2.5T dual-fuel: direct injectors deliver fuel into the combustion chamber " +
                        "at high pressure (nominal 240 bar abs at full load). Compute KRKATE_GDI scale factor when upgrading DI injectors.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    "te_gdi = rk_w × KRKATE_GDI × (1 − portShare)",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    "Note: DI dead time (TVUB_GDI) is not tunable on MED17. " +
                        "The DI driver firmware handles injector timing internally.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.tertiary
                )
            }
        }

        // Old DI injector
        Surface(
            shape = MaterialTheme.shapes.medium,
            tonalElevation = 1.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Stock Direct Injector", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    var gdiPresetExpanded by remember { mutableStateOf(false) }
                    Box {
                        OutlinedButton(onClick = { gdiPresetExpanded = true }) { Text("Presets") }
                        DropdownMenu(expanded = gdiPresetExpanded, onDismissRequest = { gdiPresetExpanded = false }) {
                            InjectorPresets.engines.forEach { engine ->
                                val presets = InjectorPresets.byEngineAndType(engine, InjectorType.GDI)
                                if (presets.isNotEmpty()) {
                                    DropdownMenuItem(text = { Text(engine, fontWeight = FontWeight.Bold) }, onClick = {}, enabled = false)
                                    presets.forEach { preset ->
                                        DropdownMenuItem(
                                            text = { Text("  ${preset.name} (${preset.flowRateCcPerMin} cc/min @ ${preset.fuelPressureBar} bar abs)") },
                                            onClick = {
                                                vm.applyDirectPreset(preset.flowRateCcPerMin, preset.fuelPressureBar)
                                                gdiPresetExpanded = false
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedTextField(value = direct.oldFlowRate, onValueChange = { vm.updateDirectOldFlowRate(it) }, label = { Text("Flow Rate (cc/min)") }, modifier = Modifier.weight(1f), singleLine = true)
                    OutlinedTextField(value = direct.oldPressure, onValueChange = { vm.updateDirectOldPressure(it) }, label = { Text("Fuel Pressure (bar, absolute)") }, modifier = Modifier.weight(1f), singleLine = true)
                }
            }
        }

        // New DI injector
        Surface(
            shape = MaterialTheme.shapes.medium,
            tonalElevation = 1.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("New Direct Injector", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                Spacer(modifier = Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedTextField(value = direct.newFlowRate, onValueChange = { vm.updateDirectNewFlowRate(it) }, label = { Text("Flow Rate (cc/min)") }, modifier = Modifier.weight(1f), singleLine = true)
                    OutlinedTextField(value = direct.newPressure, onValueChange = { vm.updateDirectNewPressure(it) }, label = { Text("Fuel Pressure (bar, absolute)") }, modifier = Modifier.weight(1f), singleLine = true)
                }
            }
        }

        // Calculate
        Button(onClick = { vm.calculateDirectScaling() }) {
            Text("Calculate DI KRKATE Scale Factor")
        }

        direct.errorMessage?.let {
            Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
        direct.scalingResult?.let { result ->
            Surface(
                shape = MaterialTheme.shapes.medium,
                tonalElevation = 2.dp,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("Result", style = MaterialTheme.typography.titleSmall)
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        "KRKATE_GDI scale factor: %.6f".format(Locale.ROOT, result.scaleFactor),
                        style = MaterialTheme.typography.bodyMedium,
                        fontFamily = FontFamily.Monospace
                    )
                    val cur = direct.currentKrkteGdi
                    if (cur != null) {
                        val newValue = cur * result.scaleFactor
                        Text(
                            "Current KRKATE_GDI: %.6f  →  New: %.6f".format(Locale.ROOT, cur, newValue),
                            style = MaterialTheme.typography.bodyMedium,
                            fontFamily = FontFamily.Monospace
                        )
                    } else {
                        Text(
                            "KRKATE_GDI_new = KRKATE_GDI_old × %.6f".format(Locale.ROOT, result.scaleFactor),
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                    if (result.warnings.isNotEmpty()) {
                        Spacer(modifier = Modifier.height(8.dp))
                        result.warnings.forEach { warning ->
                            Text(warning, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        }

        // Write to Binary
        Surface(
            shape = MaterialTheme.shapes.medium,
            tonalElevation = 1.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("Write to Binary", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(bottom = 12.dp))

                WritePfiPrerequisiteRow("BIN file", if (state.binLoaded) state.binFileName!! else "Not loaded", state.binLoaded)
                WritePfiPrerequisiteRow("KRKATE_GDI map", if (direct.gdiMapConfigured) direct.gdiMap!!.first.tableName else "Not configured", direct.gdiMapConfigured)
                WritePfiPrerequisiteRow("Scale factor", if (direct.scalingResult != null) "%.6f".format(Locale.ROOT, direct.scalingResult.scaleFactor) else "Not calculated", direct.scalingResult != null)
                if (direct.currentKrkteGdi != null) {
                    Text(
                        "KRKATE_GDI in BIN: %.6f ms/%%".format(Locale.ROOT, direct.currentKrkteGdi),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(top = 4.dp).testTag("dual-injection-gdi-current")
                    )
                }

                Spacer(modifier = Modifier.height(12.dp))

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Button(
                        onClick = { vm.requestDirectKrkteWrite(writeTarget) },
                        enabled = state.canWriteDirectKrkte && writeTarget.isWritable
                    ) {
                        Text(writeTarget.writeLabel("KRKATE_GDI"))
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    WriteStatusLine(
                        status = direct.writeOutcome.toWriteStatus(),
                        modifier = Modifier.testTag("dual-injection-write-status")
                    )
                }
                WriteTargetNote(writeTarget)

                if (direct.ds1Slots.hasSlots) {
                    HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp))
                    Text(
                        "DS1 Map-Switch KRKATE_GDI Slots (${direct.ds1Slots.totalCount} detected: " +
                            "${direct.ds1Slots.gasolineSlots.size} Gasoline + ${direct.ds1Slots.ethanolSlots.size} Ethanol)",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        "On DS1, map-switch KRKATE_GDI scalars overwrite the native scalar. Each slot scales " +
                            "from its own current BIN value × scaleFactor, preserving E0 vs E100 ratios.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 2.dp, bottom = 6.dp)
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = direct.ds1Scope == Ds1KrkateSlotScope.ALL_GASOLINE,
                            onClick = { vm.setDirectDs1Scope(Ds1KrkateSlotScope.ALL_GASOLINE) },
                            label = { Text("Gasoline (${direct.ds1Slots.gasolineSlots.size})") },
                            modifier = Modifier.testTag("dual-injection-gdi-ds1-scope-gas")
                        )
                        FilterChip(
                            selected = direct.ds1Scope == Ds1KrkateSlotScope.ALL_ETHANOL,
                            onClick = { vm.setDirectDs1Scope(Ds1KrkateSlotScope.ALL_ETHANOL) },
                            label = { Text("Ethanol (${direct.ds1Slots.ethanolSlots.size})") },
                            modifier = Modifier.testTag("dual-injection-gdi-ds1-scope-eth")
                        )
                        FilterChip(
                            selected = direct.ds1Scope == Ds1KrkateSlotScope.ALL_SWITCH_AND_NATIVE,
                            onClick = { vm.setDirectDs1Scope(Ds1KrkateSlotScope.ALL_SWITCH_AND_NATIVE) },
                            label = { Text("All Slots + Native (${direct.ds1TargetCount})") },
                            modifier = Modifier.testTag("dual-injection-gdi-ds1-scope-all")
                        )
                    }
                    Spacer(modifier = Modifier.height(6.dp))
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        OutlinedButton(
                            onClick = { vm.requestDirectDs1Write(writeTarget) },
                            enabled = state.binLoaded && direct.scalingResult != null && direct.ds1TargetCount > 0 && writeTarget.isWritable,
                            modifier = Modifier.testTag("dual-injection-gdi-write-ds1")
                        ) {
                            Text(writeTarget.writeLabel("DS1 KRKATE_GDI (${direct.ds1TargetCount})"))
                        }
                        WriteStatusLine(
                            status = direct.ds1WriteOutcome.toWriteStatus(),
                            modifier = Modifier.testTag("dual-injection-gdi-ds1-status")
                        )
                    }
                }

                if (!state.canWriteDirectKrkte) {
                    val message = when {
                        !state.binLoaded -> "Load a BIN file to write."
                        !direct.gdiMapConfigured -> "Configure the KRKATE_GDI map definition in the Configuration screen."
                        direct.scalingResult == null -> "Calculate a scale factor first."
                        else -> ""
                    }
                    if (message.isNotEmpty()) {
                        Text(message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
                    }
                }
            }
        }
    }
}

// ── Split Calculator Tab ──────────────────────────────────────────────

@Composable
private fun SplitCalculatorTab(
    state: DualInjectionUiState,
    writeTarget: WriteTarget,
    initialKrktePfi: String?,
    initialKrkteGdi: String?,
    preloadedPfiLogFile: File?,
    vm: DualInjectionViewModel
) {
    val tq = TqTheme.colors
    val scrollState = rememberScrollState()
    val split = state.split
    val toolLogs = rememberToolLogs(LogTool.DUAL_INJECTION)

    LaunchedEffect(vm, initialKrktePfi, initialKrkteGdi) {
        vm.seedInitialSplitKrkate(initialKrktePfi, initialKrkteGdi)
    }
    LaunchedEffect(vm, preloadedPfiLogFile) {
        preloadedPfiLogFile?.let { vm.loadPfiLog(it) }
    }
    LaunchedEffect(vm, toolLogs?.signature, preloadedPfiLogFile) {
        if (preloadedPfiLogFile != null) return@LaunchedEffect
        val logs = toolLogs ?: return@LaunchedEffect
        val log = logs.logs.singleOrNull()
        if (log == null) {
            vm.resetSplitToDefault(silent = true)
        } else {
            vm.loadPfiLog(log.file)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // Description
        Surface(
            shape = MaterialTheme.shapes.medium,
            tonalElevation = 1.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("RPM-Dependent PFI Split Calculator", style = MaterialTheme.typography.titleMedium)
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    "The 2.5T EA855 EVO PFI share varies with RPM: port injectors ramp up towards " +
                        "torque peak (~4500 RPM), hold steady through mid-range, then taper towards " +
                        "redline as the GDI share increases. Load a WOT/cruise log to " +
                        "see your actual InjSys_facPrtnPfi curve overlaid on the default.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // Log Loading
        Surface(
            shape = MaterialTheme.shapes.medium,
            tonalElevation = 1.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("Log-Based Refinement", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                Spacer(modifier = Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    toolLogs?.let { ToolLogsBar(it, modifier = Modifier.weight(1f)) }
                    Button(
                        onClick = { vm.resetSplitToDefault(silent = false) },
                        colors = ButtonDefaults.outlinedButtonColors()
                    ) {
                        Text("Reset to Default")
                    }
                }
                if (split.showProgress) {
                    Spacer(modifier = Modifier.height(4.dp))
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                split.logStatus?.let {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        it,
                        modifier = Modifier.testTag("pfi-log-status"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        // HPFP / LPFP Rail Pressure Droop Diagnostics
        split.railDiagnostics?.let { rail ->
            Surface(
                shape = MaterialTheme.shapes.medium,
                tonalElevation = 1.dp,
                color = if (rail.hpfpWarning != null || rail.lpfpWarning != null) {
                    MaterialTheme.colorScheme.errorContainer
                } else MaterialTheme.colorScheme.secondaryContainer,
                modifier = Modifier.fillMaxWidth().testTag("pfi-rail-diagnostics")
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Fuel Rail Pressure Health (HPFP / LPFP)", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    if (rail.hpfpSampleCount > 0 && rail.hpfpMinBar != null && rail.hpfpMaxBar != null) {
                        Text(
                            String.format(
                                Locale.ROOT,
                                "HPFP (GDI rail): %.1f – %.1f bar (droop %.1f%% across %d samples)",
                                rail.hpfpMinBar, rail.hpfpMaxBar, rail.hpfpDroopPct ?: 0.0, rail.hpfpSampleCount
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                    if (rail.lpfpSampleCount > 0 && rail.lpfpMinBar != null && rail.lpfpMaxBar != null) {
                        val diffNote = rail.lpfpMinDifferentialBar?.let {
                            String.format(Locale.ROOT, " · min ΔP %.2f bar", it)
                        } ?: ""
                        Text(
                            String.format(
                                Locale.ROOT,
                                "LPFP (PFI rail): %.2f – %.2f bar (droop %.1f%%%s)",
                                rail.lpfpMinBar, rail.lpfpMaxBar, rail.lpfpDroopPct ?: 0.0, diffNote
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                    rail.hpfpWarning?.let { Text("⚠ $it", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
                    rail.lpfpWarning?.let { Text("⚠ $it", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
                }
            }
        }

        // RPM-Dependent PFI Curve Table
        val result = split.pfiResult
        Surface(
            shape = MaterialTheme.shapes.medium,
            tonalElevation = 1.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("Default PFI Share Curve", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                Spacer(modifier = Modifier.height(8.dp))
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("RPM", modifier = Modifier.width(50.dp), style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace)
                    for (rpm in result.rpmAxis) {
                        Text("%.0f".format(Locale.ROOT, rpm), modifier = Modifier.weight(1f), style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace)
                    }
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("PFI%", modifier = Modifier.width(50.dp), style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold)
                    for (pfi in result.pfiSharePercent) {
                        Text("%.0f".format(Locale.ROOT, pfi), modifier = Modifier.weight(1f), style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold)
                    }
                }

                if (result.loggedRpmAxis != null && result.loggedPfiPercent != null) {
                    Spacer(modifier = Modifier.height(12.dp))
                    Text("Logged PFI Share (from log)", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                    Spacer(modifier = Modifier.height(4.dp))
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("RPM", modifier = Modifier.width(50.dp), style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace)
                        for (rpm in result.loggedRpmAxis!!) {
                            Text("%.0f".format(Locale.ROOT, rpm), modifier = Modifier.weight(1f), style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace)
                        }
                    }
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("PFI%", modifier = Modifier.width(50.dp), style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                        for (pfi in result.loggedPfiPercent!!) {
                            Text("%.1f".format(Locale.ROOT, pfi), modifier = Modifier.weight(1f), style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                        }
                    }
                }
            }
        }

        // 1D / 2D View Toggle
        if (split.pfi2dResult != null) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("View:", style = MaterialTheme.typography.labelMedium)
                FilterChip(
                    selected = !split.show2dView,
                    onClick = { vm.setSplitShow2dView(false) },
                    label = { Text("1D (RPM)") }
                )
                FilterChip(
                    selected = split.show2dView,
                    onClick = { vm.setSplitShow2dView(true) },
                    label = { Text("2D (RPM × Load)") }
                )
            }
        }

        // 2D PFI Share Surface
        if (split.show2dView && split.pfi2dResult != null) {
            val result2d = split.pfi2dResult
            Surface(
                shape = MaterialTheme.shapes.medium,
                tonalElevation = 1.dp,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("PFI Share Surface (RPM × Load %)", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        "Rows = RPM, Columns = Load %. Green = ≥5 samples, Yellow = 1–4 samples, Default = interpolated.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    val map3d = Map3d(
                        result2d.loadAxis.map { it }.toTypedArray(),
                        result2d.rpmAxis.map { it }.toTypedArray(),
                        result2d.pfiSharePercent2d.map { row -> row.map { it }.toTypedArray() }.toTypedArray()
                    )
                    MapTable(
                        map = map3d,
                        editable = false,
                        testTagPrefix = "pfi-logged-surface",
                        cellColorProvider = { r, c ->
                            val count = result2d.sampleCounts[r][c]
                            when {
                                count >= 5 -> tq.lime.copy(alpha = 0.125f)
                                count in 1..4 -> tq.chart[8].copy(alpha = 0.125f)
                                else -> null
                            }
                        }
                    )
                }
            }
        }

        // On-Time Calculator
        Surface(
            shape = MaterialTheme.shapes.medium,
            tonalElevation = 1.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("Injection On-Time Calculator", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    "Computes PFI and GDI on-times at a given RPM using the current PFI curve. " +
                        "Also shows available injector window (ms) = 120000 / RPM for 4-stroke.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedTextField(value = split.portKrkte, onValueChange = { vm.updateSplitPortKrkte(it) }, label = { Text("KRKATE_PFI (ms/%)") }, modifier = Modifier.weight(1f).testTag("pfi-krkte-port"), singleLine = true)
                    OutlinedTextField(value = split.diKrkte, onValueChange = { vm.updateSplitDiKrkte(it) }, label = { Text("KRKATE_GDI (ms/%)") }, modifier = Modifier.weight(1f).testTag("pfi-krkte-direct"), singleLine = true)
                }
                split.binKrkateContext?.let { ctx ->
                    Spacer(modifier = Modifier.height(6.dp))
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            buildString {
                                append("BIN: ${ctx.sourceDescription}")
                                ctx.blendedPfiKrkate?.let { append(" · PFI %.5f".format(Locale.ROOT, it)) }
                                ctx.blendedGdiKrkate?.let { append(" · GDI %.5f".format(Locale.ROOT, it)) }
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier.weight(1f).testTag("pfi-bin-krkate-context")
                        )
                        OutlinedButton(
                            modifier = Modifier.testTag("pfi-load-bin-krkate"),
                            onClick = { vm.loadBinKrkateIntoSplit() }
                        ) {
                            Text("Load BIN KRKATE")
                        }
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedTextField(value = split.targetLoad, onValueChange = { vm.updateSplitTargetLoad(it) }, label = { Text("Target Load (%)") }, modifier = Modifier.weight(1f).testTag("pfi-target-load"), singleLine = true)
                    OutlinedTextField(value = split.targetRpm, onValueChange = { vm.updateSplitTargetRpm(it) }, label = { Text("RPM") }, modifier = Modifier.weight(1f).testTag("pfi-target-rpm"), singleLine = true)
                }
                Spacer(modifier = Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedTextField(value = split.targetLambdaText, onValueChange = { vm.updateSplitTargetLambda(it) }, label = { Text("Target Lambda (1.0 stoich, ~0.80 WOT)") }, modifier = Modifier.weight(1f).testTag("pfi-target-lambda"), singleLine = true)
                    OutlinedTextField(value = split.portDeadTimeText, onValueChange = { vm.updateSplitPortDeadTime(it) }, label = { Text("PFI Dead Time TVUB (ms)") }, modifier = Modifier.weight(1f).testTag("pfi-dead-time"), singleLine = true)
                    OutlinedTextField(value = split.diWindowCrankDegText, onValueChange = { vm.updateSplitDiWindowCrankDeg(it) }, label = { Text("DI Window (° CA, blank = 6 ms)") }, modifier = Modifier.weight(1f).testTag("pfi-di-crank-deg"), singleLine = true)
                }
                Spacer(modifier = Modifier.height(8.dp))
                Text("PFI share source", style = MaterialTheme.typography.labelMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(
                        selected = split.pfiShareSource == PfiShareSource.MANUAL,
                        onClick = { vm.setSplitPfiShareSource(PfiShareSource.MANUAL) },
                        label = { Text("Manual") }
                    )
                    FilterChip(
                        selected = split.pfiShareSource == PfiShareSource.DEFAULT_CURVE,
                        onClick = { vm.setSplitPfiShareSource(PfiShareSource.DEFAULT_CURVE) },
                        label = { Text("Default RPM") }
                    )
                    FilterChip(
                        selected = split.pfiShareSource == PfiShareSource.LOGGED_CURVE,
                        onClick = { vm.setSplitPfiShareSource(PfiShareSource.LOGGED_CURVE) },
                        enabled = split.pfiResult.loggedRpmAxis != null,
                        label = { Text("Logged RPM") }
                    )
                    FilterChip(
                        selected = split.pfiShareSource == PfiShareSource.LOGGED_SURFACE,
                        onClick = { vm.setSplitPfiShareSource(PfiShareSource.LOGGED_SURFACE) },
                        enabled = split.hasMeasured2dSurface,
                        label = { Text("Logged RPM × load") }
                    )
                }
                if (split.pfiShareSource == PfiShareSource.MANUAL) {
                    OutlinedTextField(
                        value = split.manualPfiShare,
                        onValueChange = { vm.updateSplitManualPfiShare(it) },
                        label = { Text("Manual PFI share (%)") },
                        modifier = Modifier.width(220.dp).testTag("pfi-manual-share"),
                        singleLine = true
                    )
                }

                Spacer(modifier = Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(
                        checked = split.pressureAlreadyCompensated,
                        modifier = Modifier.testTag("pfi-pressure-compensated"),
                        onCheckedChange = { vm.setPressureAlreadyCompensated(it) }
                    )
                    Text("Entered KRKATE values are already compensated for operating pressure")
                }
                AnimatedVisibility(!split.pressureAlreadyCompensated) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                "Pressure correction: effective KRKATE = entered KRKATE × √(reference / operating)",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f)
                            )
                            FilterChip(
                                selected = !split.useAbsolutePfiPressures,
                                onClick = { vm.setUseAbsolutePfiPressures(false) },
                                label = { Text("PFI Gauge / GDI Abs") },
                                modifier = Modifier.testTag("pfi-pressure-mode-gauge")
                            )
                            FilterChip(
                                selected = split.useAbsolutePfiPressures,
                                onClick = { vm.setUseAbsolutePfiPressures(true) },
                                label = { Text("All Bar Abs") },
                                modifier = Modifier.testTag("pfi-pressure-mode-abs")
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(split.referencePfiPressure, { vm.updateSplitReferencePfiPressure(it) }, label = { Text("PFI reference ΔP (bar)") }, modifier = Modifier.weight(1f), singleLine = true)
                            OutlinedTextField(split.operatingPfiRailPressure, { vm.updateSplitOperatingPfiRailPressure(it) }, label = { Text(if (split.useAbsolutePfiPressures) "PFI rail abs (bar)" else "PFI rail gauge (bar)") }, modifier = Modifier.weight(1f), singleLine = true)
                            OutlinedTextField(split.operatingManifoldPressure, { vm.updateSplitOperatingManifoldPressure(it) }, label = { Text(if (split.useAbsolutePfiPressures) "Manifold abs (bar)" else "Manifold gauge (bar)") }, modifier = Modifier.weight(1f), singleLine = true)
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(split.referenceGdiPressure, { vm.updateSplitReferenceGdiPressure(it) }, label = { Text("GDI reference rail abs (bar)") }, modifier = Modifier.weight(1f), singleLine = true)
                            OutlinedTextField(split.operatingGdiPressure, { vm.updateSplitOperatingGdiPressure(it) }, label = { Text("GDI operating rail abs (bar)") }, modifier = Modifier.weight(1f), singleLine = true)
                        }
                    }
                }
            }
        }

        // Calculate at RPM
        Button(
            modifier = Modifier.testTag("pfi-calculate"),
            onClick = { vm.calculateAtRpm() }
        ) {
            Text("Calculate at RPM")
        }

        split.errorMessage?.let {
            Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }

        split.logStatus?.let { status ->
            if (status.contains("on-time:")) {
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    tonalElevation = 2.dp,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier
                            .padding(16.dp)
                            .testTag("pfi-calculation-result")
                            .semantics(mergeDescendants = true) {}
                    ) {
                        Text("Result", style = MaterialTheme.typography.titleSmall)
                        Spacer(modifier = Modifier.height(8.dp))
                        for (line in status.lines()) {
                            if (line.startsWith("⚠")) {
                                Text(line, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                            } else {
                                Text(line, style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace)
                            }
                        }
                    }
                }
            }
        }

        // ── RPM Sweep Timing Table ──────────────────────────────────────
        Surface(
            shape = MaterialTheme.shapes.medium,
            tonalElevation = 1.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("RPM Sweep Timing Table", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    "Shows DI/PFI on-times across the RPM range at a fixed load. " +
                        "Enter KRKATE values above, then set the sweep load and press Calculate Sweep.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = split.sweepLoad,
                        onValueChange = { vm.updateSplitSweepLoad(it) },
                        label = { Text("Sweep Load (%)") },
                        modifier = Modifier.width(160.dp),
                        singleLine = true
                    )
                    Button(onClick = { vm.calculateRpmSweep() }) {
                        Text("Calculate Sweep")
                    }
                }

                if (split.sweepRows.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(12.dp))
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        val headerStyle = MaterialTheme.typography.labelSmall.copy(
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace
                        )
                        Text("RPM", modifier = Modifier.weight(0.9f), style = headerStyle)
                        Text("PFI%", modifier = Modifier.weight(0.8f), style = headerStyle)
                        Text("Port ms", modifier = Modifier.weight(1f), style = headerStyle)
                        Text("PFI Duty%", modifier = Modifier.weight(1f), style = headerStyle)
                        Text("DI ms", modifier = Modifier.weight(1f), style = headerStyle)
                        Text("DI Win%", modifier = Modifier.weight(1f), style = headerStyle)
                        Text("Status", modifier = Modifier.weight(1.1f), style = headerStyle)
                    }
                    HorizontalDivider()
                    val activeDiDeg = split.activeDiWindowCrankDeg
                    for (row in split.sweepRows) {
                        val rowColor = when (row.status) {
                            InjectorStatus.OK -> TqTheme.colors.ok
                            InjectorStatus.DI_NEAR_LIMIT -> TqTheme.colors.chart[8]
                            InjectorStatus.DI_OVER_LIMIT -> TqTheme.colors.bad
                            InjectorStatus.PFI_NEAR_LIMIT -> Color(0xFFFF9800.toInt())
                        }
                        val cellStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
                        val cycleMs = if (row.rpm > 0.0) 120_000.0 / row.rpm else Double.MAX_VALUE
                        val pfiDuty = (row.portOnTimeMs / cycleMs) * 100.0
                        val diLim = DualInjectionUiMapper.effectiveDiLimitMs(row.rpm, activeDiDeg)
                        val diPct = if (diLim > 0.0) (row.directOnTimeMs / diLim) * 100.0 else 0.0
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("%.0f".format(Locale.ROOT, row.rpm), modifier = Modifier.weight(0.9f), style = cellStyle)
                            Text("%.1f".format(Locale.ROOT, row.pfiSharePercent), modifier = Modifier.weight(0.8f), style = cellStyle)
                            Text("%.3f".format(Locale.ROOT, row.portOnTimeMs), modifier = Modifier.weight(1f), style = cellStyle)
                            Text("%.1f%%".format(Locale.ROOT, pfiDuty), modifier = Modifier.weight(1f), style = cellStyle, color = if (row.status == InjectorStatus.PFI_NEAR_LIMIT) rowColor else Color.Unspecified)
                            Text("%.3f".format(Locale.ROOT, row.directOnTimeMs), modifier = Modifier.weight(1f), style = cellStyle, color = if (row.status == InjectorStatus.DI_OVER_LIMIT || row.status == InjectorStatus.DI_NEAR_LIMIT) rowColor else Color.Unspecified)
                            Text("%.1f%%".format(Locale.ROOT, diPct), modifier = Modifier.weight(1f), style = cellStyle, color = if (row.status == InjectorStatus.DI_OVER_LIMIT || row.status == InjectorStatus.DI_NEAR_LIMIT) rowColor else Color.Unspecified)
                            Text(
                                when (row.status) {
                                    InjectorStatus.OK -> "OK"
                                    InjectorStatus.DI_NEAR_LIMIT -> "DI Near"
                                    InjectorStatus.DI_OVER_LIMIT -> "DI Over"
                                    InjectorStatus.PFI_NEAR_LIMIT -> "PFI Near"
                                },
                                modifier = Modifier.weight(1.1f),
                                style = cellStyle.copy(fontWeight = FontWeight.Bold),
                                color = rowColor
                            )
                        }
                    }
                }
            }
        }

        // ── Reverse PFI Share Calculator ────────────────────────────────
        Surface(
            shape = MaterialTheme.shapes.medium,
            tonalElevation = 1.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Reverse PFI Share Calculator", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    FilterChip(
                        selected = split.showReverseCalc,
                        modifier = Modifier.testTag("pfi-reverse-toggle"),
                        onClick = { vm.toggleReverseCalc() },
                        label = { Text(if (split.showReverseCalc) "Hide" else "Show") }
                    )
                }

                AnimatedVisibility(visible = split.showReverseCalc) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            "Given a target max DI on-time (golden rule: ~6.0 ms DAZA, ~5.0 ms DNWA), computes the PFI share " +
                                "needed at each RPM × load point. When a DS1 log with DI on-time (ti_l) is loaded, solves directly " +
                                "from logged DI pulse widths + ethanol-blended BIN KRKATE values.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            FilterChip(
                                selected = split.reverseTargetDi == "6.0",
                                onClick = { vm.updateReverseTargetDi("6.0") },
                                label = { Text("DAZA (6.0 ms)") },
                                modifier = Modifier.testTag("pfi-reverse-preset-daza")
                            )
                            FilterChip(
                                selected = split.reverseTargetDi == "5.0",
                                onClick = { vm.updateReverseTargetDi("5.0") },
                                label = { Text("DNWA (5.0 ms)") },
                                modifier = Modifier.testTag("pfi-reverse-preset-dnwa")
                            )
                            FilterChip(
                                selected = split.reverseCalcMode == ReverseCalcMode.LOG_DRIVEN && split.hasLogDiTime,
                                enabled = split.hasLogDiTime,
                                onClick = { vm.setReverseCalcMode(ReverseCalcMode.LOG_DRIVEN) },
                                label = { Text("From Log (DI On-Time)") },
                                modifier = Modifier.testTag("pfi-reverse-mode-log")
                            )
                            FilterChip(
                                selected = split.reverseCalcMode == ReverseCalcMode.ANALYTICAL || !split.hasLogDiTime,
                                onClick = { vm.setReverseCalcMode(ReverseCalcMode.ANALYTICAL) },
                                label = { Text("Analytical (KRKATE)") },
                                modifier = Modifier.testTag("pfi-reverse-mode-analytical")
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            OutlinedTextField(
                                value = split.reverseTargetDi,
                                onValueChange = { vm.updateReverseTargetDi(it) },
                                label = { Text("Target DI On-Time (ms)") },
                                modifier = Modifier.width(200.dp).testTag("pfi-reverse-target-di"),
                                singleLine = true
                            )
                            FilterChip(
                                selected = !split.useExtendedLoadBins,
                                onClick = { vm.setUseExtendedLoadBins(false) },
                                label = { Text("20–200% Load") },
                                modifier = Modifier.testTag("pfi-reverse-bins-standard")
                            )
                            FilterChip(
                                selected = split.useExtendedLoadBins,
                                onClick = { vm.setUseExtendedLoadBins(true) },
                                label = { Text("20–360% High-Boost") },
                                modifier = Modifier.testTag("pfi-reverse-bins-extended")
                            )
                            Button(
                                modifier = Modifier.testTag("pfi-reverse-calculate"),
                                onClick = { vm.calculateReversePfi() }
                            ) {
                                Text("Calculate")
                            }
                        }

                        split.logDrivenResult?.let { tuned ->
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                buildString {
                                    append("Log-Driven DI On-Time Auto-Tune: ")
                                    append("${tuned.measuredCells} measured cells")
                                    append(" · max logged DI %.2f ms".format(Locale.ROOT, tuned.maxLoggedDiMs))
                                    append(" · ${tuned.overTargetCells} cell(s) raised to hold target DI")
                                    tuned.ethanolPercent?.let { append(" · E%.1f%%".format(Locale.ROOT, it)) }
                                    tuned.mapSwitch?.let { append(" · Map $it") }
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary,
                                fontFamily = FontFamily.Monospace,
                                modifier = Modifier.testTag("pfi-reverse-log-summary")
                            )
                        }

                        split.reverseResult?.let { revResult ->
                            Spacer(modifier = Modifier.height(8.dp))
                            Text("Suggested PFI Share (%) — RPM × Load", style = MaterialTheme.typography.titleSmall)
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                "Green = OK, Yellow = DI near limit, Red = DI over limit, Orange = PFI near limit.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            val map3d = Map3d(
                                revResult.loadAxis.map { it }.toTypedArray(),
                                revResult.rpmAxis.map { it }.toTypedArray(),
                                revResult.suggestedPfiShare.map { row -> row.map { it }.toTypedArray() }.toTypedArray()
                            )
                            MapTable(
                                map = map3d,
                                modifier = Modifier.heightIn(max = 400.dp),
                                editable = false,
                                testTagPrefix = "pfi-reverse",
                                cellColorProvider = { r, c ->
                                    when (revResult.constraintFlags[r][c]) {
                                        InjectorStatus.OK -> tq.lime.copy(alpha = 0.125f)
                                        InjectorStatus.DI_NEAR_LIMIT -> tq.chart[8].copy(alpha = 0.25f)
                                        InjectorStatus.DI_OVER_LIMIT -> tq.coral.copy(alpha = 0.25f)
                                        InjectorStatus.PFI_NEAR_LIMIT -> Color(0x40FF9800.toInt())
                                    }
                                }
                            )
                            Spacer(modifier = Modifier.height(10.dp))
                            val catalog = split.pfiSplitCatalog
                            if (catalog.hasDs1Slots || split.pfiSplitWarmMap != null) {
                                if (catalog.hasDs1Slots) {
                                    val activeSw = split.logDrivenResult?.mapSwitch ?: split.binKrkateContext?.mapSwitchIndex ?: 0
                                    val activeEth = split.logDrivenResult?.ethanolPercent ?: split.binKrkateContext?.ethanolPercent
                                    val activeLabel = when {
                                        activeEth != null && activeEth >= 60.0 -> "Active: Map $activeSw Ethanol"
                                        activeEth != null && activeEth <= 20.0 -> "Active: Map $activeSw Gasoline"
                                        else -> "Active: Map $activeSw Gas+Eth"
                                    }
                                    Text(
                                        "Write Target (${catalog.warmSwitchCount} DS1 warm switch maps detected — Z-only, shared axes preserved):",
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.Bold
                                    )
                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        FilterChip(
                                            selected = split.pfiWriteScope == PfiShareCalculator.PfiWriteScope.ACTIVE_SWITCH,
                                            onClick = { vm.setPfiWriteScope(PfiShareCalculator.PfiWriteScope.ACTIVE_SWITCH) },
                                            label = { Text(activeLabel) },
                                            modifier = Modifier.testTag("pfi-write-scope-active")
                                        )
                                        FilterChip(
                                            selected = split.pfiWriteScope == PfiShareCalculator.PfiWriteScope.ALL_ETHANOL,
                                            onClick = { vm.setPfiWriteScope(PfiShareCalculator.PfiWriteScope.ALL_ETHANOL) },
                                            label = { Text("All Ethanol (${catalog.warmEthanol.size})") },
                                            modifier = Modifier.testTag("pfi-write-scope-ethanol")
                                        )
                                        FilterChip(
                                            selected = split.pfiWriteScope == PfiShareCalculator.PfiWriteScope.ALL_GASOLINE,
                                            onClick = { vm.setPfiWriteScope(PfiShareCalculator.PfiWriteScope.ALL_GASOLINE) },
                                            label = { Text("All Gasoline (${catalog.warmGasoline.size})") },
                                            modifier = Modifier.testTag("pfi-write-scope-gasoline")
                                        )
                                        FilterChip(
                                            selected = split.pfiWriteScope == PfiShareCalculator.PfiWriteScope.ALL_WARM_SWITCHES,
                                            onClick = { vm.setPfiWriteScope(PfiShareCalculator.PfiWriteScope.ALL_WARM_SWITCHES) },
                                            label = { Text("All Warm (${catalog.warmSwitchCount})") },
                                            modifier = Modifier.testTag("pfi-write-scope-all-warm")
                                        )
                                        if (catalog.avgTempSwitchCount > 0) {
                                            FilterChip(
                                                selected = split.pfiWriteScope == PfiShareCalculator.PfiWriteScope.ALL_WARM_AND_AVG_TEMP,
                                                onClick = { vm.setPfiWriteScope(PfiShareCalculator.PfiWriteScope.ALL_WARM_AND_AVG_TEMP) },
                                                label = { Text("Warm + Avg (${catalog.warmSwitchCount + catalog.avgTempSwitchCount})") },
                                                modifier = Modifier.testTag("pfi-write-scope-all-warm-avg")
                                            )
                                        }
                                        if (split.pfiSplitWarmMap != null) {
                                            FilterChip(
                                                selected = split.pfiWriteScope == PfiShareCalculator.PfiWriteScope.NATIVE_ONLY,
                                                onClick = { vm.setPfiWriteScope(PfiShareCalculator.PfiWriteScope.NATIVE_ONLY) },
                                                label = { Text("Native Only") },
                                                modifier = Modifier.testTag("pfi-write-scope-native")
                                            )
                                        }
                                    }
                                    if (split.pfiWriteScope == PfiShareCalculator.PfiWriteScope.NATIVE_ONLY) {
                                        Text(
                                            "Warning: ${catalog.warmSwitchCount} DS1 map-switch PFI share tables exist in this XDF — DS1 overwrites native PFI_SPLIT_WARM with the active Gasoline/Ethanol map-switch table.",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.error,
                                            modifier = Modifier.testTag("pfi-native-overwrite-warning")
                                        )
                                    } else if (split.pfiSplitWarmMap != null) {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Checkbox(
                                                checked = split.includeNativePfiWithDs1,
                                                onCheckedChange = { vm.setIncludeNativePfiWithDs1(it) },
                                                modifier = Modifier.testTag("pfi-include-native")
                                            )
                                            Text("Also update native PFI_SPLIT_WARM", style = MaterialTheme.typography.bodySmall)
                                        }
                                    }
                                }
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                    val targetsCount = split.resolvedPfiTargets.size
                                    val writeBtnSubject = if (catalog.hasDs1Slots && split.pfiWriteScope != PfiShareCalculator.PfiWriteScope.NATIVE_ONLY) {
                                        "PFI Share ($targetsCount ${if (targetsCount == 1) "map" else "maps"})"
                                    } else {
                                        "PFI_SPLIT_WARM"
                                    }
                                    Button(
                                        onClick = { vm.requestSplitWrite(writeTarget) },
                                        enabled = state.binLoaded && targetsCount > 0 && writeTarget.isWritable,
                                        modifier = Modifier.testTag("pfi-write-split-warm")
                                    ) {
                                        Text(writeTarget.writeLabel(writeBtnSubject))
                                    }
                                    WriteStatusLine(
                                        status = split.splitWriteOutcome.toWriteStatus(),
                                        modifier = Modifier.testTag("pfi-write-split-status")
                                    )
                                }
                                WriteTargetNote(writeTarget)
                            } else {
                                Text(
                                    "PFI_SPLIT_WARM (InjSys_facPrtnPfiGdiHomNrmWrm_GM) not found in active BIN/XDF.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
