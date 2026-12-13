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
import data.contract.Med17LogFileContract
import data.parser.bin.BinParser
import data.parser.med17log.Med17LogParser
import data.preferences.bin.BinFilePreferences
import data.preferences.dualinjection.DualInjectionPreferences
import data.preferences.krkte.KrkteGdiPreferences
import data.preferences.krkte.KrktePfiPreferences
import data.preferences.tvub.TvubPfiPreferences
import data.profile.ProfileManager
import data.writer.BinWriter
import domain.math.map.Map3d
import ui.components.BinWriteStatus
import ui.components.MapTable
import ui.components.WriteStatusLine
import ui.components.binWriteStatusOf
import domain.model.injector.InjectorScalingSolver
import domain.model.injector.InjectorSpec
import domain.model.injector.KrkteScalingResult
import domain.model.injector.TvubResult
import domain.model.pfi.*
import domain.model.presets.InjectorPresets
import domain.model.presets.InjectorType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import ui.screens.logs.LogTool
import ui.screens.logs.ToolLogsBar
import ui.screens.logs.rememberToolLogs
import ui.components.WriteTargetNote
import ui.components.parseDecimalOrNull
import ui.components.binWriteStatusToDraft
import ui.components.isWritable
import ui.components.rememberWriteTarget
import ui.components.writeLabel
import ui.components.writeQuestion
import data.project.draft.WriteTarget
import ui.theme.TqTheme

private enum class PfiShareSource { MANUAL, DEFAULT_CURVE, LOGGED_CURVE, LOGGED_SURFACE }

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
    preloadedPfiLogFile: File? = null
) {
    var selectedTab by remember { mutableStateOf(initialTab) }
    val tabTitles = listOf("Port Injector", "Direct Injector", "Split Calculator")

    Column(modifier = Modifier.fillMaxSize()) {
        TabRow(selectedTabIndex = selectedTab) {
            tabTitles.forEachIndexed { index, title ->
                Tab(
                    selected = selectedTab == index,
                    onClick = { selectedTab = index },
                    text = { Text(title) }
                )
            }
        }

        when (selectedTab) {
            0 -> PortInjectorTab()
            1 -> DirectInjectorTab()
            2 -> SplitCalculatorTab(initialKrktePfi, initialKrkteGdi, preloadedPfiLogFile)
        }
    }
}

// ── Port Injector Scaling Tab ─────────────────────────────────────────

