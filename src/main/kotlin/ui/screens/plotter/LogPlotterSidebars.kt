package ui.screens.plotter

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FolderOpen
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
import data.project.Car
import domain.model.logplotter.*
import domain.model.optimizer.PullSegmenter.PullQuality
import ui.components.parseDecimalOrNull
import ui.components.tq.Kicker
import ui.theme.TqColors
import ui.theme.TqFonts
import ui.theme.TqTheme
import java.io.File
import java.util.Locale

internal data class ExternalLogSource(
    val id: String,
    val file: File,
)

/**
 * Sidebar tab for building and editing Aggregate Comparison Sets (e.g. "2.7T Engine" vs "2.8T Engine"),
 * each combining any selection of car revisions, other customer cars, folders of logs, and individual CSVs.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AggregateSetsSidebar(
    cohorts: List<LogCohortDefinition>,
    cohortResults: List<AggregatedCohortResult>,
    availableRevisions: List<Int>,
    otherCars: List<Car>,
    pullFilter: PullFilterConfig,
    onPullFilterChange: (PullFilterConfig) -> Unit,
    showStdBands: Boolean,
    onShowStdBandsChange: (Boolean) -> Unit,
    showIndividualPulls: Boolean,
    onShowIndividualPullsChange: (Boolean) -> Unit,
    palette: List<Color>,
    onAddCohort: () -> Unit,
    onUpdateCohort: (LogCohortDefinition) -> Unit,
    onRemoveCohort: (String) -> Unit,
    onPickFolderForCohort: (String) -> Unit,
    onPickFilesForCohort: (String) -> Unit,
) {
    val tq = TqTheme.colors
    val resultsById = remember(cohortResults) { cohortResults.associateBy { it.cohortId } }

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Kicker("Comparison Sets (${cohorts.size})")
        SmallActionChip(
            icon = Icons.Default.Add,
            label = "Add Set",
            enabled = cohorts.size < 6,
            testTag = "plotter-add-cohort",
            onClick = onAddCohort,
        )
    }

    Text(
        "Group revisions, folders of logs, or cars into sets (e.g. 2.7T vs 2.8T) to compare average HP, TQ, and ETs.",
        fontSize = 10.sp,
        color = tq.text3,
    )

    // Display toggles + shared gear/quality filters
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Checkbox(
                checked = showStdBands,
                onCheckedChange = onShowStdBandsChange,
                modifier = Modifier.size(16.dp).testTag("plotter-show-bands"),
            )
            Text("±1σ Band", fontSize = 10.sp, color = tq.text2)
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Checkbox(
                checked = showIndividualPulls,
                onCheckedChange = onShowIndividualPullsChange,
                modifier = Modifier.size(16.dp).testTag("plotter-show-individual-pulls"),
            )
            Text("Raw Pulls", fontSize = 10.sp, color = tq.text2)
        }
    }

    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        CompactPill("All G", pullFilter.gearFilter == null, tq.violet) {
            onPullFilterChange(pullFilter.copy(gearFilter = null))
        }
        listOf(2, 3, 4, 5).forEach { g ->
            CompactPill("G$g", pullFilter.gearFilter == g, tq.violet) {
                onPullFilterChange(pullFilter.copy(gearFilter = if (pullFilter.gearFilter == g) null else g))
            }
        }
        CompactPill("Good only", pullFilter.goodPullsOnly, tq.lime) {
            onPullFilterChange(pullFilter.copy(goodPullsOnly = !pullFilter.goodPullsOnly))
        }
    }

    HorizontalDivider(color = tq.line)

    cohorts.forEachIndexed { idx, cohort ->
        val color = palette[cohort.colorIndex % palette.size]
        val res = resultsById[cohort.id]

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .background(tq.plate2)
                .border(1.dp, color.copy(alpha = 0.65f), RoundedCornerShape(8.dp))
                .padding(8.dp)
                .testTag("plotter-cohort-card-$idx"),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            // Header row: color dot + editable set name + remove button
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Box(Modifier.size(10.dp).clip(CircleShape).background(color))
                OutlinedTextField(
                    value = cohort.name,
                    onValueChange = { onUpdateCohort(cohort.copy(name = it)) },
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.SemiBold),
                    modifier = Modifier.weight(1f).testTag("plotter-cohort-name-$idx"),
                )
                if (cohorts.size > 2) {
                    IconButton(onClick = { onRemoveCohort(cohort.id) }, modifier = Modifier.size(20.dp)) {
                        Icon(Icons.Default.Close, contentDescription = "Remove set", tint = tq.text3, modifier = Modifier.size(14.dp))
                    }
                }
            }

            // Live set stats summary
            val statText = if (res != null) {
                buildString {
                    append("${res.logCount} logs · ${res.pullCount} pulls")
                    if (res.saeAppliedCount > 0) append(" · SAE ${res.saeAppliedCount}/${res.pullCount}")
                }
            } else {
                "No logs assigned yet"
            }
            Text(statText, fontSize = 10.sp, fontFamily = TqFonts.Mono, color = tq.text2)

            // Revision chips
            if (availableRevisions.isNotEmpty()) {
                Text("Revisions:", fontSize = 10.sp, color = tq.text3)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    availableRevisions.forEach { rev ->
                        val selected = rev in cohort.revisions
                        CompactPill(
                            label = "R$rev",
                            selected = selected,
                            accent = color,
                            testTag = "plotter-cohort-$idx-rev-$rev",
                            onClick = {
                                val next = if (selected) cohort.revisions - rev else cohort.revisions + rev
                                onUpdateCohort(cohort.copy(revisions = next))
                            },
                        )
                    }
                }
            }

            // Other cars of same customer (e.g. compare 2.7T S4 car vs 2.8T S4 car!)
            if (otherCars.isNotEmpty()) {
                Text("Other Cars:", fontSize = 10.sp, color = tq.text3)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    otherCars.forEach { other ->
                        val selected = other.id in cohort.otherCarIds
                        CompactPill(
                            label = other.name,
                            selected = selected,
                            accent = color,
                            onClick = {
                                val next = if (selected) cohort.otherCarIds - other.id else cohort.otherCarIds + other.id
                                onUpdateCohort(cohort.copy(otherCarIds = next))
                            },
                        )
                    }
                }
            }

            // Folder + CSV buttons
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                SmallActionChip(
                    icon = Icons.Default.FolderOpen,
                    label = "Add Folder…",
                    enabled = true,
                    testTag = "plotter-cohort-$idx-add-folder",
                    onClick = { onPickFolderForCohort(cohort.id) },
                )
                SmallActionChip(
                    icon = Icons.Default.Add,
                    label = "Add CSVs…",
                    enabled = true,
                    testTag = "plotter-cohort-$idx-add-files",
                    onClick = { onPickFilesForCohort(cohort.id) },
                )
            }

            // Attached folders & files list
            cohort.folders.forEach { folder ->
                Row(
                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(4.dp)).background(tq.plate1).padding(horizontal = 6.dp, vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "📁 ${folder.name}",
                        fontSize = 10.sp,
                        fontFamily = TqFonts.Mono,
                        color = tq.text2,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(
                        onClick = { onUpdateCohort(cohort.copy(folders = cohort.folders - folder)) },
                        modifier = Modifier.size(16.dp),
                    ) {
                        Icon(Icons.Default.Close, contentDescription = "Remove folder", tint = tq.text3, modifier = Modifier.size(11.dp))
                    }
                }
            }
            if (cohort.files.isNotEmpty()) {
                Row(
                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(4.dp)).background(tq.plate1).padding(horizontal = 6.dp, vertical = 3.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "${cohort.files.size} external CSV file(s)",
                        fontSize = 10.sp,
                        fontFamily = TqFonts.Mono,
                        color = tq.text2,
                        modifier = Modifier.weight(1f),
                    )
                    MiniTextAction("Clear", { onUpdateCohort(cohort.copy(files = emptyList())) }, "plotter-cohort-$idx-clear-files")
                }
            }
        }
    }
}

/**
 * Complete Virtual Dyno vehicle/drivetrain/aero/SAE setup sidebar:
 * tire size, curb + occupant weight, drag Cd + frontal area + rolling resistance Crr + rotating
 * inertia, individual gear ratios (1..6/7) AND final drive ratio(s), drivetrain loss %, SAE gating,
 * and smoothing level.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DynoSetupSidebar(
    profile: VehicleDynoProfile,
    units: PlotterUnits,
    onProfileChange: (VehicleDynoProfile) -> Unit,
) {
    val tq = TqTheme.colors
    val isImp = units == PlotterUnits.IMPERIAL

    Kicker("Vehicle Preset")
    var presetMenuOpen by remember { mutableStateOf(false) }
    Box {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(6.dp))
                .background(tq.plate2)
                .border(1.dp, tq.line, RoundedCornerShape(6.dp))
                .clickable { presetMenuOpen = true }
                .padding(horizontal = 10.dp, vertical = 8.dp)
                .testTag("plotter-vehicle-preset"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(profile.name, fontSize = 11.sp, color = tq.text, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            Text("▾", fontSize = 11.sp, color = tq.text2)
        }
        DropdownMenu(expanded = presetMenuOpen, onDismissRequest = { presetMenuOpen = false }) {
            VehicleDynoProfile.ALL_PRESETS.forEach { preset ->
                DropdownMenuItem(
                    text = { Text(preset.name, fontSize = 12.sp) },
                    onClick = {
                        onProfileChange(
                            preset.copy(
                                correctionStandard = profile.correctionStandard,
                                speedSource = profile.speedSource,
                                smoothingLevel = profile.smoothingLevel,
                                showCrankEstimate = profile.showCrankEstimate,
                                requireLoggedDataForSae = profile.requireLoggedDataForSae,
                                useLoggedAtmosphere = profile.useLoggedAtmosphere,
                            )
                        )
                        presetMenuOpen = false
                    },
                )
            }
        }
    }

    // Weight & Aero
    Kicker("Weight & Aerodynamic Drag")
    val curbDisplay = if (isImp) profile.curbWeightLb else profile.curbWeightKg
    val occDisplay = if (isImp) profile.occupantCargoLb else profile.occupantCargoKg
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        NumericField(
            label = "Curb (${units.weightLabel})",
            value = fmt0(curbDisplay),
            modifier = Modifier.weight(1f),
            testTag = "plotter-curb-weight",
            onCommit = { v ->
                val kg = if (isImp) v * VehicleDynoProfile.LB_TO_KG else v
                if (kg in 500.0..4500.0) onProfileChange(profile.copy(curbWeightKg = kg))
            },
        )
        NumericField(
            label = "Driver/Fuel (${units.weightLabel})",
            value = fmt0(occDisplay),
            modifier = Modifier.weight(1f),
            onCommit = { v ->
                val kg = if (isImp) v * VehicleDynoProfile.LB_TO_KG else v
                if (kg in 0.0..600.0) onProfileChange(profile.copy(occupantCargoKg = kg))
            },
        )
    }

    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        NumericField(
            label = "Drag Cd",
            value = fmt2(profile.dragCoefficientCd),
            modifier = Modifier.weight(1f),
            testTag = "plotter-drag-cd",
            onCommit = { v -> if (v in 0.15..0.80) onProfileChange(profile.copy(dragCoefficientCd = v)) },
        )
        val areaDisp = if (isImp) profile.frontalAreaM2 * VehicleDynoProfile.M2_TO_FT2 else profile.frontalAreaM2
        NumericField(
            label = if (isImp) "Area (ft²)" else "Area (m²)",
            value = fmt1(areaDisp),
            modifier = Modifier.weight(1f),
            testTag = "plotter-frontal-area",
            onCommit = { v ->
                val m2 = if (isImp) v * VehicleDynoProfile.FT2_TO_M2 else v
                if (m2 in 0.8..5.0) onProfileChange(profile.copy(frontalAreaM2 = m2))
            },
        )
    }

    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        NumericField(
            label = "Roll Crr",
            value = fmt3(profile.rollingResistanceCrr),
            modifier = Modifier.weight(1f),
            onCommit = { v -> if (v in 0.005..0.05) onProfileChange(profile.copy(rollingResistanceCrr = v)) },
        )
        NumericField(
            label = "Grade (%)",
            value = fmt1(profile.roadGradePct),
            modifier = Modifier.weight(1f),
            onCommit = { v -> if (v in -15.0..15.0) onProfileChange(profile.copy(roadGradePct = v)) },
        )
    }

    // Tire Size
    Kicker("Tire Size")
    var tireText by remember(profile.tireSizeSpec) { mutableStateOf(profile.tireSizeSpec) }
    OutlinedTextField(
        value = tireText,
        onValueChange = { raw ->
            tireText = raw
            VehicleDynoProfile.parseTireDiameterMm(raw)?.let { mm ->
                onProfileChange(profile.copy(tireSizeSpec = raw.trim(), tireDiameterMm = mm))
            }
        },
        label = { Text("Tire Size (e.g. 225/45R17 or 25.0 in)", fontSize = 10.sp) },
        supportingText = {
            Text(
                "OD: ${fmt1(profile.tireDiameterMm / 25.4)} in (${fmt0(profile.tireDiameterMm)} mm)",
                fontSize = 10.sp,
                color = tq.text3,
            )
        },
        singleLine = true,
        textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = TqFonts.Mono),
        modifier = Modifier.fillMaxWidth().testTag("plotter-tire-size"),
    )

    // Transmission Gear Ratios + Final Drive Ratio(s)
    Kicker("Gear Ratios & Final Drive")
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        NumericField(
            label = if (profile.secondaryFinalDriveRatio != null) "FD1 Ratio" else "Final Drive",
            value = fmt3(profile.finalDriveRatio),
            modifier = Modifier.weight(1f),
            testTag = "plotter-final-drive",
            onCommit = { v -> if (v in 1.5..8.0) onProfileChange(profile.copy(finalDriveRatio = v)) },
        )
        if (profile.secondaryFinalDriveRatio != null) {
            NumericField(
                label = "FD2 Ratio",
                value = fmt3(profile.secondaryFinalDriveRatio),
                modifier = Modifier.weight(1f),
                testTag = "plotter-final-drive-2",
                onCommit = { v -> if (v in 1.5..8.0) onProfileChange(profile.copy(secondaryFinalDriveRatio = v)) },
            )
        }
        NumericField(
            label = "Default G",
            value = profile.defaultGear.toString(),
            modifier = Modifier.width(82.dp),
            onCommit = { v ->
                val g = v.toInt().coerceIn(1, 7)
                onProfileChange(profile.copy(defaultGear = g))
            },
        )
    }

    // Editable grid of individual gear ratios (1..6 or 1..7)
    val gears = (1..maxOf(6, profile.gearRatios.keys.maxOrNull() ?: 6)).toList()
    gears.chunked(3).forEach { rowGears ->
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            rowGears.forEach { g ->
                val cur = profile.gearRatios[g] ?: 1.0
                NumericField(
                    label = "G$g",
                    value = fmt3(cur),
                    modifier = Modifier.weight(1f),
                    testTag = "plotter-gear-ratio-$g",
                    onCommit = { v ->
                        if (v in 0.4..6.0) {
                            val updated = profile.gearRatios.toMutableMap()
                            updated[g] = v
                            onProfileChange(profile.copy(gearRatios = updated))
                        }
                    },
                )
            }
        }
    }
    val defTotal = profile.totalRatioForGear(profile.defaultGear)
    if (defTotal != null) {
        Text(
            text = "G${profile.defaultGear} overall ratio: ${fmt3(profile.gearRatios[profile.defaultGear] ?: 1.0)} × ${fmt3(profile.finalDriveForGear(profile.defaultGear))} = ${fmt3(defTotal)}:1",
            fontSize = 10.sp,
            fontFamily = TqFonts.Mono,
            color = tq.text3,
        )
    }

    // Wheel ↔ Crank Conversion + Speed Source
    Kicker("Wheel ↔ Crank & Speed Source")
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Checkbox(
            checked = profile.showCrankEstimate,
            onCheckedChange = { onProfileChange(profile.copy(showCrankEstimate = it)) },
            modifier = Modifier.size(18.dp).testTag("plotter-crank-toggle"),
        )
        Text("Show Crank (BHP)", fontSize = 11.sp, color = tq.text, modifier = Modifier.weight(1f))
        NumericField(
            label = "Loss %",
            value = fmt0(profile.drivetrainLossPct),
            modifier = Modifier.width(86.dp),
            testTag = "plotter-drivetrain-loss",
            onCommit = { v -> if (v in 0.0..35.0) onProfileChange(profile.copy(drivetrainLossPct = v)) },
        )
    }

    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        DynoSpeedSource.entries.forEach { src ->
            CompactPill(
                label = src.label,
                selected = profile.speedSource == src,
                accent = tq.violet,
                onClick = { onProfileChange(profile.copy(speedSource = src)) },
            )
        }
    }

    // Atmospheric & SAE Gating
    Kicker("SAE / Atmospheric Correction")
    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        DynoCorrectionStandard.entries.forEach { std ->
            CompactPill(
                label = std.label,
                selected = profile.correctionStandard == std,
                accent = tq.amber,
                testTag = "plotter-corr-${std.name}",
                onClick = { onProfileChange(profile.copy(correctionStandard = std)) },
            )
        }
    }

    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Checkbox(
            checked = profile.requireLoggedDataForSae,
            onCheckedChange = { onProfileChange(profile.copy(requireLoggedDataForSae = it)) },
            modifier = Modifier.size(16.dp).testTag("plotter-sae-require-logged"),
        )
        Text(
            "Only apply SAE when log carries baro data",
            fontSize = 10.sp,
            color = tq.text2,
        )
    }

    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        val tempDisp = if (isImp) profile.ambientTempC * 9.0 / 5.0 + 32.0 else profile.ambientTempC
        NumericField(
            label = "Fallback ${units.tempLabel}",
            value = fmt0(tempDisp),
            modifier = Modifier.weight(1f),
            testTag = "plotter-fallback-temp",
            onCommit = { v ->
                val cVal = if (isImp) (v - 32.0) * 5.0 / 9.0 else v
                if (cVal in -30.0..60.0) onProfileChange(profile.copy(ambientTempC = cVal))
            },
        )
        NumericField(
            label = "Fallback Baro",
            value = fmt0(profile.baroMbar),
            modifier = Modifier.weight(1f),
            testTag = "plotter-fallback-baro",
            onCommit = { v -> if (v in 650.0..1150.0) onProfileChange(profile.copy(baroMbar = v)) },
        )
    }

    // Smoothing slider
    Column {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("Curve Smoothing", fontSize = 11.sp, color = tq.text2)
            Text(
                text = if (profile.smoothingLevel == 0) "Raw (0)" else "Level ${profile.smoothingLevel}",
                fontSize = 11.sp,
                fontFamily = TqFonts.Mono,
                color = tq.amber,
            )
        }
        Slider(
            value = profile.smoothingLevel.toFloat(),
            onValueChange = { onProfileChange(profile.copy(smoothingLevel = it.toInt().coerceIn(0, 7))) },
            valueRange = 0f..7f,
            steps = 6,
            modifier = Modifier.fillMaxWidth().testTag("plotter-smoothing-slider"),
        )
    }
}

/**
 * Sidebar tab for managing Arbitrary Custom ET Speed/RPM Ranges (e.g. 60–90 mph), Pull Filters,
 * and a categorized parameter browser synchronized with the unified Plot Axes spinners.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun EtsAndChannelsSidebar(
    etRanges: List<EtRangeSpec>,
    onAddEtRange: (EtRangeSpec) -> Unit,
    onRemoveEtRange: (String) -> Unit,
    pullFilter: PullFilterConfig,
    onPullFilterChange: (PullFilterConfig) -> Unit,
    catalog: List<PlotParameterDescriptor>,
    search: String,
    onSearchChange: (String) -> Unit,
    paneConfigs: List<PlotPaneConfig>,
    onToggleChannel: (paneIndex: Int, useRightAxis: Boolean, channelId: String) -> Unit,
    onClearAllChannels: () -> Unit,
) {
    val tq = TqTheme.colors

    // Custom ET Range Builder
    Kicker("Custom ET Ranges (${etRanges.size})")
    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        etRanges.forEach { spec ->
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .background(tq.plate2)
                    .border(1.dp, tq.line, RoundedCornerShape(6.dp))
                    .padding(start = 7.dp, end = 4.dp, top = 3.dp, bottom = 3.dp)
                    .testTag("plotter-et-chip-${spec.id}"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(spec.label, fontSize = 10.sp, fontFamily = TqFonts.Mono, color = tq.text)
                Icon(
                    Icons.Default.Close,
                    contentDescription = "Remove ${spec.label}",
                    tint = tq.text3,
                    modifier = Modifier.size(12.dp).testTag("plotter-et-remove-${spec.id}").clickable { onRemoveEtRange(spec.id) },
                )
            }
        }
    }

    var newKind by remember { mutableStateOf(EtRangeKind.SPEED_MPH) }
    var newStart by remember { mutableStateOf("60") }
    var newEnd by remember { mutableStateOf("90") }

    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        EtRangeKind.entries.forEach { k ->
            CompactPill(
                label = k.unitLabel,
                selected = newKind == k,
                accent = tq.amber,
                testTag = "plotter-et-kind-${k.name}",
                onClick = { newKind = k },
            )
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
        OutlinedTextField(
            value = newStart,
            onValueChange = { newStart = it },
            label = { Text("From", fontSize = 10.sp) },
            singleLine = true,
            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = TqFonts.Mono),
            modifier = Modifier.weight(1f).testTag("plotter-et-start"),
        )
        OutlinedTextField(
            value = newEnd,
            onValueChange = { newEnd = it },
            label = { Text("To", fontSize = 10.sp) },
            singleLine = true,
            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = TqFonts.Mono),
            modifier = Modifier.weight(1f).testTag("plotter-et-end"),
        )
        SmallActionChip(
            icon = Icons.Default.Add,
            label = "Add",
            enabled = run {
                val a = newStart.parseDecimalOrNull()
                val b = newEnd.parseDecimalOrNull()
                a != null && b != null && b > a && a >= 0.0
            },
            testTag = "plotter-et-add",
            onClick = {
                val a = newStart.parseDecimalOrNull() ?: return@SmallActionChip
                val b = newEnd.parseDecimalOrNull() ?: return@SmallActionChip
                if (b > a && a >= 0.0) {
                    onAddEtRange(EtRangeSpec.create(newKind, a, b))
                }
            },
        )
    }

    HorizontalDivider(color = tq.line)

    Kicker("WOT Pull Filter Rules")
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        NumericField(
            label = "Min Throttle %",
            value = fmt0(pullFilter.minThrottlePct),
            modifier = Modifier.weight(1f),
            testTag = "plotter-min-throttle",
            onCommit = { v -> if (v in 20.0..100.0) onPullFilterChange(pullFilter.copy(minThrottlePct = v)) },
        )
        NumericField(
            label = "Min RPM Span",
            value = fmt0(pullFilter.minRpmSpan),
            modifier = Modifier.weight(1f),
            testTag = "plotter-min-rpm-span",
            onCommit = { v -> if (v in 200.0..6000.0) onPullFilterChange(pullFilter.copy(minRpmSpan = v)) },
        )
    }
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        NumericField(
            label = "Clip RPM Min",
            value = pullFilter.rpmMinClip?.let { fmt0(it) } ?: "",
            modifier = Modifier.weight(1f),
            onCommit = { v -> onPullFilterChange(pullFilter.copy(rpmMinClip = v.takeIf { it > 0.0 })) },
            allowBlank = true,
            onClear = { onPullFilterChange(pullFilter.copy(rpmMinClip = null)) },
        )
        NumericField(
            label = "Clip RPM Max",
            value = pullFilter.rpmMaxClip?.let { fmt0(it) } ?: "",
            modifier = Modifier.weight(1f),
            onCommit = { v -> onPullFilterChange(pullFilter.copy(rpmMaxClip = v.takeIf { it > 0.0 })) },
            allowBlank = true,
            onClear = { onPullFilterChange(pullFilter.copy(rpmMaxClip = null)) },
        )
    }

    HorizontalDivider(color = tq.line)

    // Categorized Parameter Browser (synced with the top Axes & Parameter spinners!)
    val totalSelected = remember(paneConfigs) { paneConfigs.sumOf { it.totalSelected } }
    var targetPane by remember { mutableStateOf(0) }
    var targetRight by remember { mutableStateOf(false) }
    var activeCategory by remember { mutableStateOf<LogChannelCategory?>(null) }

    LaunchedEffect(paneConfigs.size) {
        if (targetPane >= paneConfigs.size) targetPane = (paneConfigs.size - 1).coerceAtLeast(0)
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Kicker("All Parameters (${catalog.size})")
        if (totalSelected > 0) {
            MiniTextAction("Clear ($totalSelected)", onClearAllChannels, "plotter-clear-channels")
        }
    }

    // Target pane/axis selector for sidebar checkboxes
    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        paneConfigs.forEachIndexed { pIdx, _ ->
            CompactPill(
                label = "P${pIdx + 1} L",
                selected = targetPane == pIdx && !targetRight,
                accent = tq.lime,
                onClick = { targetPane = pIdx; targetRight = false },
            )
            CompactPill(
                label = "P${pIdx + 1} R",
                selected = targetPane == pIdx && targetRight,
                accent = tq.violet,
                onClick = { targetPane = pIdx; targetRight = true },
            )
        }
    }

    OutlinedTextField(
        value = search,
        onValueChange = onSearchChange,
        placeholder = { Text("Search all ${catalog.size} signals (nmot, zwout, pvdks…)", fontSize = 10.5.sp) },
        singleLine = true,
        textStyle = MaterialTheme.typography.bodySmall,
        modifier = Modifier.fillMaxWidth().testTag("plotter-channel-search"),
    )

    // Category filter chips
    val catCounts = remember(catalog) {
        LogChannelCategory.entries.mapNotNull { cat ->
            val cnt = catalog.count { it.category == cat }
            if (cnt > 0) cat to cnt else null
        }
    }
    Row(
        modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        CompactPill("All", activeCategory == null, tq.amber) { activeCategory = null }
        catCounts.forEach { (cat, cnt) ->
            CompactPill("${cat.shortLabel} ($cnt)", activeCategory == cat, tq.violet) {
                activeCategory = if (activeCategory == cat) null else cat
            }
        }
    }

    val targetSelected = remember(paneConfigs, targetPane, targetRight) {
        val p = paneConfigs.getOrNull(targetPane)
        if (p == null) emptySet()
        else (if (targetRight) p.rightChannelIds else p.leftChannelIds).toSet()
    }
    val filtered = remember(catalog, search, activeCategory) {
        LogChannelCatalog.search(catalog, search, activeCategory)
    }
    val targetAccent = if (targetRight) tq.violet else tq.lime

    if (search.trim().isNotEmpty() || activeCategory != null) {
        filtered.forEach { desc ->
            ParameterCheckboxRow(
                descriptor = desc,
                checked = desc.id in targetSelected,
                accent = targetAccent,
                showCategoryBadge = activeCategory == null,
                testTag = "plotter-sidebar-param-${desc.id}",
                onToggle = { onToggleChannel(targetPane, targetRight, desc.id) },
                tq = tq,
            )
        }
    } else {
        // Group by category with collapsible headers (all channels reachable — zero truncation!)
        var expandedCats by remember { mutableStateOf(setOf(LogChannelCategory.DYNO_AND_CALC, LogChannelCategory.BOOST_PRESSURE)) }
        val grouped = remember(filtered) { filtered.groupBy { it.category } }
        LogChannelCategory.entries.forEach { cat ->
            val items = grouped[cat].orEmpty()
            if (items.isEmpty()) return@forEach
            val isOpen = cat in expandedCats
            val selInCat = items.count { it.id in targetSelected }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(6.dp))
                    .background(tq.plate2)
                    .clickable { expandedCats = if (isOpen) expandedCats - cat else expandedCats + cat }
                    .padding(horizontal = 8.dp, vertical = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "${if (isOpen) "▾" else "▸"} ${cat.label}",
                    fontSize = 10.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = tq.text2,
                )
                Text(
                    text = if (selInCat > 0) "$selInCat/${items.size}" else "${items.size}",
                    fontSize = 9.5.sp,
                    fontFamily = TqFonts.Mono,
                    color = if (selInCat > 0) targetAccent else tq.text3,
                )
            }
            if (isOpen) {
                items.forEach { desc ->
                    ParameterCheckboxRow(
                        descriptor = desc,
                        checked = desc.id in targetSelected,
                        accent = targetAccent,
                        showCategoryBadge = false,
                        testTag = "plotter-sidebar-param-${desc.id}",
                        onToggle = { onToggleChannel(targetPane, targetRight, desc.id) },
                        tq = tq,
                    )
                }
            }
        }
    }
}

// ─────────────────────────────────────────────────────────────────────────────
// Shared Small UI Building Blocks
// ─────────────────────────────────────────────────────────────────────────────

@Composable
internal fun KpiCard(
    label: String,
    value: String,
    sub: String,
    accent: Color,
    modifier: Modifier = Modifier,
) {
    val tq = TqTheme.colors
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .background(tq.plate1)
            .border(1.dp, tq.line, RoundedCornerShape(8.dp))
            .padding(horizontal = 10.dp, vertical = 7.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(label.uppercase(Locale.ROOT), fontSize = 9.sp, letterSpacing = 0.8.sp, color = tq.text3, maxLines = 1)
        Text(value, fontSize = 15.sp, fontFamily = TqFonts.Mono, fontWeight = FontWeight.Bold, color = accent, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(sub, fontSize = 10.sp, color = tq.text2, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
internal fun CompactPill(
    label: String,
    selected: Boolean,
    accent: Color,
    testTag: String? = null,
    onClick: () -> Unit,
) {
    val tq = TqTheme.colors
    val mod = Modifier
        .clip(RoundedCornerShape(6.dp))
        .background(if (selected) accent.copy(alpha = 0.20f) else tq.plate2)
        .border(1.dp, if (selected) accent.copy(alpha = 0.7f) else tq.line, RoundedCornerShape(6.dp))
        .clickable(onClick = onClick)
        .padding(horizontal = 8.dp, vertical = 4.dp)
        .let { if (testTag != null) it.testTag(testTag) else it }
    Text(
        text = label,
        fontSize = 11.sp,
        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
        color = if (selected) tq.text else tq.text2,
        maxLines = 1,
        modifier = mod,
    )
}

@Composable
internal fun SmallActionChip(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    enabled: Boolean,
    testTag: String,
    onClick: () -> Unit,
) {
    val tq = TqTheme.colors
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(tq.plate2)
            .border(1.dp, tq.line, RoundedCornerShape(6.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 8.dp, vertical = 4.dp)
            .testTag(testTag),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Icon(icon, contentDescription = label, tint = if (enabled) tq.amber else tq.text3, modifier = Modifier.size(13.dp))
        Text(label, fontSize = 11.sp, color = if (enabled) tq.text else tq.text3, maxLines = 1)
    }
}

@Composable
internal fun MiniTextAction(label: String, onClick: () -> Unit, testTag: String) {
    val tq = TqTheme.colors
    Text(
        text = label,
        fontSize = 10.sp,
        fontWeight = FontWeight.Medium,
        color = tq.amber,
        modifier = Modifier
            .clip(RoundedCornerShape(4.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 4.dp, vertical = 2.dp)
            .testTag(testTag),
    )
}

@Composable
internal fun QualityBadge(quality: PullQuality, tq: TqColors) {
    val color = when (quality) {
        PullQuality.GOOD -> tq.lime
        PullQuality.INCOMPLETE -> tq.amber
        PullQuality.SHORT -> tq.text3
        PullQuality.NOISY -> tq.coral
    }
    Text(
        text = quality.name,
        fontSize = 9.sp,
        fontWeight = FontWeight.SemiBold,
        color = color,
        modifier = Modifier
            .clip(RoundedCornerShape(4.dp))
            .background(color.copy(alpha = 0.14f))
            .padding(horizontal = 5.dp, vertical = 1.dp),
    )
}

@Composable
internal fun NumericField(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    testTag: String? = null,
    allowBlank: Boolean = false,
    onClear: (() -> Unit)? = null,
    onCommit: (Double) -> Unit,
) {
    var text by remember(value) { mutableStateOf(value) }
    OutlinedTextField(
        value = text,
        onValueChange = { raw ->
            text = raw
            if (raw.isBlank() && allowBlank) {
                onClear?.invoke()
            } else {
                raw.parseDecimalOrNull()?.let(onCommit)
            }
        },
        label = { Text(label, fontSize = 10.sp, maxLines = 1) },
        singleLine = true,
        textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = TqFonts.Mono),
        modifier = modifier.let { if (testTag != null) it.testTag(testTag) else it },
    )
}

internal fun fmt0(v: Double): String = String.format(Locale.US, "%.0f", v)
internal fun fmt1(v: Double): String = String.format(Locale.US, "%.1f", v)
internal fun fmt2(v: Double): String = String.format(Locale.US, "%.2f", v)
internal fun fmt3(v: Double): String = String.format(Locale.US, "%.3f", v)
