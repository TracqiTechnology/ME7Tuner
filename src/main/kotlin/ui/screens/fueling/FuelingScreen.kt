package ui.screens.fueling

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import data.model.EcuPlatform
import data.model.StabilityLevel
import data.parser.bin.BinParser
import data.parser.xdf.TableDefinition
import data.preferences.bin.BinFilePreferences
import data.preferences.krkte.KrktePreferences
import data.preferences.platform.EcuPlatformPreference
import data.preferences.tvub.TvubPfiPreferences
import data.writer.BinWriter
import domain.math.map.Map3d
import domain.model.fkkvs.FkkvsAnalysisResult
import domain.model.fkkvs.FkkvsAnalyzer
import domain.model.injector.InjectorScalingSolver
import domain.model.injector.InjectorSpec
import domain.model.injector.KrkteScalingResult
import domain.model.injector.TvubResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import ui.components.BinWriteStatus
import ui.components.MapTable
import ui.components.ParameterField
import ui.components.StabilityBadge
import ui.components.WriteStatusLine
import ui.components.WriteTargetNote
import ui.components.binWriteStatusToDraft
import ui.components.isWritable
import ui.components.parseDecimalOrNull
import ui.components.rememberWriteTarget
import ui.components.writeLabel
import ui.components.writeQuestion
import ui.screens.krkte.KrkteScreen
import ui.screens.logs.LogTool
import ui.screens.logs.ToolLogsBar
import ui.screens.logs.rememberToolLogs
import java.util.Locale

private fun findTableInBin(
    mapList: List<Pair<TableDefinition, Map3d>>,
    vararg exactTitles: String
): Pair<TableDefinition, Map3d>? {
    for (title in exactTitles) {
        mapList.firstOrNull { (def, map) ->
            def.tableName.equals(title, ignoreCase = true) && map.zAxis.isNotEmpty()
        }?.let { return it }
    }
    for (title in exactTitles) {
        mapList.firstOrNull { (def, map) ->
            (def.tableName.contains(title, ignoreCase = true) ||
                def.tableDescription.contains(title, ignoreCase = true)) && map.zAxis.isNotEmpty()
        }?.let { return it }
    }
    return null
}

/**
 * Consolidated Fueling screen with tabs for:
 * 1. KRKTE — Fuel injector constant calculator
 * 2. Injector Scaling — KRKTE cross-check, TVUB dead time write, and TEMIN minimum pulse width write
 * 3. FKKVS (ME7/MED9) — 16×16 fuel-system linearization analyzer and write
 */
@Composable
fun FuelingScreen() {
    var selectedTab by remember { mutableStateOf(0) }
    val platform = EcuPlatformPreference.platform
    val isMed17 = platform == EcuPlatform.MED17
    val isMed9 = platform == EcuPlatform.MED9
    val isMotronic = platform == EcuPlatform.MOTRONIC
    val krkteLabel = when {
        isMed17 || isMed9 -> "KRKATE"
        isMotronic -> "FGAT0"
        else -> "KRKTE"
    }
    val tabTitles = if (isMed17 || isMotronic) {
        listOf(krkteLabel, "Injector Scaling")
    } else {
        listOf(krkteLabel, "Injector Scaling", "FKKVS")
    }
    val safeTab = selectedTab.coerceIn(0, tabTitles.lastIndex)

    Column(modifier = Modifier.fillMaxSize()) {
        PrimaryTabRow(selectedTabIndex = safeTab) {
            tabTitles.forEachIndexed { index, title ->
                Tab(
                    selected = safeTab == index,
                    onClick = { selectedTab = index },
                    modifier = Modifier.testTag("fueling-tab-${title.lowercase(Locale.ROOT).replace(" ", "-")}"),
                    text = {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(title)
                            if (title == "FKKVS") {
                                StabilityBadge(StabilityLevel.BETA, compact = true)
                            }
                        }
                    }
                )
            }
        }

        when (safeTab) {
            0 -> KrkteScreen()
            1 -> InjectorScalingTab()
            2 -> FkkvsTab()
        }
    }
}

// ── Injector Scaling Tab ──────────────────────────────────────────────

