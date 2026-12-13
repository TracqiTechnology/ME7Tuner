package ui.screens.me7maps

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import data.model.StabilityLevel
import data.parser.bin.BinParser
import data.parser.xdf.TableDefinition
import data.preferences.bin.BinFilePreferences
import data.project.CurrentProject
import data.writer.BinWriter
import domain.math.map.Map3d
import domain.model.me7.Hack5120Mode
import domain.model.me7.MapSensorWizard
import domain.model.me7.Me7ProtectionMaps
import domain.model.me7.Me7ProtectionMaps.Me7MapSpec
import kotlinx.coroutines.delay
import ui.components.BinWriteStatus
import ui.components.MapTable
import ui.components.StabilityBadge
import ui.components.WriteStatusLine
import ui.components.WriteTargetNote
import ui.components.binWriteStatusToDraft
import ui.components.isWritable
import ui.components.parseDecimalOrNull
import ui.components.rememberWriteTarget
import ui.components.writeLabel
import ui.components.writeQuestion
import java.util.Locale

@Composable
fun Me7ProtectionScreen(initialTab: Int = 0) {
    val mapList by BinParser.mapList.collectAsState()
    val openCar by CurrentProject.car.collectAsState()
    var standalone5120 by remember { mutableStateOf(false) }
    val hack5120 = openCar?.hack5120 ?: standalone5120
    val onHack5120Change: (Boolean) -> Unit = { enabled ->
        if (openCar != null) {
            CurrentProject.setHack5120(enabled)
        } else {
            standalone5120 = enabled
        }
    }

    var selectedTab by remember { mutableStateOf(initialTab.coerceIn(0, 2)) }
    val tabs = listOf(
        "MAP Sensor" to "me7-maps-tab-map",
        "Boost & Protection" to "me7-maps-tab-protection",
        "WOT Fueling" to "me7-maps-tab-fueling"
    )

    Column(modifier = Modifier.fillMaxSize()) {
        PrimaryTabRow(selectedTabIndex = selectedTab) {
            tabs.forEachIndexed { idx, (label, tag) ->
                Tab(
                    selected = selectedTab == idx,
                    onClick = { selectedTab = idx },
                    modifier = Modifier.testTag(tag),
                    text = { Text(label, maxLines = 1, softWrap = false) }
                )
            }
        }

        Surface(
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
            modifier = Modifier.fillMaxWidth().testTag("me7-maps-beta-note")
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                StabilityBadge(StabilityLevel.BETA, compact = true)
                Text(
                    "Cross-check MAP scaling (5120 mode), boost limits, and fueling tables in your editor and verify on low-boost logs before full-boost pulls.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        Box(modifier = Modifier.fillMaxSize().weight(1f)) {
            when (selectedTab) {
                0 -> MapSensorWizardTab(
                    mapList = mapList,
                    hack5120 = hack5120,
                    onHack5120Change = onHack5120Change
                )
                1 -> Me7MapEditorTab(
                    specs = Me7MapSpec.entries.filter { !it.isFuelingGroup },
                    mapList = mapList,
                    hack5120 = hack5120,
                    testTagPrefix = "me7-prot"
                )
                2 -> Me7MapEditorTab(
                    specs = Me7MapSpec.entries.filter { it.isFuelingGroup },
                    mapList = mapList,
                    hack5120 = hack5120,
                    testTagPrefix = "me7-fuelmap"
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MapSensorWizardTab(
    mapList: List<Pair<TableDefinition, Map3d>>,
    hack5120: Boolean,
    onHack5120Change: (Boolean) -> Unit
) {
    val binFile by BinFilePreferences.file.collectAsState()
    val binLoaded = binFile.exists() && binFile.isFile
    val writeTarget = rememberWriteTarget()
    val scrollState = rememberScrollState()

    val (dslgradPair, dslofsPair) = remember(mapList) { MapSensorWizard.resolveDslDefinitions(mapList) }
    val binHint = remember(mapList) { Hack5120Mode.detectHintFromBin(mapList) }

    var selectedPresetIdx by remember { mutableStateOf<Int?>(0) }
    var v1Text by remember { mutableStateOf(String.format(Locale.ROOT, "%.2f", MapSensorWizard.PRESETS[0].v1)) }
    var p1Text by remember { mutableStateOf(String.format(Locale.ROOT, "%.1f", MapSensorWizard.PRESETS[0].p1Hpa)) }
    var v2Text by remember { mutableStateOf(String.format(Locale.ROOT, "%.2f", MapSensorWizard.PRESETS[0].v2)) }
    var p2Text by remember { mutableStateOf(String.format(Locale.ROOT, "%.1f", MapSensorWizard.PRESETS[0].p2Hpa)) }

    val calcResult = remember(v1Text, p1Text, v2Text, p2Text, hack5120) {
        val v1 = v1Text.parseDecimalOrNull()
        val p1 = p1Text.parseDecimalOrNull()
        val v2 = v2Text.parseDecimalOrNull()
        val p2 = p2Text.parseDecimalOrNull()
        if (v1 != null && p1 != null && v2 != null && p2 != null) {
            runCatching { MapSensorWizard.calculate(v1, p1, v2, p2, hack5120) }.getOrNull()
        } else null
    }

    var showConfirm by remember { mutableStateOf(false) }
    var writeStatus by remember { mutableStateOf<BinWriteStatus>(BinWriteStatus.Idle) }
    LaunchedEffect(writeStatus) {
        if (writeStatus == BinWriteStatus.Success) {
            delay(3000)
            writeStatus = BinWriteStatus.Idle
        }
    }

    Column(
        modifier = Modifier.fillMaxSize().padding(16.dp).verticalScroll(scrollState),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Surface(
            shape = MaterialTheme.shapes.medium,
            tonalElevation = 2.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("ME7 MAP Sensor Linearization (DSLGRAD / DSLOFS)", style = MaterialTheme.typography.titleMedium)
                Text(
                    "Compute exact DSLGRAD (slope, hPa/V) and DSLOFS (offset, hPa) from a 2-point sensor datasheet curve " +
                        "and write both scalars atomically to the BIN.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                Text("Sensor Presets", style = MaterialTheme.typography.labelMedium)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    MapSensorWizard.PRESETS.forEachIndexed { idx, preset ->
                        FilterChip(
                            selected = selectedPresetIdx == idx,
                            onClick = {
                                selectedPresetIdx = idx
                                v1Text = String.format(Locale.ROOT, "%.2f", preset.v1)
                                p1Text = String.format(Locale.ROOT, "%.1f", preset.p1Hpa)
                                v2Text = String.format(Locale.ROOT, "%.2f", preset.v2)
                                p2Text = String.format(Locale.ROOT, "%.1f", preset.p2Hpa)
                            },
                            label = { Text(String.format(Locale.ROOT, "%.1f bar", preset.maxPressureBar)) },
                            modifier = Modifier.testTag("map-preset-$idx")
                        )
                    }
                }
                selectedPresetIdx?.let { idx ->
                    val preset = MapSensorWizard.PRESETS[idx]
                    Text(
                        "${preset.name} — ${preset.notes}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    OutlinedTextField(
                        value = v1Text,
                        onValueChange = { v1Text = it; selectedPresetIdx = null },
                        label = { Text("V1 (V)") },
                        singleLine = true,
                        modifier = Modifier.weight(1f).testTag("map-wizard-v1")
                    )
                    OutlinedTextField(
                        value = p1Text,
                        onValueChange = { p1Text = it; selectedPresetIdx = null },
                        label = { Text("P1 (hPa abs)") },
                        singleLine = true,
                        modifier = Modifier.weight(1f).testTag("map-wizard-p1")
                    )
                    OutlinedTextField(
                        value = v2Text,
                        onValueChange = { v2Text = it; selectedPresetIdx = null },
                        label = { Text("V2 (V)") },
                        singleLine = true,
                        modifier = Modifier.weight(1f).testTag("map-wizard-v2")
                    )
                    OutlinedTextField(
                        value = p2Text,
                        onValueChange = { p2Text = it; selectedPresetIdx = null },
                        label = { Text("P2 (hPa abs)") },
                        singleLine = true,
                        modifier = Modifier.weight(1f).testTag("map-wizard-p2")
                    )
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Checkbox(
                        checked = hack5120,
                        onCheckedChange = onHack5120Change,
                        modifier = Modifier.testTag("map-wizard-5120")
                    )
                    Text(
                        "5120-Hack Mode (halves DSLGRAD & DSLOFS into ECU space so 3–5 bar sensors fit below 2560 hPa)",
                        style = MaterialTheme.typography.bodySmall
                    )
                }

                if (binHint != null) {
                    Text(
                        binHint,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
            }
        }

        // Results & current BIN comparison
        Surface(
            shape = MaterialTheme.shapes.medium,
            tonalElevation = 1.dp,
            modifier = Modifier.fillMaxWidth().testTag("map-wizard-result")
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Computed Calibration Values", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                val curGrad = dslgradPair?.second?.zAxis?.firstOrNull()?.firstOrNull()
                val curOfs = dslofsPair?.second?.zAxis?.firstOrNull()?.firstOrNull()

                Text(
                    text = if (curGrad != null && curOfs != null) {
                        String.format(
                            Locale.ROOT,
                            "Current BIN: DSLGRAD = %.3f hPa/V, DSLOFS = %.3f hPa",
                            curGrad, curOfs
                        )
                    } else {
                        "Current BIN: DSLGRAD / DSLOFS not found in active XDF"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                if (calcResult != null) {
                    Text(
                        text = String.format(
                            Locale.ROOT,
                            "Physical Sensor: slope = %.3f hPa/V, offset = %.3f hPa (0V = %.1f hPa, 5V = %.1f hPa)",
                            calcResult.realSlopeHpaPerV,
                            calcResult.realOffsetHpa,
                            calcResult.pressureAt0VHpa,
                            calcResult.pressureAt5VHpa
                        ),
                        style = MaterialTheme.typography.bodySmall
                    )
                    Text(
                        text = String.format(
                            Locale.ROOT,
                            "Target ECU Write (%s): DSLGRAD = %.3f hPa/V, DSLOFS = %.3f hPa",
                            if (calcResult.hack5120) "5120 halved" else "native",
                            calcResult.ecuDslgradHpaPerV,
                            calcResult.ecuDslofsHpa
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary
                    )

                    if (calcResult.warnings.isNotEmpty()) {
                        Surface(
                            color = MaterialTheme.colorScheme.tertiaryContainer,
                            shape = MaterialTheme.shapes.small,
                            modifier = Modifier.fillMaxWidth().testTag("map-wizard-warnings")
                        ) {
                            Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                calcResult.warnings.forEach { warn ->
                                    Row(
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Icon(
                                            Icons.Default.Warning,
                                            contentDescription = null,
                                            tint = MaterialTheme.colorScheme.onTertiaryContainer,
                                            modifier = Modifier.size(16.dp)
                                        )
                                        Text(
                                            warn,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onTertiaryContainer
                                        )
                                    }
                                }
                            }
                        }
                    }
                } else {
                    Text(
                        "Enter valid calibration points with V2 > V1 and P2 > P1 ≥ 0.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }

                Spacer(Modifier.height(4.dp))
                val canWrite = binLoaded && writeTarget.isWritable && calcResult != null &&
                    dslgradPair != null && dslofsPair != null
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Button(
                        onClick = { showConfirm = true },
                        enabled = canWrite,
                        modifier = Modifier.testTag("map-wizard-write")
                    ) {
                        Text(writeTarget.writeLabel("DSLGRAD + DSLOFS"))
                    }
                    WriteStatusLine(
                        status = writeStatus,
                        modifier = Modifier.testTag("map-wizard-status")
                    )
                }
                WriteTargetNote(writeTarget)
            }
        }
    }

    if (showConfirm && calcResult != null && dslgradPair != null && dslofsPair != null) {
        val (gradDef, gradMap) = dslgradPair
        val (ofsDef, ofsMap) = dslofsPair
        val (gradWriteVal, ofsWriteVal) = MapSensorWizard.writeValuesForDefinitions(calcResult, gradDef, ofsDef)
        val xdfIs5120Scaled = MapSensorWizard.is5120ScaledDslgrad(gradDef) || MapSensorWizard.is5120ScaledDslofs(ofsDef)
        val scaleNote = when {
            calcResult.hack5120 && xdfIs5120Scaled -> "5120-hack (2x-scaled XDF — writing physical values to avoid double-halving)"
            calcResult.hack5120 -> "5120-hack halved"
            xdfIs5120Scaled -> "WARNING: 5120-scaled XDF loaded with 5120 mode OFF"
            else -> "native scaling"
        }
        AlertDialog(
            onDismissRequest = { showConfirm = false },
            title = { Text(writeTarget.writeQuestion("DSLGRAD + DSLOFS")) },
            text = {
                Text(
                    String.format(
                        Locale.ROOT,
                        "Write DSLGRAD = %.3f hPa/V and DSLOFS = %.3f hPa (%s) to the draft BIN?",
                        gradWriteVal,
                        ofsWriteVal,
                        scaleNote
                    )
                )
            },
            confirmButton = {
                TextButton(
                    modifier = Modifier.testTag("write-confirm-yes"),
                    onClick = {
                        showConfirm = false
                        val gradWrite = Map3d(
                            gradMap.xAxis.copyOf(),
                            gradMap.yAxis.copyOf(),
                            arrayOf(arrayOf(gradWriteVal))
                        )
                        val ofsWrite = Map3d(
                            ofsMap.xAxis.copyOf(),
                            ofsMap.yAxis.copyOf(),
                            arrayOf(arrayOf(ofsWriteVal))
                        )
                        writeStatus = binWriteStatusToDraft { draftBin ->
                            BinWriter.writeBatch(draftBin, listOf(gradDef to gradWrite, ofsDef to ofsWrite))
                        }
                    }
                ) { Text("Yes") }
            },
            dismissButton = {
                TextButton(onClick = { showConfirm = false }) { Text("No") }
            }
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Me7MapEditorTab(
    specs: List<Me7MapSpec>,
    mapList: List<Pair<TableDefinition, Map3d>>,
    hack5120: Boolean,
    testTagPrefix: String
) {
    val binFile by BinFilePreferences.file.collectAsState()
    val binLoaded = binFile.exists() && binFile.isFile
    val writeTarget = rememberWriteTarget()
    val scrollState = rememberScrollState()

    val resolvedBySpec = remember(mapList, specs, hack5120) {
        specs.associateWith { Me7ProtectionMaps.resolve(mapList, it, hack5120) }
    }
    var selectedSpec by remember(specs) {
        mutableStateOf(specs.firstOrNull { resolvedBySpec[it] != null } ?: specs.first())
    }
    val activePair = resolvedBySpec[selectedSpec]

    var editedMap by remember(selectedSpec, activePair?.second) {
        mutableStateOf(activePair?.second?.let { Map3d(it) })
    }
    val isScalar = editedMap != null && editedMap!!.zAxis.size == 1 && (editedMap!!.zAxis.firstOrNull()?.size ?: 0) == 1
    var scalarText by remember(selectedSpec, activePair?.second) {
        val v = activePair?.second?.zAxis?.firstOrNull()?.firstOrNull()
        mutableStateOf(v?.let { String.format(Locale.ROOT, "%.4f", it).trimEnd('0').trimEnd('.') } ?: "")
    }
    var scaleFactorText by remember(selectedSpec) { mutableStateOf("1.05") }
    var capValueText by remember(selectedSpec) { mutableStateOf("") }

    var showConfirm by remember { mutableStateOf(false) }
    var writeStatus by remember { mutableStateOf<BinWriteStatus>(BinWriteStatus.Idle) }
    LaunchedEffect(writeStatus) {
        if (writeStatus == BinWriteStatus.Success) {
            delay(3000)
            writeStatus = BinWriteStatus.Idle
        }
    }

    Column(
        modifier = Modifier.fillMaxSize().padding(16.dp).verticalScroll(scrollState),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Map selector chips
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            specs.forEach { spec ->
                val found = resolvedBySpec[spec] != null
                FilterChip(
                    selected = selectedSpec == spec,
                    onClick = {
                        selectedSpec = spec
                        writeStatus = BinWriteStatus.Idle
                    },
                    label = {
                        Text(if (found) spec.displayTitle else "${spec.displayTitle} (N/A)")
                    },
                    modifier = Modifier.testTag("me7-spec-${spec.key.lowercase()}")
                )
            }
        }

        Surface(
            shape = MaterialTheme.shapes.medium,
            tonalElevation = 2.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(selectedSpec.displayTitle, style = MaterialTheme.typography.titleMedium)
                        Text(
                            selectedSpec.subtitle,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (activePair != null) {
                        OutlinedButton(
                            onClick = {
                                editedMap = Map3d(activePair.second)
                                val v = activePair.second.zAxis.firstOrNull()?.firstOrNull()
                                scalarText = v?.let { String.format(Locale.ROOT, "%.4f", it).trimEnd('0').trimEnd('.') } ?: ""
                            },
                            modifier = Modifier.testTag("$testTagPrefix-reset")
                        ) {
                            Text("Reset to BIN")
                        }
                    }
                }

                if (activePair == null || editedMap == null) {
                    Text(
                        "${selectedSpec.displayTitle} was not found in the active BIN/XDF.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                } else {
                    val (def, origMap) = activePair
                    val zUnit = def.zAxis.unit.ifBlank { "raw" }
                    val encRange = remember(def) { runCatching { BinWriter.encodableRange(def.zAxis) }.getOrNull() }
                    Text(
                        text = buildString {
                            append("XDF table: ${def.tableName}  |  Unit: $zUnit")
                            if (encRange != null) {
                                append(
                                    String.format(
                                        Locale.ROOT,
                                        "  |  Encodable range: %.2f .. %.2f",
                                        encRange.start,
                                        encRange.endInclusive
                                    )
                                )
                            }
                        },
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    if (isScalar) {
                        val origVal = origMap.zAxis.firstOrNull()?.firstOrNull() ?: 0.0
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(16.dp)
                        ) {
                            Text(
                                String.format(Locale.ROOT, "Current BIN: %.3f %s", origVal, zUnit),
                                style = MaterialTheme.typography.bodyMedium
                            )
                            OutlinedTextField(
                                value = scalarText,
                                onValueChange = { text ->
                                    scalarText = text
                                    text.parseDecimalOrNull()?.takeIf { it.isFinite() }?.let { v ->
                                        editedMap = Map3d(
                                            origMap.xAxis.copyOf(),
                                            origMap.yAxis.copyOf(),
                                            arrayOf(arrayOf(v))
                                        )
                                    }
                                },
                                label = { Text("Target ($zUnit)") },
                                singleLine = true,
                                modifier = Modifier.width(200.dp).testTag("$testTagPrefix-scalar-input")
                            )
                        }
                    } else {
                        // Quick bulk helpers (Scale × and Ceiling/Floor adjust)
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            OutlinedTextField(
                                value = scaleFactorText,
                                onValueChange = { scaleFactorText = it },
                                label = { Text("Scale ×") },
                                singleLine = true,
                                modifier = Modifier.width(120.dp).testTag("$testTagPrefix-scale-input")
                            )
                            OutlinedButton(
                                onClick = {
                                    val factor = scaleFactorText.parseDecimalOrNull()?.takeIf { it.isFinite() && it > 0.0 }
                                        ?: return@OutlinedButton
                                    val cur = editedMap ?: return@OutlinedButton
                                    val maxEnc = encRange?.endInclusive ?: Double.POSITIVE_INFINITY
                                    val minEnc = encRange?.start ?: Double.NEGATIVE_INFINITY
                                    val scaledZ = Array(cur.zAxis.size) { r ->
                                        Array(cur.zAxis[r].size) { c ->
                                            (cur.zAxis[r][c] * factor).coerceIn(minEnc, maxEnc)
                                        }
                                    }
                                    editedMap = Map3d(cur.xAxis.copyOf(), cur.yAxis.copyOf(), scaledZ)
                                },
                                modifier = Modifier.testTag("$testTagPrefix-scale-apply")
                            ) {
                                Text("Scale Table")
                            }

                            Spacer(Modifier.width(8.dp))
                            OutlinedTextField(
                                value = capValueText,
                                onValueChange = { capValueText = it },
                                label = { Text("Set All ($zUnit)") },
                                singleLine = true,
                                modifier = Modifier.width(140.dp).testTag("$testTagPrefix-cap-input")
                            )
                            OutlinedButton(
                                onClick = {
                                    val v = capValueText.parseDecimalOrNull()?.takeIf { it.isFinite() }
                                        ?: return@OutlinedButton
                                    val cur = editedMap ?: return@OutlinedButton
                                    val clamped = if (encRange != null) v.coerceIn(encRange.start, encRange.endInclusive) else v
                                    val filledZ = Array(cur.zAxis.size) { r ->
                                        Array(cur.zAxis[r].size) { clamped }
                                    }
                                    editedMap = Map3d(cur.xAxis.copyOf(), cur.yAxis.copyOf(), filledZ)
                                },
                                modifier = Modifier.testTag("$testTagPrefix-cap-apply")
                            ) {
                                Text("Fill Table")
                            }
                        }

                        MapTable(
                            map = editedMap!!,
                            editable = true,
                            onMapChanged = { updated ->
                                // Always preserve original BIN axes so writes are strictly Z-only.
                                editedMap = Map3d(origMap.xAxis.copyOf(), origMap.yAxis.copyOf(), updated.zAxis)
                            },
                            testTagPrefix = "$testTagPrefix-table"
                        )
                    }

                    HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                    val validScalar = !isScalar || scalarText.parseDecimalOrNull()?.isFinite() == true
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Button(
                            onClick = { showConfirm = true },
                            enabled = binLoaded && writeTarget.isWritable && validScalar,
                            modifier = Modifier.testTag("$testTagPrefix-write")
                        ) {
                            Text(writeTarget.writeLabel(def.tableName))
                        }
                        WriteStatusLine(
                            status = writeStatus,
                            modifier = Modifier.testTag("$testTagPrefix-status")
                        )
                    }
                    WriteTargetNote(writeTarget)
                }
            }
        }
    }

    if (showConfirm && activePair != null && editedMap != null) {
        val (def, origMap) = activePair
        val mapToWrite = if (isScalar) {
            val v = scalarText.parseDecimalOrNull() ?: return
            Map3d(origMap.xAxis.copyOf(), origMap.yAxis.copyOf(), arrayOf(arrayOf(v)))
        } else {
            Map3d(origMap.xAxis.copyOf(), origMap.yAxis.copyOf(), editedMap!!.zAxis)
        }
        AlertDialog(
            onDismissRequest = { showConfirm = false },
            title = { Text(writeTarget.writeQuestion(def.tableName)) },
            text = { Text("Write updated ${def.tableName} values to the draft BIN? Axes remain untouched.") },
            confirmButton = {
                TextButton(
                    modifier = Modifier.testTag("write-confirm-yes"),
                    onClick = {
                        showConfirm = false
                        writeStatus = binWriteStatusToDraft { draftBin ->
                            BinWriter.write(draftBin, def, mapToWrite)
                        }
                    }
                ) { Text("Yes") }
            },
            dismissButton = {
                TextButton(onClick = { showConfirm = false }) { Text("No") }
            }
        )
    }
}