@Composable
private fun PortInjectorTab() {
    val scrollState = rememberScrollState()
    val profileVersion by ProfileManager.profileVersion.collectAsState()

    var oldFlowRate by remember(profileVersion) { mutableStateOf(DualInjectionPreferences.portInjectorFlowRateCcMin.let { if (it > 0) it.toString() else "" }) }
    var oldPressure by remember(profileVersion) { mutableStateOf(DualInjectionPreferences.portInjectorFuelPressureBar.toString()) }
    var oldDeadTime by remember(profileVersion) { mutableStateOf(DualInjectionPreferences.portInjectorDeadTimeMs.let { if (it > 0) it.toString() else "" }) }
    var newFlowRate by remember { mutableStateOf("") }
    var newPressure by remember { mutableStateOf("4.0") }
    var newDeadTime by remember { mutableStateOf("") }
    var newTvubPairs by remember { mutableStateOf("") }

    var scalingResult by remember { mutableStateOf<KrkteScalingResult?>(null) }
    var tvubResult by remember { mutableStateOf<TvubResult?>(null) }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    // Write-to-binary state
    val binFile by BinFilePreferences.file.collectAsState()
    val writeTarget = rememberWriteTarget()
    val binLoaded = binFile.exists() && binFile.isFile

    var pfiMapVersion by remember { mutableStateOf(0) }
    LaunchedEffect(Unit) { KrktePfiPreferences.mapChanged.collect { pfiMapVersion++ } }
    // Keyed on the parsed maps too: after a write the app re-reads the BIN, and the next scaling starts from that.
    val parsedMaps by BinParser.mapList.collectAsState()
    val pfiMap = remember(parsedMaps, pfiMapVersion) { KrktePfiPreferences.getSelectedMap() }
    val tvubPfiMap = remember(parsedMaps, pfiMapVersion) {
        TvubPfiPreferences.getSelectedMap() ?: parsedMaps.firstOrNull { (d, m) ->
            (d.tableName.contains("TVUB", ignoreCase = true) || d.tableDescription.contains("TVUBAT", ignoreCase = true)) &&
                m.zAxis.isNotEmpty()
        }
    }
    val pfiMapConfigured = pfiMap != null
    val currentKrktePfi = pfiMap?.second?.zAxis?.firstOrNull()?.firstOrNull()
    val canWrite = binLoaded && pfiMapConfigured && scalingResult != null && currentKrktePfi != null

    var showWriteConfirmation by remember { mutableStateOf(false) }
    var showTvubWriteConfirmation by remember { mutableStateOf(false) }
    var writeStatus by remember { mutableStateOf<BinWriteStatus>(BinWriteStatus.Idle) }
    var tvubWriteStatus by remember { mutableStateOf<BinWriteStatus>(BinWriteStatus.Idle) }
    LaunchedEffect(writeStatus) {
        if (writeStatus == BinWriteStatus.Success) { delay(3000); writeStatus = BinWriteStatus.Idle }
    }
    LaunchedEffect(tvubWriteStatus) {
        if (tvubWriteStatus == BinWriteStatus.Success) { delay(3000); tvubWriteStatus = BinWriteStatus.Idle }
    }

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
                        "Compute KRKTE_PFI scale factor when upgrading port injectors.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    "te_pfi = rk_w × KRKTE_PFI × portShare + TVUB_PFI(ubat)",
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
                                            text = { Text("  ${preset.name} (${preset.flowRateCcPerMin} cc/min @ ${preset.fuelPressureBar} bar)") },
                                            onClick = {
                                                oldFlowRate = preset.flowRateCcPerMin.toString()
                                                oldPressure = preset.fuelPressureBar.toString()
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
                    OutlinedTextField(value = oldFlowRate, onValueChange = { oldFlowRate = it }, label = { Text("Flow Rate (cc/min)") }, modifier = Modifier.weight(1f), singleLine = true)
                    OutlinedTextField(value = oldPressure, onValueChange = { oldPressure = it }, label = { Text("Fuel Pressure (bar, gauge)") }, modifier = Modifier.weight(1f), singleLine = true)
                    OutlinedTextField(value = oldDeadTime, onValueChange = { oldDeadTime = it }, label = { Text("Dead Time @ 14V (ms)") }, modifier = Modifier.weight(1f), singleLine = true)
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
                    OutlinedTextField(value = newFlowRate, onValueChange = { newFlowRate = it }, label = { Text("Flow Rate (cc/min)") }, modifier = Modifier.weight(1f), singleLine = true)
                    OutlinedTextField(value = newPressure, onValueChange = { newPressure = it }, label = { Text("Fuel Pressure (bar, gauge)") }, modifier = Modifier.weight(1f), singleLine = true)
                    OutlinedTextField(value = newDeadTime, onValueChange = { newDeadTime = it }, label = { Text("Dead Time @ 14V (ms)") }, modifier = Modifier.weight(1f), singleLine = true)
                }
                Spacer(modifier = Modifier.height(8.dp))
                OutlinedTextField(
                    value = newTvubPairs,
                    onValueChange = { newTvubPairs = it },
                    label = { Text("TVUB_PFI Voltage Table (optional, e.g. 8:1.8, 12:1.0, 14:0.78)") },
                    modifier = Modifier.fillMaxWidth().testTag("dual-injection-tvub-pairs"),
                    singleLine = true
                )
            }
        }

        // Calculate button
        Button(onClick = {
            errorMessage = null
            scalingResult = null
            tvubResult = null
            try {
                val oldSpec = InjectorSpec(
                    flowRateCcPerMin = parseRequiredPositiveDouble(oldFlowRate, "Stock port flow rate"),
                    fuelPressureBar = parseRequiredPositiveDouble(oldPressure, "Stock port fuel pressure"),
                    deadTimeMs = parseOptionalNonNegativeDouble(oldDeadTime, "Old dead time")
                )
                val parsedPairs = parseTvubPairs(newTvubPairs)
                val newSpec = InjectorSpec(
                    flowRateCcPerMin = parseRequiredPositiveDouble(newFlowRate, "New port flow rate"),
                    fuelPressureBar = parseRequiredPositiveDouble(newPressure, "New port fuel pressure"),
                    deadTimeMs = parseOptionalNonNegativeDouble(newDeadTime, "New dead time"),
                    deadTimeVoltageTable = parsedPairs
                )
                scalingResult = InjectorScalingSolver.computeKrkteScaling(oldSpec, newSpec)
                tvubResult = if (parsedPairs.isNotEmpty() || newSpec.deadTimeMs > 0.0) {
                    InjectorScalingSolver.computeTvub(newSpec)
                } else null
                // Persist port injector specs
                DualInjectionPreferences.portInjectorFlowRateCcMin = oldSpec.flowRateCcPerMin
                DualInjectionPreferences.portInjectorFuelPressureBar = oldSpec.fuelPressureBar
                DualInjectionPreferences.portInjectorDeadTimeMs = oldSpec.deadTimeMs
            } catch (e: Exception) {
                errorMessage = e.message ?: "Calculation error"
            }
        }) {
            Text("Calculate Port KRKTE Scale Factor")
        }
        errorMessage?.let {
            Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
        scalingResult?.let { result ->
            Surface(
                shape = MaterialTheme.shapes.medium,
                tonalElevation = 2.dp,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("Result", style = MaterialTheme.typography.titleSmall)
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        "KRKTE_PFI scale factor: %.6f".format(java.util.Locale.ROOT, result.scaleFactor),
                        style = MaterialTheme.typography.bodyMedium,
                        fontFamily = FontFamily.Monospace
                    )
                    if (currentKrktePfi != null) {
                        val newValue = currentKrktePfi * result.scaleFactor
                        Text(
                            "Current KRKTE_PFI: %.6f  →  New: %.6f".format(java.util.Locale.ROOT, currentKrktePfi, newValue),
                            style = MaterialTheme.typography.bodyMedium,
                            fontFamily = FontFamily.Monospace
                        )
                    } else {
                        Text(
                            "KRKTE_PFI_new = KRKTE_PFI_old × %.6f".format(java.util.Locale.ROOT, result.scaleFactor),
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

                WritePfiPrerequisiteRow("BIN file", if (binLoaded) binFile.name else "Not loaded", binLoaded)
                WritePfiPrerequisiteRow("KRKTE_PFI map", if (pfiMapConfigured) pfiMap!!.first.tableName else "Not configured", pfiMapConfigured)
                WritePfiPrerequisiteRow("Scale factor", if (scalingResult != null) "%.6f".format(java.util.Locale.ROOT, scalingResult!!.scaleFactor) else "Not calculated", scalingResult != null)
                if (currentKrktePfi != null) {
                    Text(
                        "KRKTE_PFI in BIN: %.6f ms/%%".format(java.util.Locale.ROOT, currentKrktePfi),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(top = 4.dp).testTag("dual-injection-pfi-current")
                    )
                }

                Spacer(modifier = Modifier.height(12.dp))

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Button(onClick = { showWriteConfirmation = true }, enabled = canWrite && writeTarget.isWritable) {
                        Text(writeTarget.writeLabel("KRKTE_PFI"))
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    WriteStatusLine(
                        status = writeStatus,
                        modifier = Modifier.testTag("dual-injection-write-status")
                    )
                }
                WriteTargetNote(writeTarget)

                if (tvubResult != null && tvubPfiMap != null) {
                    HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp))
                    Text(
                        "TVUB_PFI table in BIN: ${tvubPfiMap.first.tableName}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Button(
                            onClick = { showTvubWriteConfirmation = true },
                            enabled = binLoaded && writeTarget.isWritable,
                            modifier = Modifier.testTag("dual-injection-write-tvub")
                        ) {
                            Text(writeTarget.writeLabel("TVUB_PFI"))
                        }
                        WriteStatusLine(
                            status = tvubWriteStatus,
                            modifier = Modifier.testTag("dual-injection-tvub-write-status")
                        )
                    }
                }

                if (!canWrite) {
                    val message = when {
                        !binLoaded -> "Load a BIN file to write."
                        !pfiMapConfigured -> "Configure the KRKTE_PFI map definition in the Configuration screen."
                        scalingResult == null -> "Calculate a scale factor first."
                        else -> ""
                    }
                    if (message.isNotEmpty()) {
                        Text(message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
                    }
                }
            }
        }
    }

    if (showWriteConfirmation && scalingResult != null && currentKrktePfi != null) {
        val newValue = currentKrktePfi * scalingResult!!.scaleFactor
        AlertDialog(
            onDismissRequest = { showWriteConfirmation = false },
            title = { Text(writeTarget.writeQuestion("KRKTE_PFI")) },
            text = { Text("Write %.6f to KRKTE_PFI? (was %.6f)".format(java.util.Locale.ROOT, newValue, currentKrktePfi)) },
            confirmButton = {
                TextButton(onClick = {
                    showWriteConfirmation = false
                    val pfiTable = KrktePfiPreferences.getSelectedMap()
                    if (pfiTable != null) {
                        writeStatus = binWriteStatusToDraft { draftBin ->
                            val map = Map3d()
                            map.zAxis = arrayOf(arrayOf(newValue))
                            BinWriter.write(draftBin, pfiTable.first, map)
                        }
                        if (writeStatus == BinWriteStatus.Success) {
                            scalingResult = null
                        }
                    }
                }) { Text("Yes") }
            },
            dismissButton = {
                TextButton(onClick = { showWriteConfirmation = false }) { Text("No") }
            }
        )
    }

    if (showTvubWriteConfirmation && tvubResult != null && tvubPfiMap != null) {
        val (def, binMap) = tvubPfiMap
        AlertDialog(
            onDismissRequest = { showTvubWriteConfirmation = false },
            title = { Text(writeTarget.writeQuestion("TVUB_PFI")) },
            text = { Text("Write resampled TVUB_PFI dead times to ${def.tableName} on its native voltage axis?") },
            confirmButton = {
                TextButton(
                    modifier = Modifier.testTag("write-confirm-yes"),
                    onClick = {
                        showTvubWriteConfirmation = false
                        val zOnly = InjectorScalingSolver.resampleTvubForMap(tvubResult!!, binMap)
                        tvubWriteStatus = binWriteStatusToDraft { draftBin ->
                            BinWriter.write(draftBin, def, zOnly)
                        }
                    }
                ) { Text("Yes") }
            },
            dismissButton = {
                TextButton(onClick = { showTvubWriteConfirmation = false }) { Text("No") }
            }
        )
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
private fun DirectInjectorTab() {
    val scrollState = rememberScrollState()
    val profileVersion by ProfileManager.profileVersion.collectAsState()

    var oldFlowRate by remember(profileVersion) { mutableStateOf(DualInjectionPreferences.directInjectorFlowRateCcMin.let { if (it > 0) it.toString() else "" }) }
    var oldPressure by remember(profileVersion) { mutableStateOf(DualInjectionPreferences.directInjectorFuelPressureBar.toString()) }
    var oldDeadTime by remember(profileVersion) { mutableStateOf(DualInjectionPreferences.directInjectorDeadTimeMs.let { if (it > 0) it.toString() else "" }) }
    var newFlowRate by remember { mutableStateOf("") }
    var newPressure by remember { mutableStateOf("240.0") }
    var newDeadTime by remember { mutableStateOf("") }

    var scalingResult by remember { mutableStateOf<KrkteScalingResult?>(null) }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    // Write-to-binary state
    val binFile by BinFilePreferences.file.collectAsState()
    val writeTarget = rememberWriteTarget()
    val binLoaded = binFile.exists() && binFile.isFile

    var gdiMapVersion by remember { mutableStateOf(0) }
    LaunchedEffect(Unit) { KrkteGdiPreferences.mapChanged.collect { gdiMapVersion++ } }
    // Keyed on the parsed maps too: after a write the app re-reads the BIN, and the next scaling starts from that.
    val parsedMaps by BinParser.mapList.collectAsState()
    val gdiMap = remember(parsedMaps, gdiMapVersion) { KrkteGdiPreferences.getSelectedMap() }
    val gdiMapConfigured = gdiMap != null
    val currentKrkteGdi = gdiMap?.second?.zAxis?.firstOrNull()?.firstOrNull()
    val canWrite = binLoaded && gdiMapConfigured && scalingResult != null && currentKrkteGdi != null

    var showWriteConfirmation by remember { mutableStateOf(false) }
    var writeStatus by remember { mutableStateOf<BinWriteStatus>(BinWriteStatus.Idle) }
    LaunchedEffect(writeStatus) {
        if (writeStatus == BinWriteStatus.Success) { delay(3000); writeStatus = BinWriteStatus.Idle }
    }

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
                        "at high pressure (nominal 240 bar at full load). Compute KRKTE_GDI scale factor when upgrading DI injectors.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    "te_gdi = rk_w × KRKTE_GDI × (1 − portShare) + TVUB_GDI(ubat)",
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
                                            text = { Text("  ${preset.name} (${preset.flowRateCcPerMin} cc/min @ ${preset.fuelPressureBar} bar)") },
                                            onClick = {
                                                oldFlowRate = preset.flowRateCcPerMin.toString()
                                                oldPressure = preset.fuelPressureBar.toString()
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
                    OutlinedTextField(value = oldFlowRate, onValueChange = { oldFlowRate = it }, label = { Text("Flow Rate (cc/min)") }, modifier = Modifier.weight(1f), singleLine = true)
                    OutlinedTextField(value = oldPressure, onValueChange = { oldPressure = it }, label = { Text("Fuel Pressure (bar, absolute)") }, modifier = Modifier.weight(1f), singleLine = true)
                }            }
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
                    OutlinedTextField(value = newFlowRate, onValueChange = { newFlowRate = it }, label = { Text("Flow Rate (cc/min)") }, modifier = Modifier.weight(1f), singleLine = true)
                    OutlinedTextField(value = newPressure, onValueChange = { newPressure = it }, label = { Text("Fuel Pressure (bar, absolute)") }, modifier = Modifier.weight(1f), singleLine = true)
                }
            }
        }

        // Calculate
        Button(onClick = {
            errorMessage = null
            scalingResult = null
            try {
                val oldSpec = InjectorSpec(
                    flowRateCcPerMin = parseRequiredPositiveDouble(oldFlowRate, "Stock DI flow rate"),
                    fuelPressureBar = parseRequiredPositiveDouble(oldPressure, "Stock DI fuel pressure"),
                    deadTimeMs = parseOptionalNonNegativeDouble(oldDeadTime, "Old dead time")
                )
                val newSpec = InjectorSpec(
                    flowRateCcPerMin = parseRequiredPositiveDouble(newFlowRate, "New DI flow rate"),
                    fuelPressureBar = parseRequiredPositiveDouble(newPressure, "New DI fuel pressure"),
                    deadTimeMs = parseOptionalNonNegativeDouble(newDeadTime, "New dead time")
                )
                scalingResult = InjectorScalingSolver.computeKrkteScaling(oldSpec, newSpec)
                // Persist direct injector specs
                DualInjectionPreferences.directInjectorFlowRateCcMin = oldSpec.flowRateCcPerMin
                DualInjectionPreferences.directInjectorFuelPressureBar = oldSpec.fuelPressureBar
                DualInjectionPreferences.directInjectorDeadTimeMs = oldSpec.deadTimeMs
            } catch (e: Exception) {
                errorMessage = e.message ?: "Calculation error"
            }
        }) {
            Text("Calculate DI KRKTE Scale Factor")
        }

        // Results
        errorMessage?.let {
            Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
        scalingResult?.let { result ->
            Surface(
                shape = MaterialTheme.shapes.medium,
                tonalElevation = 2.dp,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("Result", style = MaterialTheme.typography.titleSmall)
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        "KRKTE_GDI scale factor: %.6f".format(java.util.Locale.ROOT, result.scaleFactor),
                        style = MaterialTheme.typography.bodyMedium,
                        fontFamily = FontFamily.Monospace
                    )
                    if (currentKrkteGdi != null) {
                        val newValue = currentKrkteGdi * result.scaleFactor
                        Text(
                            "Current KRKTE_GDI: %.6f  →  New: %.6f".format(java.util.Locale.ROOT, currentKrkteGdi, newValue),
                            style = MaterialTheme.typography.bodyMedium,
                            fontFamily = FontFamily.Monospace
                        )
                    } else {
                        Text(
                            "KRKTE_GDI_new = KRKTE_GDI_old × %.6f".format(java.util.Locale.ROOT, result.scaleFactor),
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

                WritePfiPrerequisiteRow("BIN file", if (binLoaded) binFile.name else "Not loaded", binLoaded)
                WritePfiPrerequisiteRow("KRKTE_GDI map", if (gdiMapConfigured) gdiMap!!.first.tableName else "Not configured", gdiMapConfigured)
                WritePfiPrerequisiteRow("Scale factor", if (scalingResult != null) "%.6f".format(java.util.Locale.ROOT, scalingResult!!.scaleFactor) else "Not calculated", scalingResult != null)
                if (currentKrkteGdi != null) {
                    Text(
                        "KRKTE_GDI in BIN: %.6f ms/%%".format(java.util.Locale.ROOT, currentKrkteGdi),
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(top = 4.dp).testTag("dual-injection-gdi-current")
                    )
                }

                Spacer(modifier = Modifier.height(12.dp))

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Button(onClick = { showWriteConfirmation = true }, enabled = canWrite && writeTarget.isWritable) {
                        Text(writeTarget.writeLabel("KRKTE_GDI"))
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    WriteStatusLine(
                        status = writeStatus,
                        modifier = Modifier.testTag("dual-injection-write-status")
                    )
                }
                WriteTargetNote(writeTarget)

                if (!canWrite) {
                    val message = when {
                        !binLoaded -> "Load a BIN file to write."
                        !gdiMapConfigured -> "Configure the KRKTE_GDI map definition in the Configuration screen."
                        scalingResult == null -> "Calculate a scale factor first."
                        else -> ""
                    }
                    if (message.isNotEmpty()) {
                        Text(message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
                    }
                }
            }
        }
    }

    if (showWriteConfirmation && scalingResult != null && currentKrkteGdi != null) {
        val newValue = currentKrkteGdi * scalingResult!!.scaleFactor
        AlertDialog(
            onDismissRequest = { showWriteConfirmation = false },
            title = { Text(writeTarget.writeQuestion("KRKTE_GDI")) },
            text = { Text("Write %.6f to KRKTE_GDI? (was %.6f)".format(java.util.Locale.ROOT, newValue, currentKrkteGdi)) },
            confirmButton = {
                TextButton(onClick = {
                    showWriteConfirmation = false
                    val gdiTable = KrkteGdiPreferences.getSelectedMap()
                    if (gdiTable != null) {
                        writeStatus = binWriteStatusToDraft { draftBin ->
                            val map = Map3d()
                            map.zAxis = arrayOf(arrayOf(newValue))
                            BinWriter.write(draftBin, gdiTable.first, map)
                        }
                        if (writeStatus == BinWriteStatus.Success) {
                            scalingResult = null
                        }
                    }
                }) { Text("Yes") }
            },
            dismissButton = {
                TextButton(onClick = { showWriteConfirmation = false }) { Text("No") }
            }
        )
    }
}

// ── Split Calculator Tab ──────────────────────────────────────────────

@Composable
private fun SplitCalculatorTab(
    initialKrktePfi: String? = null,
    initialKrkteGdi: String? = null,
    preloadedPfiLogFile: File? = null
) {
    val tq = TqTheme.colors
    val scrollState = rememberScrollState()
    val scope = rememberCoroutineScope()

    var portKrkte by remember { mutableStateOf(initialKrktePfi ?: "") }
    var diKrkte by remember { mutableStateOf(initialKrkteGdi ?: "") }
    var targetLoad by remember { mutableStateOf("150.0") }
    var targetRpm by remember { mutableStateOf("5000.0") }
    var pfiShareSource by remember { mutableStateOf(PfiShareSource.DEFAULT_CURVE) }
    val profileVersion by ProfileManager.profileVersion.collectAsState()
    var manualPfiShare by remember(profileVersion) {
        mutableStateOf(DualInjectionPreferences.portSharePercentDefault.toString())
    }
    var pressureAlreadyCompensated by remember(profileVersion) {
        mutableStateOf(DualInjectionPreferences.krkateAlreadyPressureCompensated)
    }
    var referencePfiPressure by remember(profileVersion) {
        mutableStateOf(DualInjectionPreferences.referencePortDifferentialPressureBar.toString())
    }
    var operatingPfiRailPressure by remember(profileVersion) {
        mutableStateOf(DualInjectionPreferences.portInjectorFuelPressureBar.toString())
    }
    var operatingManifoldPressure by remember(profileVersion) {
        mutableStateOf(DualInjectionPreferences.operatingManifoldPressureBarGauge.toString())
    }
    var referenceGdiPressure by remember(profileVersion) {
        mutableStateOf(DualInjectionPreferences.referenceDirectPressureBarAbsolute.toString())
    }
    var operatingGdiPressure by remember(profileVersion) {
        mutableStateOf(DualInjectionPreferences.directInjectorFuelPressureBar.toString())
    }
    var targetLambdaText by remember { mutableStateOf("1.0") }
    var portDeadTimeText by remember { mutableStateOf("0.0") }
    var diWindowCrankDegText by remember { mutableStateOf("") }
    var useExtendedLoadBins by remember { mutableStateOf(false) }

    var pfiResult by remember { mutableStateOf<PfiShareResult?>(null) }
    var pfi2dResult by remember { mutableStateOf<PfiShare2dResult?>(null) }
    var railDiagnostics by remember { mutableStateOf<FuelRailDiagnosticResult?>(null) }
    var show2dView by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var logStatus by remember { mutableStateOf<String?>(null) }
    var showProgress by remember { mutableStateOf(false) }

    // BIN write state for PFI_SPLIT_WARM
    val binFile by BinFilePreferences.file.collectAsState()
    val binLoaded = binFile.exists() && binFile.isFile
    val writeTarget = rememberWriteTarget()
    val parsedMaps by BinParser.mapList.collectAsState()
    val pfiSplitWarmMap = remember(parsedMaps) {
        parsedMaps.firstOrNull { (d, m) ->
            (d.tableDescription.contains("InjSys_facPrtnPfiGdiHomNrmWrm_GM", ignoreCase = true) ||
                d.tableName.equals("PFI share normal op HOM warm", ignoreCase = true)) &&
                m.zAxis.size >= 2 && (m.zAxis.firstOrNull()?.size ?: 0) >= 2
        }
    }
    var showSplitWriteConfirm by remember { mutableStateOf(false) }
    var splitWriteStatus by remember { mutableStateOf<BinWriteStatus>(BinWriteStatus.Idle) }
    LaunchedEffect(splitWriteStatus) {
        if (splitWriteStatus == BinWriteStatus.Success) { delay(3000); splitWriteStatus = BinWriteStatus.Idle }
    }

    // RPM sweep state
    var sweepLoad by remember { mutableStateOf("100.0") }
    var sweepRows by remember { mutableStateOf<List<RpmSweepRow>>(emptyList()) }

    // Reverse calculator state
    var showReverseCalc by remember { mutableStateOf(false) }
    var reverseTargetDi by remember { mutableStateOf("5.0") }
    var reverseResult by remember { mutableStateOf<ReversePfiResult?>(null) }

    val loadRun = remember { longArrayOf(0L) }

    fun loadPfiLog(logFile: File) {
        val runId = ++loadRun[0]
        showProgress = true
        logStatus = "Loading..."
        pfiResult = PfiShareCalculator.calculateRpmDependentShare()
        pfi2dResult = null
        railDiagnostics = null
        pfiShareSource = PfiShareSource.DEFAULT_CURVE
        show2dView = false
        sweepRows = emptyList()
        reverseResult = null
        errorMessage = null
        scope.launch {
            try {
                val (refined, refined2d, railDiag) = withContext(Dispatchers.IO) {
                    val logData = Med17LogParser().parseLogFile(
                        Med17LogParser.LogType.PFI_SPLIT, logFile
                    )
                    Triple(
                        PfiShareCalculator.refineFromLog(logData),
                        PfiShareCalculator.refineFromLog2d(logData),
                        FuelRailDiagnostics.analyze(logData)
                    )
                }
                if (runId != loadRun[0]) return@launch
                pfiResult = refined
                pfi2dResult = refined2d
                railDiagnostics = railDiag.takeIf { it.hasAnyData }
                val measuredCells = refined2d.provenance.sumOf { row ->
                    row.count { it == GridValueProvenance.MEASURED }
                }
                val hasMeasuredSurface = measuredCells > 0
                pfiShareSource = when {
                    hasMeasuredSurface -> PfiShareSource.LOGGED_SURFACE
                    refined.loggedRpmAxis != null -> PfiShareSource.LOGGED_CURVE
                    else -> PfiShareSource.DEFAULT_CURVE
                }
                logStatus = if (refined.loggedRpmAxis != null) {
                    "✓ Loaded ${refined.loggedRpmAxis!!.size} RPM points from ${logFile.name}" +
                        if (hasMeasuredSurface) {
                            " ($measuredCells measured 2D cells; remaining cells are interpolated/default)"
                        } else {
                            " (RPM-only PFI split signal)"
                        }
                } else {
                    "⚠ No PFI split data found in log"
                }
            } catch (e: Exception) {
                if (runId != loadRun[0]) return@launch
                logStatus = "Error: ${e.message}"
            } finally {
                if (runId == loadRun[0]) showProgress = false
            }
        }
    }

    fun parsedTargetLambda(): Double =
        parseRequiredPositiveDouble(targetLambdaText, "Target Lambda")

    fun parsedPortDeadTimeMs(): Double =
        parseOptionalNonNegativeDouble(portDeadTimeText, "PFI Dead Time (TVUB)")

    fun parsedDiWindowCrankDeg(): Double? =
        diWindowCrankDegText.trim().takeIf { it.isNotEmpty() }?.let {
            parseRequiredPositiveDouble(it, "DI Crank-Angle Window (° CA)")
        }

    fun effectiveDiLimitMs(rpm: Double, diWindowDeg: Double?, diMaxMs: Double = 6.0): Double =
        if (diWindowDeg != null && rpm > 0.0) minOf(diMaxMs, (diWindowDeg / (6.0 * rpm)) * 1000.0) else diMaxMs

    fun pressureContext(): InjectionPressureContext {
        if (pressureAlreadyCompensated) {
            DualInjectionPreferences.krkateAlreadyPressureCompensated = true
            return InjectionPressureContext(mode = PressureCompensationMode.ALREADY_COMPENSATED)
        }
        val context = InjectionPressureContext(
            mode = PressureCompensationMode.REFERENCE_TO_OPERATING,
            referencePfiDifferentialBar = parseRequiredFiniteDouble(referencePfiPressure, "PFI reference differential pressure"),
            operatingPfiRailGaugeBar = parseRequiredFiniteDouble(operatingPfiRailPressure, "PFI operating rail pressure"),
            operatingManifoldGaugeBar = parseRequiredFiniteDouble(operatingManifoldPressure, "Operating manifold pressure"),
            referenceGdiRailBarAbsolute = parseRequiredFiniteDouble(referenceGdiPressure, "GDI reference rail pressure"),
            operatingGdiRailBarAbsolute = parseRequiredFiniteDouble(operatingGdiPressure, "GDI operating rail pressure")
        )
        context.validate()
        DualInjectionPreferences.krkateAlreadyPressureCompensated = false
        DualInjectionPreferences.referencePortDifferentialPressureBar =
            context.referencePfiDifferentialBar
        DualInjectionPreferences.portInjectorFuelPressureBar =
            context.operatingPfiRailGaugeBar
        DualInjectionPreferences.operatingManifoldPressureBarGauge =
            context.operatingManifoldGaugeBar
        DualInjectionPreferences.referenceDirectPressureBarAbsolute =
            context.referenceGdiRailBarAbsolute
        DualInjectionPreferences.directInjectorFuelPressureBar =
            context.operatingGdiRailBarAbsolute
        return context
    }

    fun selectedPfiShare(load: Double, rpm: Double): Double = when (pfiShareSource) {
        PfiShareSource.MANUAL -> parseRequiredFiniteDouble(manualPfiShare, "Manual PFI share").also {
            require(it in 0.0..100.0) {
                "Manual PFI share must be between 0 and 100%"
            }
        }
        PfiShareSource.DEFAULT_CURVE -> PfiShareCalculator.interpolateClamped(
            rpm,
            PfiShareCalculator.DEFAULT_RPM_AXIS,
            PfiShareCalculator.DEFAULT_PFI_SHARE
        )
        PfiShareSource.LOGGED_CURVE -> {
            val result = pfiResult
            if (result?.loggedRpmAxis != null && result.loggedPfiPercent != null) {
                PfiShareCalculator.interpolateClamped(rpm, result.loggedRpmAxis, result.loggedPfiPercent)
            } else {
                throw IllegalArgumentException("Load a log containing a PFI split signal first")
            }
        }
        PfiShareSource.LOGGED_SURFACE -> {
            val result = pfi2dResult
                ?: throw IllegalArgumentException("Load a log containing RPM and load PFI data first")
            Map3d(
                result.loadAxis.toTypedArray(),
                result.rpmAxis.toTypedArray(),
                result.pfiSharePercent2d.map { row -> row.toTypedArray() }.toTypedArray()
            ).lookup(load, rpm)
        }
    }

    fun selectedSweepCurve(load: Double): PfiShareResult = when (pfiShareSource) {
        PfiShareSource.MANUAL -> PfiShareResult(
            rpmAxis = doubleArrayOf(1000.0, 9000.0),
            pfiSharePercent = parseRequiredFiniteDouble(manualPfiShare, "Manual PFI share").also {
                require(it in 0.0..100.0) {
                    "Manual PFI share must be between 0 and 100%"
                }
            }.let { doubleArrayOf(it, it) }
        )
        PfiShareSource.LOGGED_CURVE -> {
            val result = pfiResult
            if (result?.loggedRpmAxis != null && result.loggedPfiPercent != null) {
                PfiShareResult(result.loggedRpmAxis!!, result.loggedPfiPercent!!)
            } else {
                throw IllegalArgumentException("Load a log containing a PFI split signal first")
            }
        }
        PfiShareSource.LOGGED_SURFACE -> {
            val result = pfi2dResult
                ?: throw IllegalArgumentException("Load a log containing RPM and load PFI data first")
            val surface = Map3d(
                result.loadAxis.toTypedArray(),
                result.rpmAxis.toTypedArray(),
                result.pfiSharePercent2d.map { row -> row.toTypedArray() }.toTypedArray()
            )
            PfiShareResult(
                rpmAxis = result.rpmAxis.copyOf(),
                pfiSharePercent = DoubleArray(result.rpmAxis.size) { index ->
                    surface.lookup(load, result.rpmAxis[index])
                }
            )
        }
        PfiShareSource.DEFAULT_CURVE -> PfiShareCalculator.calculateRpmDependentShare()
    }

    // Initialize default curve on first composition
    LaunchedEffect(Unit) {
        if (pfiResult == null) {
            pfiResult = PfiShareCalculator.calculateRpmDependentShare()
        }
    }

    LaunchedEffect(preloadedPfiLogFile) {
        preloadedPfiLogFile?.let(::loadPfiLog)
    }

    // The open car's logs: the revision's one DS1 log is read when the tab opens.
    val toolLogs = rememberToolLogs(LogTool.DUAL_INJECTION)
    LaunchedEffect(toolLogs?.signature) {
        if (preloadedPfiLogFile != null) return@LaunchedEffect
        val logs = toolLogs ?: return@LaunchedEffect
        val log = logs.logs.singleOrNull() ?: run {
            loadRun[0]++
            pfiResult = PfiShareCalculator.calculateRpmDependentShare()
            pfi2dResult = null
            pfiShareSource = PfiShareSource.DEFAULT_CURVE
            show2dView = false
            sweepRows = emptyList()
            reverseResult = null
            logStatus = null
            errorMessage = null
            showProgress = false
            return@LaunchedEffect
        }
        loadPfiLog(log.file)
    }

    // Auto-trigger RPM sweep when initial KRKTE values are provided (screenshot harness)
    LaunchedEffect(pfiResult) {
        if (initialKrktePfi != null && initialKrkteGdi != null && pfiResult != null && sweepRows.isEmpty()) {
            try {
                val load = sweepLoad.parseDecimalOrNull() ?: return@LaunchedEffect
                val portVal = portKrkte.parseDecimalOrNull() ?: return@LaunchedEffect
                val diVal = diKrkte.parseDecimalOrNull() ?: return@LaunchedEffect
                sweepRows = PfiShareCalculator.calculateRpmSweep(
                    loadPercent = load,
                    pfiShareCurve = selectedSweepCurve(load),
                    portKrkte = portVal,
                    directKrkte = diVal,
                    pressureContext = pressureContext()
                )
            } catch (_: Exception) { }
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
                    Button(onClick = {
                        pfiResult = PfiShareCalculator.calculateRpmDependentShare()
                        pfi2dResult = null
                        pfiShareSource = PfiShareSource.DEFAULT_CURVE
                        show2dView = false
                        sweepRows = emptyList()
                        reverseResult = null
                        logStatus = "Reset to default curve"
                    }, colors = ButtonDefaults.outlinedButtonColors()) {
                        Text("Reset to Default")
                    }
                }
                if (showProgress) {
                    Spacer(modifier = Modifier.height(4.dp))
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                logStatus?.let {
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
        railDiagnostics?.let { rail ->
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
                                java.util.Locale.ROOT,
                                "HPFP (GDI rail): %.1f – %.1f bar (droop %.1f%% across %d samples)",
                                rail.hpfpMinBar, rail.hpfpMaxBar, rail.hpfpDroopPct ?: 0.0, rail.hpfpSampleCount
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                    if (rail.lpfpSampleCount > 0 && rail.lpfpMinBar != null && rail.lpfpMaxBar != null) {
                        val diffNote = rail.lpfpMinDifferentialBar?.let {
                            String.format(java.util.Locale.ROOT, " · min ΔP %.2f bar", it)
                        } ?: ""
                        Text(
                            String.format(
                                java.util.Locale.ROOT,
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
        pfiResult?.let { result ->
            Surface(
                shape = MaterialTheme.shapes.medium,
                tonalElevation = 1.dp,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("Default PFI Share Curve", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    Spacer(modifier = Modifier.height(8.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text("RPM", modifier = Modifier.width(50.dp), style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace)
                        for (rpm in result.rpmAxis) {
                            Text("%.0f".format(java.util.Locale.ROOT, rpm), modifier = Modifier.weight(1f), style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace)
                        }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text("PFI%", modifier = Modifier.width(50.dp), style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold)
                        for (pfi in result.pfiSharePercent) {
                            Text("%.0f".format(java.util.Locale.ROOT, pfi), modifier = Modifier.weight(1f), style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold)
                        }
                    }

                    // Logged curve overlay
                    if (result.loggedRpmAxis != null && result.loggedPfiPercent != null) {
                        Spacer(modifier = Modifier.height(12.dp))
                        Text("Logged PFI Share (from log)", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                        Spacer(modifier = Modifier.height(4.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text("RPM", modifier = Modifier.width(50.dp), style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace)
                            for (rpm in result.loggedRpmAxis!!) {
                                Text("%.0f".format(java.util.Locale.ROOT, rpm), modifier = Modifier.weight(1f), style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace)
                            }
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text("PFI%", modifier = Modifier.width(50.dp), style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                            for (pfi in result.loggedPfiPercent!!) {
                                Text("%.1f".format(java.util.Locale.ROOT, pfi), modifier = Modifier.weight(1f), style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                            }
                        }
                    }
                }
            }
        }

        // 1D / 2D View Toggle (only visible when 2D data is available)
        if (pfi2dResult != null) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text("View:", style = MaterialTheme.typography.labelMedium)
                FilterChip(
                    selected = !show2dView,
                    onClick = { show2dView = false },
                    label = { Text("1D (RPM)") }
                )
                FilterChip(
                    selected = show2dView,
                    onClick = { show2dView = true },
                    label = { Text("2D (RPM × Load)") }
                )
            }
        }

        // 2D PFI Share Surface
        if (show2dView && pfi2dResult != null) {
            val result2d = pfi2dResult!!
            Surface(
                shape = MaterialTheme.shapes.medium,
                tonalElevation = 1.dp,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text(
                        "PFI Share Surface (RPM × Load %)",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        "Rows = RPM, Columns = Load %. " +
                            "Green = ≥5 samples, Yellow = 1–4 samples, Default = interpolated.",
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
                    OutlinedTextField(value = portKrkte, onValueChange = { portKrkte = it }, label = { Text("KRKTE_PFI (ms/%)") }, modifier = Modifier.weight(1f).testTag("pfi-krkte-port"), singleLine = true)
                    OutlinedTextField(value = diKrkte, onValueChange = { diKrkte = it }, label = { Text("KRKTE_GDI (ms/%)") }, modifier = Modifier.weight(1f).testTag("pfi-krkte-direct"), singleLine = true)
                }
                Spacer(modifier = Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedTextField(value = targetRpm, onValueChange = { targetRpm = it }, label = { Text("RPM") }, modifier = Modifier.weight(1f).testTag("pfi-target-rpm"), singleLine = true)
                    OutlinedTextField(value = targetLoad, onValueChange = { targetLoad = it }, label = { Text("Target Load (%)") }, modifier = Modifier.weight(1f).testTag("pfi-target-load"), singleLine = true)
                }
                Spacer(modifier = Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedTextField(
                        value = targetLambdaText,
                        onValueChange = { targetLambdaText = it },
                        label = { Text("Target Lambda (1.0 stoich, ~0.80 WOT)") },
                        modifier = Modifier.weight(1f).testTag("pfi-target-lambda"),
                        singleLine = true
                    )
                    OutlinedTextField(
                        value = portDeadTimeText,
                        onValueChange = { portDeadTimeText = it },
                        label = { Text("PFI Dead Time TVUB (ms)") },
                        modifier = Modifier.weight(1f).testTag("pfi-dead-time"),
                        singleLine = true
                    )
                    OutlinedTextField(
                        value = diWindowCrankDegText,
                        onValueChange = { diWindowCrankDegText = it },
                        label = { Text("DI Window (° CA, blank = 6 ms)") },
                        modifier = Modifier.weight(1f).testTag("pfi-di-crank-deg"),
                        singleLine = true
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))
                Text("PFI share source", style = MaterialTheme.typography.labelMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(
                        selected = pfiShareSource == PfiShareSource.MANUAL,
                        onClick = { pfiShareSource = PfiShareSource.MANUAL },
                        label = { Text("Manual") }
                    )
                    FilterChip(
                        selected = pfiShareSource == PfiShareSource.DEFAULT_CURVE,
                        onClick = { pfiShareSource = PfiShareSource.DEFAULT_CURVE },
                        label = { Text("Default RPM") }
                    )
                    FilterChip(
                        selected = pfiShareSource == PfiShareSource.LOGGED_CURVE,
                        onClick = { pfiShareSource = PfiShareSource.LOGGED_CURVE },
                        enabled = pfiResult?.loggedRpmAxis != null,
                        label = { Text("Logged RPM") }
                    )
                    FilterChip(
                        selected = pfiShareSource == PfiShareSource.LOGGED_SURFACE,
                        onClick = { pfiShareSource = PfiShareSource.LOGGED_SURFACE },
                        enabled = pfi2dResult?.provenance?.any { row ->
                            row.any { it == GridValueProvenance.MEASURED }
                        } == true,
                        label = { Text("Logged RPM × load") }
                    )
                }
                if (pfiShareSource == PfiShareSource.MANUAL) {
                    OutlinedTextField(
                        value = manualPfiShare,
                        onValueChange = { manualPfiShare = it },
                        label = { Text("Manual PFI share (%)") },
                        modifier = Modifier.width(220.dp).testTag("pfi-manual-share"),
                        singleLine = true
                    )
                }

                Spacer(modifier = Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(
                        checked = pressureAlreadyCompensated,
                        modifier = Modifier.testTag("pfi-pressure-compensated"),
                        onCheckedChange = {
                            pressureAlreadyCompensated = it
                            DualInjectionPreferences.krkateAlreadyPressureCompensated = it
                        }
                    )
                    Text("Entered KRKATE values are already compensated for operating pressure")
                }
                AnimatedVisibility(!pressureAlreadyCompensated) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            "Pressure correction: effective KRKATE = entered KRKATE × √(reference pressure / operating pressure)",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                referencePfiPressure,
                                { referencePfiPressure = it },
                                label = { Text("PFI reference ΔP (bar)") },
                                modifier = Modifier.weight(1f),
                                singleLine = true
                            )
                            OutlinedTextField(
                                operatingPfiRailPressure,
                                { operatingPfiRailPressure = it },
                                label = { Text("PFI rail gauge (bar)") },
                                modifier = Modifier.weight(1f),
                                singleLine = true
                            )
                            OutlinedTextField(
                                operatingManifoldPressure,
                                { operatingManifoldPressure = it },
                                label = { Text("Manifold gauge (bar)") },
                                modifier = Modifier.weight(1f),
                                singleLine = true
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(
                                referenceGdiPressure,
                                { referenceGdiPressure = it },
                                label = { Text("GDI reference rail abs (bar)") },
                                modifier = Modifier.weight(1f),
                                singleLine = true
                            )
                            OutlinedTextField(
                                operatingGdiPressure,
                                { operatingGdiPressure = it },
                                label = { Text("GDI operating rail abs (bar)") },
                                modifier = Modifier.weight(1f),
                                singleLine = true
                            )
                        }
                    }
                }
            }
        }

        // Calculate
        Button(
            modifier = Modifier.testTag("pfi-calculate"),
            onClick = {
            errorMessage = null
            if (logStatus?.contains("on-time:") == true) logStatus = null
            try {
                val pKrkte = parseRequiredPositiveDouble(portKrkte, "KRKTE_PFI")
                val dKrkte = parseRequiredPositiveDouble(diKrkte, "KRKTE_GDI")
                val load = parseRequiredPositiveDouble(targetLoad, "Target load")
                val rpm = parseRequiredPositiveDouble(targetRpm, "RPM")

                val sharePercent = selectedPfiShare(load, rpm)
                val context = pressureContext()
                val lambda = parsedTargetLambda()
                val deadTime = parsedPortDeadTimeMs()
                val diWindowDeg = parsedDiWindowCrankDeg()
                val diLimitMs = effectiveDiLimitMs(rpm, diWindowDeg)
                val calculation = PfiShareCalculator.calculateInjectionOnTime(
                    rpm = rpm,
                    loadPercent = load,
                    pfiSharePercent = sharePercent,
                    portKrkte = pKrkte,
                    directKrkte = dKrkte,
                    pressureContext = context,
                    targetLambda = lambda,
                    portDeadTimeMs = deadTime,
                    diWindowCrankDeg = diWindowDeg
                )

                errorMessage = null
                val pfiDutyPct = if (calculation.availableWindowMs > 0.0) {
                    (calculation.portOnTimeMs / calculation.availableWindowMs) * 100.0
                } else 0.0
                val diUsagePct = if (diLimitMs > 0.0) {
                    (calculation.directOnTimeMs / diLimitMs) * 100.0
                } else 0.0
                // Build result display inline
                val result = buildString {
                    appendLine(
                        "RPM: %.0f  |  PFI Share: %.1f%% (%s)  |  Available window: %.2f ms"
                            .format(java.util.Locale.ROOT, rpm, calculation.pfiSharePercent, pfiShareSource.name, calculation.availableWindowMs)
                    )
                    appendLine(
                        "Effective KRKATE: PFI %.5f, GDI %.5f"
                            .format(java.util.Locale.ROOT, calculation.effectivePortKrkte, calculation.effectiveDirectKrkte)
                    )
                    appendLine("Port (PFI) on-time:   %.4f ms".format(java.util.Locale.ROOT, calculation.portOnTimeMs))
                    appendLine("Direct (GDI) on-time: %.4f ms".format(java.util.Locale.ROOT, calculation.directOnTimeMs))
                    appendLine(
                        "Total on-time:        %.4f ms"
                            .format(java.util.Locale.ROOT, calculation.portOnTimeMs + calculation.directOnTimeMs)
                    )
                    appendLine(
                        "PFI duty:             %.1f%% of %.2f ms cycle window  |  GDI limit usage: %.1f%% of %.2f ms"
                            .format(java.util.Locale.ROOT, pfiDutyPct, calculation.availableWindowMs, diUsagePct, diLimitMs)
                    )
                    if (calculation.portOnTimeMs > calculation.availableWindowMs * 0.85) {
                        appendLine("⚠ PFI on-time exceeds 85% of available window — consider reducing PFI share at this RPM")
                    }
                    if (calculation.status == InjectorStatus.DI_OVER_LIMIT ||
                        calculation.status == InjectorStatus.DI_NEAR_LIMIT
                    ) {
                        appendLine("⚠ GDI on-time is near/over the configured DI limit")
                    }
                }
                // Store result in errorMessage field (reusing for simplicity)
                logStatus = result
                DualInjectionPreferences.portSharePercentDefault = sharePercent
            } catch (e: Exception) {
                if (logStatus?.contains("on-time:") == true) logStatus = null
                errorMessage = e.message ?: "Calculation error"
            }
            }
        ) {
            Text("Calculate at RPM")
        }

        errorMessage?.let {
            Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }

        // Result display — reuse logStatus but only if it looks like a result (multi-line)
        logStatus?.let { status ->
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
                        "Enter KRKTE values above, then set the sweep load and press Calculate Sweep.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    OutlinedTextField(
                        value = sweepLoad,
                        onValueChange = { sweepLoad = it },
                        label = { Text("Sweep Load (%)") },
                        modifier = Modifier.width(160.dp),
                        singleLine = true
                    )
                    Button(onClick = {
                        errorMessage = null
                        sweepRows = emptyList()
                        try {
                            val pKrkte = parseRequiredPositiveDouble(portKrkte, "KRKTE_PFI")
                            val dKrkte = parseRequiredPositiveDouble(diKrkte, "KRKTE_GDI")
                            val load = parseRequiredPositiveDouble(sweepLoad, "Sweep load")

                            sweepRows = PfiShareCalculator.calculateRpmSweep(
                                loadPercent = load,
                                pfiShareCurve = selectedSweepCurve(load),
                                portKrkte = pKrkte,
                                directKrkte = dKrkte,
                                pressureContext = pressureContext(),
                                targetLambda = parsedTargetLambda(),
                                portDeadTimeMs = parsedPortDeadTimeMs(),
                                diWindowCrankDeg = parsedDiWindowCrankDeg()
                            )
                        } catch (e: Exception) {
                            errorMessage = e.message ?: "Sweep calculation error"
                        }
                    }) {
                        Text("Calculate Sweep")
                    }
                }

                if (sweepRows.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(12.dp))
                    // Header row
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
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
                    val activeDiDeg = diWindowCrankDegText.trim().parseDecimalOrNull()?.takeIf { it > 0.0 }
                    // Data rows
                    for (row in sweepRows) {
                        val rowColor = when (row.status) {
                            InjectorStatus.OK -> TqTheme.colors.ok
                            InjectorStatus.DI_NEAR_LIMIT -> TqTheme.colors.chart[8]
                            InjectorStatus.DI_OVER_LIMIT -> TqTheme.colors.bad
                            InjectorStatus.PFI_NEAR_LIMIT -> Color(0xFFFF9800.toInt())
                        }
                        val cellStyle = MaterialTheme.typography.bodySmall.copy(
                            fontFamily = FontFamily.Monospace
                        )
                        val cycleMs = if (row.rpm > 0.0) 120_000.0 / row.rpm else Double.MAX_VALUE
                        val pfiDuty = (row.portOnTimeMs / cycleMs) * 100.0
                        val diLim = effectiveDiLimitMs(row.rpm, activeDiDeg)
                        val diPct = if (diLim > 0.0) (row.directOnTimeMs / diLim) * 100.0 else 0.0
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text("%.0f".format(java.util.Locale.ROOT, row.rpm), modifier = Modifier.weight(0.9f), style = cellStyle)
                            Text("%.1f".format(java.util.Locale.ROOT, row.pfiSharePercent), modifier = Modifier.weight(0.8f), style = cellStyle)
                            Text("%.3f".format(java.util.Locale.ROOT, row.portOnTimeMs), modifier = Modifier.weight(1f), style = cellStyle)
                            Text("%.1f%%".format(java.util.Locale.ROOT, pfiDuty), modifier = Modifier.weight(1f), style = cellStyle, color = if (row.status == InjectorStatus.PFI_NEAR_LIMIT) rowColor else Color.Unspecified)
                            Text("%.3f".format(java.util.Locale.ROOT, row.directOnTimeMs), modifier = Modifier.weight(1f), style = cellStyle, color = if (row.status == InjectorStatus.DI_OVER_LIMIT || row.status == InjectorStatus.DI_NEAR_LIMIT) rowColor else Color.Unspecified)
                            Text("%.1f%%".format(java.util.Locale.ROOT, diPct), modifier = Modifier.weight(1f), style = cellStyle, color = if (row.status == InjectorStatus.DI_OVER_LIMIT || row.status == InjectorStatus.DI_NEAR_LIMIT) rowColor else Color.Unspecified)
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
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text("Reverse PFI Share Calculator", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    FilterChip(
                        selected = showReverseCalc,
                        modifier = Modifier.testTag("pfi-reverse-toggle"),
                        onClick = { showReverseCalc = !showReverseCalc },
                        label = { Text(if (showReverseCalc) "Hide" else "Show") }
                    )
                }

                AnimatedVisibility(visible = showReverseCalc) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            "Given a target max DI on-time, computes the PFI share needed at each RPM × load " +
                                "point to stay within that limit. Enter KRKTE values above first.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            OutlinedTextField(
                                value = reverseTargetDi,
                                onValueChange = { reverseTargetDi = it },
                                label = { Text("Target DI On-Time (ms)") },
                                modifier = Modifier.width(200.dp).testTag("pfi-reverse-target-di"),
                                singleLine = true
                            )
                            FilterChip(
                                selected = !useExtendedLoadBins,
                                onClick = { useExtendedLoadBins = false },
                                label = { Text("20–200% Load") },
                                modifier = Modifier.testTag("pfi-reverse-bins-standard")
                            )
                            FilterChip(
                                selected = useExtendedLoadBins,
                                onClick = { useExtendedLoadBins = true },
                                label = { Text("20–360% High-Boost") },
                                modifier = Modifier.testTag("pfi-reverse-bins-extended")
                            )
                            Button(
                                modifier = Modifier.testTag("pfi-reverse-calculate"),
                                onClick = {
                                errorMessage = null
                                reverseResult = null
                                try {
                                    val pKrkte = parseRequiredPositiveDouble(portKrkte, "KRKTE_PFI")
                                    val dKrkte = parseRequiredPositiveDouble(diKrkte, "KRKTE_GDI")
                                    val targetDi = parseRequiredPositiveDouble(reverseTargetDi, "Target DI on-time")

                                    reverseResult = PfiShareCalculator.reverseCalculate(
                                        targetDiOnTimeMs = targetDi,
                                        rpmBins = PfiShareCalculator.DEFAULT_2D_RPM_BINS,
                                        loadBins = if (useExtendedLoadBins) {
                                            PfiShareCalculator.EXTENDED_2D_LOAD_BINS
                                        } else {
                                            PfiShareCalculator.DEFAULT_2D_LOAD_BINS
                                        },
                                        portKrkte = pKrkte,
                                        directKrkte = dKrkte,
                                        pressureContext = pressureContext(),
                                        targetLambda = parsedTargetLambda(),
                                        portDeadTimeMs = parsedPortDeadTimeMs(),
                                        diWindowCrankDeg = parsedDiWindowCrankDeg()
                                    )
                                } catch (e: Exception) {
                                    errorMessage = e.message ?: "Reverse calculation error"
                                }
                                }
                            ) {
                                Text("Calculate")
                            }
                        }

                        reverseResult?.let { result ->
                            Spacer(modifier = Modifier.height(8.dp))
                            Text(
                                "Suggested PFI Share (%) — RPM × Load",
                                style = MaterialTheme.typography.titleSmall
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                "Green = OK, Yellow = DI near limit, Red = DI over limit, Orange = PFI near limit.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            val map3d = Map3d(
                                result.loadAxis.map { it }.toTypedArray(),
                                result.rpmAxis.map { it }.toTypedArray(),
                                result.suggestedPfiShare.map { row -> row.map { it }.toTypedArray() }.toTypedArray()
                            )
                            MapTable(
                                map = map3d,
                                modifier = Modifier.heightIn(max = 400.dp),
                                editable = false,
                                testTagPrefix = "pfi-reverse",
                                cellColorProvider = { r, c ->
                                    when (result.constraintFlags[r][c]) {
                                        InjectorStatus.OK -> tq.lime.copy(alpha = 0.125f)
                                        InjectorStatus.DI_NEAR_LIMIT -> tq.chart[8].copy(alpha = 0.25f)
                                        InjectorStatus.DI_OVER_LIMIT -> tq.coral.copy(alpha = 0.25f)
                                        InjectorStatus.PFI_NEAR_LIMIT -> Color(0x40FF9800.toInt())
                                    }
                                }
                            )
                            Spacer(modifier = Modifier.height(10.dp))
                            if (pfiSplitWarmMap != null) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                                ) {
                                    Button(
                                        onClick = { showSplitWriteConfirm = true },
                                        enabled = binLoaded && writeTarget.isWritable,
                                        modifier = Modifier.testTag("pfi-write-split-warm")
                                    ) {
                                        Text(writeTarget.writeLabel("PFI_SPLIT_WARM"))
                                    }
                                    WriteStatusLine(
                                        status = splitWriteStatus,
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

    if (showSplitWriteConfirm && reverseResult != null && pfiSplitWarmMap != null) {
        val (def, binMap) = pfiSplitWarmMap
        AlertDialog(
            onDismissRequest = { showSplitWriteConfirm = false },
            title = { Text(writeTarget.writeQuestion("PFI_SPLIT_WARM")) },
            text = { Text("Resample and write the suggested PFI share grid onto ${def.tableName} (${binMap.yAxis.size}×${binMap.xAxis.size})? Axes remain untouched.") },
            confirmButton = {
                TextButton(
                    modifier = Modifier.testTag("write-confirm-yes"),
                    onClick = {
                        showSplitWriteConfirm = false
                        val zOnly = PfiShareCalculator.resampleForPfiSplitMap(reverseResult!!, binMap)
                        splitWriteStatus = binWriteStatusToDraft { draftBin ->
                            BinWriter.write(draftBin, def, zOnly)
                        }
                    }
                ) { Text("Yes") }
            },
            dismissButton = {
                TextButton(onClick = { showSplitWriteConfirm = false }) { Text("No") }
            }
        )
    }
}

private fun parseTvubPairs(input: String): Map<Double, Double> {
    if (input.isBlank()) return emptyMap()
    val result = linkedMapOf<Double, Double>()
    val entries = if (';' in input || '\n' in input) input.split(';', '\n') else input.split(",")
    for (rawPair in entries) {
        val pair = rawPair.trim()
        if (pair.isEmpty()) continue
        val parts = pair.split(":")
        require(parts.size == 2) { "Invalid TVUB pair '$pair'. Expected voltage:deadtime (e.g., 14.0:0.78)." }
        val v = parts[0].parseDecimalOrNull() ?: throw IllegalArgumentException("TVUB voltage must be finite.")
        val dt = parts[1].parseDecimalOrNull() ?: throw IllegalArgumentException("TVUB dead time must be finite.")
        require(v > 0.0 && dt >= 0.0) { "TVUB voltage must be > 0 and dead time >= 0." }
        result[v] = dt
    }
    return result
}

private fun parseRequiredFiniteDouble(raw: String, label: String): Double {
    val trimmed = raw.trim()
    require(trimmed.isNotEmpty()) { "$label is required" }
    val parsed = trimmed.parseDecimalOrNull()
        ?: throw IllegalArgumentException("$label must be a finite number")
    require(parsed.isFinite()) { "$label must be a finite number" }
    return parsed
}

private fun parseRequiredPositiveDouble(raw: String, label: String): Double {
    val parsed = parseRequiredFiniteDouble(raw, label)
    require(parsed > 0.0) { "$label must be positive" }
    return parsed
}

private fun parseOptionalNonNegativeDouble(raw: String, label: String): Double {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return 0.0
    val parsed = trimmed.parseDecimalOrNull()
        ?: throw IllegalArgumentException("$label must be a finite non-negative number")
    require(parsed.isFinite() && parsed >= 0.0) {
        "$label must be a finite non-negative number"
    }
    return parsed
}