@Composable
private fun InjectorScalingTab() {
    val scrollState = rememberScrollState()
    val isMed17 = EcuPlatformPreference.platform == EcuPlatform.MED17
    val isMed9 = EcuPlatformPreference.platform == EcuPlatform.MED9

    // Old injector specs
    var oldFlowRate by remember { mutableStateOf("") }
    var oldPressure by remember { mutableStateOf("3.0") }
    var oldOperatingPressure by remember { mutableStateOf("") }
    var oldDeadTime by remember { mutableStateOf("") }

    // New injector specs
    var newFlowRate by remember { mutableStateOf("") }
    var newPressure by remember { mutableStateOf("3.0") }
    var newOperatingPressure by remember { mutableStateOf("") }
    var newDeadTime by remember { mutableStateOf("") }

    // New injector TVUB voltage table (comma-separated pairs)
    var newTvubData by remember { mutableStateOf("") }

    // Results
    var scalingResult by remember { mutableStateOf<KrkteScalingResult?>(null) }
    var tvubResult by remember { mutableStateOf<TvubResult?>(null) }
    var errorMessage by remember { mutableStateOf<String?>(null) }

    // BIN tables for direct TVUB & TEMIN writes
    val mapList by BinParser.mapList.collectAsState()
    val binFile by BinFilePreferences.file.collectAsState()
    val binLoaded = binFile.exists() && binFile.isFile
    val writeTarget = rememberWriteTarget()

    val tvubPair = remember(mapList, isMed17) {
        if (isMed17) TvubPfiPreferences.getSelectedMap() ?: findTableInBin(mapList, "TVUB_PFI", "TVUBAT", "TVUB")
        else findTableInBin(mapList, "TVUB", "TVUBAT")
    }
    val teminPair = remember(mapList) { findTableInBin(mapList, "TEMIN") }
    val teminVaPair = remember(mapList) { findTableInBin(mapList, "TEMINVA") }
    val currentBinKrkte = remember(mapList) {
        KrktePreferences.getSelectedMap()?.second?.zAxis?.firstOrNull()?.firstOrNull()
            ?: findTableInBin(mapList, "KRKTE", "KRKATE")?.second?.zAxis?.firstOrNull()?.firstOrNull()
    }
    val currentTeminMs = teminPair?.second?.zAxis?.firstOrNull()?.firstOrNull()
    val currentTeminVaMs = teminVaPair?.second?.zAxis?.firstOrNull()?.firstOrNull()

    var showTvubWriteConfirm by remember { mutableStateOf(false) }
    var tvubWriteStatus by remember { mutableStateOf<BinWriteStatus>(BinWriteStatus.Idle) }
    LaunchedEffect(tvubWriteStatus) {
        if (tvubWriteStatus == BinWriteStatus.Success) { delay(3000); tvubWriteStatus = BinWriteStatus.Idle }
    }

    var idleLoadText by remember { mutableStateOf("20.0") }
    var targetTeminText by remember(currentTeminMs) {
        mutableStateOf(currentTeminMs?.let { String.format(Locale.ROOT, "%.3f", it) } ?: "")
    }
    var alsoWriteTeminVa by remember { mutableStateOf(true) }
    var showTeminWriteConfirm by remember { mutableStateOf(false) }
    var teminWriteStatus by remember { mutableStateOf<BinWriteStatus>(BinWriteStatus.Idle) }
    LaunchedEffect(teminWriteStatus) {
        if (teminWriteStatus == BinWriteStatus.Success) { delay(3000); teminWriteStatus = BinWriteStatus.Idle }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        val krkteLabel = if (isMed17 || isMed9) "KRKATE" else "KRKTE"
        // --- Header ---
        Surface(
            shape = MaterialTheme.shapes.medium,
            tonalElevation = 1.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("Injector Scaling Calculator", style = MaterialTheme.typography.titleMedium)
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    "Compute $krkteLabel scale factor and TVUB dead time table when swapping " +
                        "injectors. " + when {
                            isMed17 -> "In MED17, injection time for port injectors is computed as:"
                            isMed9 -> "In MED9, injection time for direct injectors is computed as:"
                            else -> "In ME7, injection time is computed as:"
                        },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    when {
                        isMed17 -> "te_pfi = rk_w × KRKATE_PFI × portShare + TVUB_PFI(ubat)"
                        isMed9 -> "te = rk_w × KRKATE + TVUB(ubat)"
                        else -> "te = rk_w × KRKTE + TVUB(ubat)"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    "$krkteLabel is a scalar constant [ms/%]. When changing injectors:",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    "Q_eff = Q_rated × √(P_operating / P_rated)   ⇒   ${krkteLabel}_new = ${krkteLabel}_old × (Q_eff_old / Q_eff_new)",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace
                )
            }
        }

        // --- Old Injector ---
        Surface(
            shape = MaterialTheme.shapes.medium,
            tonalElevation = 1.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("Stock Injector", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                Spacer(modifier = Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth()) {
                    ParameterField(
                        value = oldFlowRate,
                        onValueChange = { oldFlowRate = it },
                        label = "Flow Rate (cc/min)",
                        tooltip = "Static injector flow rate at the rated fuel pressure (cc/min). Used as the baseline for scaling to new injectors.",
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.weight(1f)
                    )
                    ParameterField(
                        value = oldPressure,
                        onValueChange = { oldPressure = it },
                        label = "Fuel Pressure (bar, gauge)",
                        tooltip = when {
                            isMed17 -> "Datasheet test pressure at which the stock injector flow rate was rated. MED17 port injectors are typically rated at 3.0 bar gauge."
                            isMed9 -> "Datasheet test pressure at which the stock injector flow rate was rated (e.g. 100 bar for MED9 DI)."
                            else -> "Datasheet test pressure at which the stock injector flow rate was rated (typically 3.0 bar gauge for ME7)."
                        },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.weight(1f)
                    )
                    ParameterField(
                        value = oldOperatingPressure,
                        onValueChange = { oldOperatingPressure = it },
                        label = "Operating Rail (bar, gauge)",
                        tooltip = "Actual operating fuel rail pressure (bar gauge) for the stock setup. Leave blank if running at the rated pressure (e.g. 4.0 bar FPR with 3.0 bar rated injectors).",
                        placeholder = { Text(oldPressure.ifBlank { "3.0" }) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.weight(1f)
                    )
                    ParameterField(
                        value = oldDeadTime,
                        onValueChange = { oldDeadTime = it },
                        label = "Dead Time @ 14V (ms)",
                        tooltip = when {
                            isMed17 -> "Injector opening delay at 14V battery voltage (ms). MED17 compensates for this via the TVUB map. Stock port injectors are typically 0.7–1.0 ms."
                            isMed9 -> "Injector opening delay at 14V battery voltage (ms). MED9 compensates for this via the TVUB map. Direct injectors typically have shorter dead times."
                            else -> "Injector opening delay at 14V battery voltage (ms). ME7 compensates for this via the TVUB map. Stock injectors are typically 0.7–1.0 ms."
                        },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }

        // --- New Injector ---
        Surface(
            shape = MaterialTheme.shapes.medium,
            tonalElevation = 1.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("New Injector", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                Spacer(modifier = Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxWidth()) {
                    ParameterField(
                        value = newFlowRate,
                        onValueChange = { newFlowRate = it },
                        label = "Flow Rate (cc/min)",
                        tooltip = "Static flow rate of the new/upgraded injectors at their rated pressure. Used to compute the $krkteLabel scaling ratio.",
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.weight(1f)
                    )
                    ParameterField(
                        value = newPressure,
                        onValueChange = { newPressure = it },
                        label = "Fuel Pressure (bar, gauge)",
                        tooltip = "Datasheet test pressure at which the new injector flow rate was measured (typically 3.0 bar gauge).",
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.weight(1f)
                    )
                    ParameterField(
                        value = newOperatingPressure,
                        onValueChange = { newOperatingPressure = it },
                        label = "Operating Rail (bar, gauge)",
                        tooltip = "Actual operating fuel rail pressure (bar gauge) for the new setup (e.g. 4.0 bar FPR on ME7 2.7T). Leave blank if equal to rated pressure.",
                        placeholder = { Text(newPressure.ifBlank { "3.0" }) },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.weight(1f)
                    )
                    ParameterField(
                        value = newDeadTime,
                        onValueChange = { newDeadTime = it },
                        label = "Dead Time @ 14V (ms)",
                        tooltip = "Injector opening delay of the new injectors at 14V. Larger injectors often have longer dead times. Used to generate the TVUB compensation table.",
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                        modifier = Modifier.weight(1f)
                    )
                }

                Spacer(modifier = Modifier.height(12.dp))

                ParameterField(
                    value = newTvubData,
                    onValueChange = { newTvubData = it },
                    label = "TVUB Voltage Table (optional)",
                    tooltip = "Comma-separated voltage:deadtime pairs for full battery-voltage compensation (e.g. 6.0:2.8, 8.0:1.9, 14.0:0.8). If omitted, TVUB is estimated from the 14V dead time using 1/V scaling.",
                    placeholder = { Text("6.0:2.8, 8.0:1.9, 10.0:1.3, 12.0:1.0, 14.0:0.8, 16.0:0.7") },
                    modifier = Modifier.fillMaxWidth()
                )
                Text(
                    "Format: voltage:deadtime pairs, comma-separated. " +
                        "If omitted, TVUB is estimated from the 14V dead time using 1/V scaling.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        // --- Calculate / Reset Buttons ---
        Row(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Button(
                onClick = {
                    errorMessage = null
                    scalingResult = null
                    tvubResult = null
                    try {
                        val oldFlow = parseFuelingPositiveDouble(oldFlowRate, "Stock flow rate")
                        val newFlow = parseFuelingPositiveDouble(newFlowRate, "New flow rate")
                        val oldPress = parseFuelingOptionalPositiveDouble(oldPressure, 3.0, "Stock rated pressure")
                        val newPress = parseFuelingOptionalPositiveDouble(newPressure, 3.0, "New rated pressure")
                        val oldOpPress = if (oldOperatingPressure.isBlank()) null else parseFuelingPositiveDouble(oldOperatingPressure, "Stock operating pressure")
                        val newOpPress = if (newOperatingPressure.isBlank()) null else parseFuelingPositiveDouble(newOperatingPressure, "New operating pressure")
                        val oldDt = parseFuelingOptionalNonNegativeDouble(oldDeadTime, "Stock dead time")
                        val newDt = parseFuelingOptionalNonNegativeDouble(newDeadTime, "New dead time")

                        val oldSpec = InjectorSpec(
                            flowRateCcPerMin = oldFlow,
                            fuelPressureBar = oldPress,
                            deadTimeMs = oldDt,
                            operatingPressureBar = oldOpPress
                        )

                        val tvubMap = parsePairData(newTvubData)

                        val newSpec = InjectorSpec(
                            flowRateCcPerMin = newFlow,
                            fuelPressureBar = newPress,
                            deadTimeMs = newDt,
                            deadTimeVoltageTable = tvubMap,
                            operatingPressureBar = newOpPress
                        )

                        scalingResult = InjectorScalingSolver.computeKrkteScaling(oldSpec, newSpec)

                        tvubResult = if (tvubMap.isNotEmpty() || newDt > 0.0) {
                            InjectorScalingSolver.computeTvub(newSpec)
                        } else null

                    } catch (e: IllegalArgumentException) {
                        errorMessage = e.message ?: "Invalid injector input."
                    }
                }
            ) {
                Text("Calculate")
            }

            OutlinedButton(
                onClick = {
                    oldFlowRate = ""; oldPressure = "3.0"; oldOperatingPressure = ""; oldDeadTime = ""
                    newFlowRate = ""; newPressure = "3.0"; newOperatingPressure = ""; newDeadTime = ""
                    newTvubData = ""
                    scalingResult = null; tvubResult = null; errorMessage = null
                }
            ) {
                Text("Reset")
            }
        }

        // --- Error ---
        errorMessage?.let { msg ->
            Surface(
                shape = MaterialTheme.shapes.medium,
                color = MaterialTheme.colorScheme.errorContainer,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(msg, modifier = Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onErrorContainer)
            }
        }

        // --- Scaling Result ---
        scalingResult?.let { result ->
            Surface(
                shape = MaterialTheme.shapes.medium,
                tonalElevation = 2.dp,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("$krkteLabel Scaling Result", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)

                    Row(horizontalArrangement = Arrangement.spacedBy(32.dp)) {
                        StatColumn("Scale Factor", "%.4f".format(java.util.Locale.ROOT, result.scaleFactor), large = true)
                        StatColumn("Flow Ratio", "%.4f".format(java.util.Locale.ROOT, result.flowRatio))
                        StatColumn("Pressure Correction", "%.4f".format(java.util.Locale.ROOT, result.pressureCorrection))
                    }

                    HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

                    Text("Apply to $krkteLabel:", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    Text(
                        "${krkteLabel}_new = ${krkteLabel}_old × %.4f".format(java.util.Locale.ROOT, result.scaleFactor),
                        style = MaterialTheme.typography.bodyMedium,
                        fontFamily = FontFamily.Monospace
                    )
                    Text(
                        "Or use the $krkteLabel tab to compute the absolute value from first principles.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    if (result.warnings.isNotEmpty()) {
                        HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                        result.warnings.forEach { warning ->
                            Text("⚠ $warning", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }
        }

        // --- TVUB Result ---
        tvubResult?.let { result ->
            Surface(
                shape = MaterialTheme.shapes.medium,
                tonalElevation = 1.dp,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("TVUB (Dead Time Table)", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    Text(
                        "Voltage-dependent injector opening delay (Ventilverzugszeit). " +
                            "Enter these values in your BIN for the new injectors.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    // Header
                    Row(modifier = Modifier.fillMaxWidth()) {
                        Text("Voltage (V)", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                        Text("Dead Time (ms)", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                    }
                    HorizontalDivider()

                    result.voltageAxis.zip(result.deadTimes.toList()).forEach { (voltage, deadTime) ->
                        Row(modifier = Modifier.fillMaxWidth().padding(vertical = 1.dp)) {
                            Text("%.1f".format(java.util.Locale.ROOT, voltage), style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                            Text("%.3f".format(java.util.Locale.ROOT, deadTime), style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
                        }
                    }

                    HorizontalDivider(modifier = Modifier.padding(vertical = 6.dp))
                    val tvubDef = tvubPair?.first
                    val tvubBinMap = tvubPair?.second
                    if (tvubDef != null && tvubBinMap != null) {
                        val resampled = remember(result, tvubBinMap) {
                            runCatching { InjectorScalingSolver.resampleTvubForMap(result, tvubBinMap) }.getOrNull()
                        }
                        val nativeAxis = if (tvubBinMap.zAxis.size > 1 && tvubBinMap.zAxis[0].size == 1) {
                            tvubBinMap.yAxis
                        } else tvubBinMap.xAxis
                        Text(
                            "BIN table: ${tvubDef.tableName} (${nativeAxis.size} voltage pts: " +
                                nativeAxis.joinToString(", ") { String.format(Locale.ROOT, "%.1fV", it) } + ")",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Button(
                                onClick = { showTvubWriteConfirm = true },
                                enabled = binLoaded && resampled != null && writeTarget.isWritable,
                                modifier = Modifier.testTag("fueling-write-tvub")
                            ) {
                                Text(writeTarget.writeLabel(tvubDef.tableName))
                            }
                            WriteStatusLine(
                                status = tvubWriteStatus,
                                modifier = Modifier.testTag("fueling-tvub-write-status")
                            )
                        }
                        WriteTargetNote(writeTarget)
                    } else {
                        Text(
                            "Load a BIN/XDF containing TVUB to write directly to the draft.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }

        // --- ME7/MED9 TEMIN / TEMINVA Minimum Pulse-Width Section ---
        if (!isMed17 && (teminPair != null || currentBinKrkte != null)) {
            val effectiveKrkte = when {
                currentBinKrkte != null && scalingResult != null -> currentBinKrkte * scalingResult!!.scaleFactor
                currentBinKrkte != null -> currentBinKrkte
                else -> null
            }
            val idleLoadVal = idleLoadText.parseDecimalOrNull()?.takeIf { it > 0.0 } ?: 20.0
            val teminRec = remember(effectiveKrkte, idleLoadVal, currentTeminMs) {
                effectiveKrkte?.takeIf { it > 0.0 }?.let {
                    InjectorScalingSolver.computeTemin(idleLoadVal, it, currentTeminMs)
                }
            }
            Surface(
                shape = MaterialTheme.shapes.medium,
                tonalElevation = 1.dp,
                modifier = Modifier.fillMaxWidth().testTag("fueling-temin-card")
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("TEMIN / TEMINVA (Minimum Effective Pulse Width)", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    Text(
                        "ME7 clamps effective injection time te ≥ TEMIN. Oversized injectors lower idle te; if TEMIN exceeds idle te, idle runs permanently rich.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (teminRec != null) {
                        Text(
                            String.format(
                                Locale.ROOT,
                                "Estimated idle te: %.3f ms (at %.0f%% load × KRKTE %.5f) · In BIN: TEMIN=%s, TEMINVA=%s · Suggested ≤ %.3f ms",
                                teminRec.estimatedIdleTeMs,
                                teminRec.idleLoadPct,
                                teminRec.krkteMsPerPct,
                                currentTeminMs?.let { String.format(Locale.ROOT, "%.3f ms", it) } ?: "—",
                                currentTeminVaMs?.let { String.format(Locale.ROOT, "%.3f ms", it) } ?: "—",
                                teminRec.recommendedTeminMs
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace
                        )
                        teminRec.warning?.let { warn ->
                            Text("⚠ $warn", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                        }
                    }
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        OutlinedTextField(
                            value = idleLoadText,
                            onValueChange = { idleLoadText = it },
                            label = { Text("Idle Load (%)") },
                            modifier = Modifier.width(130.dp),
                            singleLine = true
                        )
                        OutlinedTextField(
                            value = targetTeminText,
                            onValueChange = { targetTeminText = it },
                            label = { Text("Target TEMIN (ms)") },
                            modifier = Modifier.width(170.dp).testTag("fueling-temin-input"),
                            singleLine = true
                        )
                        if (teminRec != null) {
                            OutlinedButton(onClick = {
                                targetTeminText = String.format(Locale.ROOT, "%.3f", teminRec.recommendedTeminMs)
                            }) {
                                Text("Use Suggested")
                            }
                        }
                        if (teminVaPair != null) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(checked = alsoWriteTeminVa, onCheckedChange = { alsoWriteTeminVa = it })
                                Text("Also update TEMINVA", style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                    val parsedTemin = targetTeminText.parseDecimalOrNull()?.takeIf { it.isFinite() && it >= 0.0 }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Button(
                            onClick = { showTeminWriteConfirm = true },
                            enabled = binLoaded && teminPair != null && parsedTemin != null && writeTarget.isWritable,
                            modifier = Modifier.testTag("fueling-write-temin")
                        ) {
                            Text(writeTarget.writeLabel(if (alsoWriteTeminVa && teminVaPair != null) "TEMIN + TEMINVA" else "TEMIN"))
                        }
                        WriteStatusLine(
                            status = teminWriteStatus,
                            modifier = Modifier.testTag("fueling-temin-write-status")
                        )
                    }
                    WriteTargetNote(writeTarget)
                }
            }
        }

        if (showTvubWriteConfirm && tvubResult != null && tvubPair != null) {
            val (def, binMap) = tvubPair
            AlertDialog(
                onDismissRequest = { showTvubWriteConfirm = false },
                title = { Text(writeTarget.writeQuestion(def.tableName)) },
                text = { Text("Write resampled ${def.tableName} dead-time values onto the BIN's native voltage axis?") },
                confirmButton = {
                    TextButton(
                        modifier = Modifier.testTag("write-confirm-yes"),
                        onClick = {
                            showTvubWriteConfirm = false
                            val zOnly = InjectorScalingSolver.resampleTvubForMap(tvubResult!!, binMap)
                            tvubWriteStatus = binWriteStatusToDraft { draftBin ->
                                BinWriter.write(draftBin, def, zOnly)
                            }
                        }
                    ) { Text("Yes") }
                },
                dismissButton = {
                    TextButton(onClick = { showTvubWriteConfirm = false }) { Text("No") }
                }
            )
        }

        if (showTeminWriteConfirm && teminPair != null) {
            val targetVal = targetTeminText.parseDecimalOrNull()
            if (targetVal != null && targetVal.isFinite() && targetVal >= 0.0) {
                val writeVa = alsoWriteTeminVa && teminVaPair != null
                val labelStr = if (writeVa) "TEMIN and TEMINVA" else "TEMIN"
                AlertDialog(
                    onDismissRequest = { showTeminWriteConfirm = false },
                    title = { Text(writeTarget.writeQuestion(labelStr)) },
                    text = { Text("Write ${String.format(Locale.ROOT, "%.3f", targetVal)} ms to $labelStr?") },
                    confirmButton = {
                        TextButton(
                            modifier = Modifier.testTag("write-confirm-yes"),
                            onClick = {
                                showTeminWriteConfirm = false
                                val scalarMap = Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(targetVal)))
                                teminWriteStatus = binWriteStatusToDraft { draftBin ->
                                    val batch = buildList {
                                        add(teminPair.first to scalarMap)
                                        if (writeVa) {
                                            add(teminVaPair!!.first to scalarMap)
                                        }
                                    }
                                    BinWriter.writeBatch(draftBin, batch)
                                }
                            }
                        ) { Text("Yes") }
                    },
                    dismissButton = {
                        TextButton(onClick = { showTeminWriteConfirm = false }) { Text("No") }
                    }
                )
            }
        }

        // --- Instructions ---
        Surface(
            shape = MaterialTheme.shapes.medium,
            tonalElevation = 1.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("How to Use", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                Text(
                    "1. Enter stock injector flow rate (cc/min at rated pressure)\n" +
                        "2. Enter new injector flow rate, fuel pressure, and dead time\n" +
                        "3. Optionally provide TVUB voltage table from the injector data sheet\n" +
                        "4. Click Calculate to get the $krkteLabel scale factor and TVUB table\n" +
                        "5. Update $krkteLabel in your BIN (or use the $krkteLabel tab for absolute calculation)\n" +
                        "6. Update TVUB values in your BIN\n" +
                        if (isMed17) {
                            "7. Reset ECU fuel trims/adaptations after flashing, then verify STFT/LTFT and wideband lambda"
                        } else {
                            "7. Reset ECU adaptations after flashing, then drive with MAF connected to re-learn"
                        },
                    style = MaterialTheme.typography.bodySmall
                )

                HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

                Text("Important Notes", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                Text(
                    when {
                        isMed17 ->
                            "• Changing injectors affects fueling, not air measurement\n" +
                                "• MED17 has separate KRKATE_PFI and KRKATE_GDI scalars — use the Dual Injection tab for separate bank scaling\n" +
                                "• TVUB_PFI is the port injector dead time table\n" +
                                "• Always reset ECU adaptations after an injector change"
                        isMed9 ->
                            "• Changing injectors affects fueling, not air measurement\n" +
                                "• KRKATE is the MED9 equivalent of ME7's KRKTE — same scalar constant concept\n" +
                                "• MED9 uses direct injection only (no port injectors)\n" +
                                "• TVUB is the injector dead time table\n" +
                                "• Always reset ECU adaptations after an injector change\n" +
                                "• Drive with the MAF connected to re-learn adaptation values"
                        else ->
                            "• Changing injectors affects fueling, not air measurement (msdk_w / alpha-n)\n" +
                                "• KRKTE is a scalar constant — ME7 does not have a 2D injection time map\n" +
                                "• TVUB is the only injector-specific table besides KRKTE\n" +
                                "• Always reset ECU adaptations after an injector change\n" +
                                "• Drive with the MAF connected to re-learn msndko_w / fkmsdk_w adaptation values\n" +
                                "• Use the Alpha-N Diagnostic (WDKUGDN tab) to verify msdk_w accuracy afterward"
                    },
                    style = MaterialTheme.typography.bodySmall
                )

                HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))

                Text(
                    when {
                        isMed17 -> "MED17 Injection Architecture"
                        isMed9 -> "MED9 Injection Architecture"
                        else -> "ME7 Injection Architecture"
                    },
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    when {
                        isMed17 ->
                            "MED17 (dual fuel) computes injection time per injector bank:\n" +
                                "• te_pfi = rk_w × KRKATE_PFI × portShare + TVUB_PFI(ubat)\n" +
                                "• te_gdi = rk_w × KRKATE_GDI × (1 − portShare)\n" +
                                "• KRKATE_PFI — port injector constant [ms/%] (XDF: 'Conversion relative Fuel mass rk → te for PFI')\n" +
                                "• KRKATE_GDI — direct injector constant [ms/%] (XDF: 'Conversion relative Fuel mass rk → te')"
                        isMed9 ->
                            "MED9 (direct injection only) computes injection time as: te = rk_w × KRKATE + TVUB(ubat)\n" +
                                "• KRKATE — scalar injector constant [ms/%] (Umrechnung relative Kraftstoffmasse rk in effektive Einspritzzeit te)\n" +
                                "• TVUB — dead time vs battery voltage\n" +
                                "• Same formula as ME7 KRKTE, but for high-pressure direct injectors\n" +
                                "• HPFP rail pressure (typically 50–110 bar) affects effective flow rate"
                        else ->
                            "ME7 computes injection time as: te = rk_w × KRKTE + TVUB(ubat)\n" +
                                "• KRKTE — scalar injector constant [ms/%] (me7-raw.txt line 222175)\n" +
                                "• TVUB — dead time vs battery voltage (me7-raw.txt line 183466)\n" +
                                "• KFLF — misnamed 'Lambda map at partial load'; actually an injection correction factor (1.0=neutral)\n" +
                                "• There is no KFTI (2D injection time map) or KFLFW (linearization) in ME7"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        Spacer(modifier = Modifier.height(32.dp))
    }
}

// ── ME7 FKKVS 16×16 Fuel-System Linearization Tab ─────────────────────

@Composable
private fun FkkvsTab() {
    val scrollState = rememberScrollState()
    val mapList by BinParser.mapList.collectAsState()
    val binFile by BinFilePreferences.file.collectAsState()
    val binLoaded = binFile.exists() && binFile.isFile
    val writeTarget = rememberWriteTarget()
    val toolLogs = rememberToolLogs(LogTool.FKKVS)

    val fkkvsPair = remember(mapList) { findTableInBin(mapList, "FKKVS") }
    var minSamplesText by remember { mutableStateOf("5") }
    var thresholdText by remember { mutableStateOf("1.5") }
    var dampingText by remember { mutableStateOf("1.0") }
    var analysis by remember { mutableStateOf<FkkvsAnalysisResult?>(null) }
    var isAnalyzing by remember { mutableStateOf(false) }
    var showWriteConfirm by remember { mutableStateOf(false) }
    var writeStatus by remember { mutableStateOf<BinWriteStatus>(BinWriteStatus.Idle) }

    LaunchedEffect(writeStatus) {
        if (writeStatus == BinWriteStatus.Success) { delay(3000); writeStatus = BinWriteStatus.Idle }
    }

    LaunchedEffect(toolLogs?.signature, fkkvsPair?.second, minSamplesText, thresholdText, dampingText) {
        val baseMap = fkkvsPair?.second
        val files = toolLogs?.files.orEmpty()
        if (baseMap == null || files.isEmpty()) {
            analysis = null
            return@LaunchedEffect
        }
        val minSamples = minSamplesText.trim().toIntOrNull()?.coerceAtLeast(1) ?: 5
        val threshold = thresholdText.parseDecimalOrNull()?.coerceAtLeast(0.0) ?: 1.5
        val damping = dampingText.parseDecimalOrNull()?.coerceIn(0.1, 1.0) ?: 1.0
        isAnalyzing = true
        analysis = withContext(Dispatchers.IO) {
            val samples = FkkvsAnalyzer.loadMe7Files(files)
            FkkvsAnalyzer.analyze(
                samples = samples,
                baseFkkvs = baseMap,
                minSamplesPerCell = minSamples,
                trimThresholdPercent = threshold,
                dampingFactor = damping
            )
        }
        isAnalyzing = false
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
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text("FKKVS — Fuel Supply System Linearization (16×16)", style = MaterialTheme.typography.titleMedium)
                    StabilityBadge(StabilityLevel.BETA, compact = true)
                }
                Text(
                    "Bins closed-loop fuel trims (fr_w × fra_w) onto the BIN's FKKVS(ti_b1, nmot) grid to fix returnless rail pulsations and non-linear injector regions after KRKTE, TVUB, and MLHFM are calibrated.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    "Beta: review every modified cell in the proposed 16×16 grid before writing and confirm closed-loop trims on a fresh log after flashing.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.tertiary,
                    modifier = Modifier.testTag("fkkvs-beta-note")
                )
                toolLogs?.let { ToolLogsBar(logs = it, facts = null) }
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = minSamplesText,
                        onValueChange = { minSamplesText = it },
                        label = { Text("Min Samples/Cell") },
                        modifier = Modifier.width(150.dp),
                        singleLine = true
                    )
                    OutlinedTextField(
                        value = thresholdText,
                        onValueChange = { thresholdText = it },
                        label = { Text("Threshold (±%)") },
                        modifier = Modifier.width(140.dp),
                        singleLine = true
                    )
                    OutlinedTextField(
                        value = dampingText,
                        onValueChange = { dampingText = it },
                        label = { Text("Damping (0.1–1.0)") },
                        modifier = Modifier.width(150.dp),
                        singleLine = true
                    )
                }
                if (isAnalyzing) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                analysis?.warnings?.forEach { note ->
                    Text(
                        note,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.testTag("fkkvs-summary")
                    )
                }
            }
        }

        if (fkkvsPair == null) {
            Text(
                "FKKVS table not found in the active XDF/BIN.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error
            )
        } else {
            val baseMap = fkkvsPair.second
            val proposed = analysis?.proposedFkkvs
            Row(
                modifier = Modifier.fillMaxWidth().height(420.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Column(modifier = Modifier.weight(1f).fillMaxHeight()) {
                    Text("FKKVS (Current BIN)", style = MaterialTheme.typography.labelMedium)
                    Spacer(Modifier.height(4.dp))
                    MapTable(map = baseMap, editable = false, testTagPrefix = "fkkvs-base")
                }
                Column(modifier = Modifier.weight(1f).fillMaxHeight()) {
                    Text("FKKVS (Proposed)", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.height(4.dp))
                    MapTable(map = proposed ?: baseMap, editable = false, testTagPrefix = "fkkvs-proposed")
                }
            }

            Surface(
                shape = MaterialTheme.shapes.medium,
                tonalElevation = 1.dp,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Button(
                            onClick = { showWriteConfirm = true },
                            enabled = binLoaded && proposed != null && (analysis?.modifiedCells ?: 0) > 0 && writeTarget.isWritable,
                            modifier = Modifier.testTag("fkkvs-write-button")
                        ) {
                            Text(writeTarget.writeLabel("FKKVS (${analysis?.modifiedCells ?: 0} cells)"))
                        }
                        WriteStatusLine(status = writeStatus, modifier = Modifier.testTag("fkkvs-write-status"))
                    }
                    WriteTargetNote(writeTarget)
                }
            }
        }
    }

    if (showWriteConfirm && fkkvsPair != null && analysis != null) {
        val def = fkkvsPair.first
        val proposedZ = analysis!!.proposedFkkvs.zAxis
        AlertDialog(
            onDismissRequest = { showWriteConfirm = false },
            title = { Text(writeTarget.writeQuestion("FKKVS")) },
            text = { Text("Write ${analysis!!.modifiedCells} updated FKKVS cell(s) to the draft BIN? (Axes remain untouched.)") },
            confirmButton = {
                TextButton(
                    modifier = Modifier.testTag("write-confirm-yes"),
                    onClick = {
                        showWriteConfirm = false
                        writeStatus = binWriteStatusToDraft { draftBin ->
                            BinWriter.write(draftBin, def, Map3d(emptyArray(), emptyArray(), proposedZ))
                        }
                    }
                ) { Text("Yes") }
            },
            dismissButton = {
                TextButton(onClick = { showWriteConfirm = false }) { Text("No") }
            }
        )
    }
}

// ── Helper Composables ────────────────────────────────────────────────

@Composable
private fun StatColumn(label: String, value: String, large: Boolean = false) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            text = value,
            style = if (large) MaterialTheme.typography.headlineMedium else MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.Bold
        )
        Text(text = label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

private fun parseFuelingPositiveDouble(raw: String, label: String): Double {
    val trimmed = raw.trim()
    require(trimmed.isNotEmpty()) { "$label is required." }
    val parsed = trimmed.parseDecimalOrNull()
        ?: throw IllegalArgumentException("$label must be a finite positive number.")
    require(parsed.isFinite() && parsed > 0.0) { "$label must be a finite positive number." }
    return parsed
}

private fun parseFuelingOptionalPositiveDouble(raw: String, default: Double, label: String): Double {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return default
    val parsed = trimmed.parseDecimalOrNull()
        ?: throw IllegalArgumentException("$label must be a finite positive number.")
    require(parsed.isFinite() && parsed > 0.0) { "$label must be a finite positive number." }
    return parsed
}

private fun parseFuelingOptionalNonNegativeDouble(raw: String, label: String): Double {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return 0.0
    val parsed = trimmed.parseDecimalOrNull()
        ?: throw IllegalArgumentException("$label must be a finite non-negative number.")
    require(parsed.isFinite() && parsed >= 0.0) { "$label must be a finite non-negative number." }
    return parsed
}

/**
 * Parse "key:value, key:value" (or semicolon/newline separated "key:value; key:value" for comma decimals)
 * into a Map of positive voltages to non-negative dead times.
 */
private fun parsePairData(input: String): Map<Double, Double> {
    if (input.isBlank()) return emptyMap()
    val result = linkedMapOf<Double, Double>()
    val entries = when {
        ';' in input || '\n' in input -> input.split(';', '\n')
        input.count { it == ':' } <= 1 -> listOf(input)
        else -> input.split(Regex(""",(?=\s*\d+(?:[.,]\d+)?\s*:)"""))
    }
    for (rawPair in entries) {
        val pair = rawPair.trim()
        if (pair.isEmpty()) continue
        val parts = pair.split(":")
        require(parts.size == 2) {
            "Invalid TVUB pair '$pair'. Expected voltage:deadtime (e.g., 14.0:0.65)."
        }
        val voltage = parts[0].parseDecimalOrNull()
            ?: throw IllegalArgumentException("TVUB voltage must be a finite positive number.")
        val deadTime = parts[1].parseDecimalOrNull()
            ?: throw IllegalArgumentException("TVUB dead time must be a finite non-negative number.")
        require(voltage > 0.0) {
            "TVUB voltage must be a finite positive number."
        }
        require(deadTime >= 0.0) {
            "TVUB dead time must be a finite non-negative number."
        }
        result[voltage] = deadTime
    }
    return result
}
