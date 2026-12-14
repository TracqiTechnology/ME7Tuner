package ui.screens.krkte

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import data.parser.bin.BinParser
import data.preferences.bin.BinFilePreferences
import data.preferences.krkte.KrkteGdiPreferences
import data.preferences.krkte.KrktePreferences
import data.preferences.krkte.KrktePfiPreferences
import data.preferences.platform.EcuPlatformPreference
import ecu.api.MapWriteTargetPolicy
import ecu.registry.EcuModules
import data.preferences.primaryfueling.PrimaryFuelingPreferences
import data.profile.ProfileManager
import data.writer.BinWriter
import domain.math.map.Map3d
import domain.model.krkte.KrkteCalculator
import domain.model.presets.EnginePresets
import domain.model.presets.FuelPreset
import domain.model.presets.FuelPresets
import kotlinx.coroutines.delay
import androidx.compose.ui.platform.testTag
import ui.components.BinWriteStatus
import ui.components.LabeledParameterRow
import ui.components.WriteStatusLine
import ui.components.binWriteStatusOf
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale
import ui.components.WriteTargetNote
import ui.components.parseDecimalOrNull
import ui.components.binWriteStatusToDraft
import ui.components.isWritable
import ui.components.rememberWriteTarget
import ui.components.writeLabel
import ui.components.writeQuestion
import data.project.draft.WriteTarget
import kotlin.math.sqrt

private val decimalFormat = DecimalFormat("#.####", DecimalFormatSymbols(Locale.ROOT))

/** Platform-aware label: KRKATE on MED17/MED9, KRKTE elsewhere */
private fun krkteLabel(): String =
    EcuModules.forPlatform(EcuPlatformPreference.platform).workflow.nomenclature.krkteLabel

@Composable
fun KrkteScreen() {
    val scrollState = rememberScrollState()
    val module = ui.navigation.currentEcuModule()
    val label = module.workflow.nomenclature.krkteLabel
    val profileVersion by ProfileManager.profileVersion.collectAsState()

    var airDensity by remember(profileVersion) { mutableStateOf(PrimaryFuelingPreferences.airDensity.toString()) }
    var displacement by remember(profileVersion) { mutableStateOf(PrimaryFuelingPreferences.displacement.toString()) }
    var numCylinders by remember(profileVersion) { mutableStateOf(PrimaryFuelingPreferences.numCylinders.toString()) }
    var gasolineDensity by remember(profileVersion) { mutableStateOf(PrimaryFuelingPreferences.gasolineGramsPerCubicCentimeter.toString()) }
    var stoichiometricAfr by remember(profileVersion) { mutableStateOf(PrimaryFuelingPreferences.stoichiometricAfr.toString()) }
    var fuelInjectorSize by remember(profileVersion) { mutableStateOf(PrimaryFuelingPreferences.fuelInjectorSize.toString()) }
    var usePressureAdjustment by remember(profileVersion) { mutableStateOf(false) }
    var ratedPressureBar by remember(profileVersion) { mutableStateOf("3.0") }
    var operatingPressureBar by remember(profileVersion) { mutableStateOf("3.0") }

    val effectiveInjectorSize by remember(fuelInjectorSize, usePressureAdjustment, ratedPressureBar, operatingPressureBar) {
        derivedStateOf {
            val base = fuelInjectorSize.parseDecimalOrNull()?.takeIf { it > 0.0 } ?: return@derivedStateOf Double.NaN
            if (!usePressureAdjustment) return@derivedStateOf base
            val rated = ratedPressureBar.parseDecimalOrNull()?.takeIf { it > 0.0 } ?: return@derivedStateOf Double.NaN
            val operating = operatingPressureBar.parseDecimalOrNull()?.takeIf { it > 0.0 } ?: return@derivedStateOf Double.NaN
            base * sqrt(operating / rated)
        }
    }

    val cylinderDisplacement by remember(displacement, numCylinders) {
        derivedStateOf {
            val disp = displacement.parseDecimalOrNull()?.takeIf { it > 0.0 } ?: 0.0
            val cyl = numCylinders.toIntOrNull() ?: 1
            if (cyl > 0) disp / cyl else 0.0
        }
    }

    val inputsValid by remember(displacement, numCylinders, airDensity, gasolineDensity, stoichiometricAfr, effectiveInjectorSize) {
        derivedStateOf {
            val airDensityVal = airDensity.parseDecimalOrNull()
            val dispVal = displacement.parseDecimalOrNull()
            val cylVal = numCylinders.toIntOrNull()
            val fuelDensityVal = gasolineDensity.parseDecimalOrNull()
            val afrVal = stoichiometricAfr.parseDecimalOrNull()
            airDensityVal != null && airDensityVal > 0.0 &&
                dispVal != null && dispVal > 0.0 &&
                cylVal != null && cylVal > 0 &&
                fuelDensityVal != null && fuelDensityVal > 0.0 &&
                afrVal != null && afrVal > 0.0 &&
                effectiveInjectorSize.isFinite() && effectiveInjectorSize > 0.0
        }
    }

    val krkteResult by remember(displacement, numCylinders, airDensity, gasolineDensity, stoichiometricAfr, effectiveInjectorSize, inputsValid) {
        derivedStateOf {
            if (!inputsValid) return@derivedStateOf Double.NaN
            val airDensityVal = airDensity.parseDecimalOrNull()!!
            val dispVal = displacement.parseDecimalOrNull()!!
            val cylVal = numCylinders.toInt()
            val fuelDensityVal = gasolineDensity.parseDecimalOrNull()!!
            val afrVal = stoichiometricAfr.parseDecimalOrNull()!!
            val cylDisp = dispVal / cylVal
            KrkteCalculator.calculateKrkte(airDensityVal, cylDisp, effectiveInjectorSize, fuelDensityVal, afrVal)
        }
    }

    // #78: Injector size offset — quick KRKATE adjustment for measured injector variance
    var offsetPercent by remember { mutableStateOf(0f) }
    val adjustedKrkte by remember(krkteResult, offsetPercent) {
        derivedStateOf {
            if (offsetPercent == 0f) krkteResult
            else krkteResult * (1.0 + offsetPercent / 100.0)
        }
    }

    // #70: Dual-fuel mode — E0 + E100 KRKATE side-by-side (DS1 flex-fuel capability)
    val supportsDualFuelFlex = module.workflow.capabilities.hasDs1FlexMapSwitch
    val usesFgat0 = module.workflow.capabilities.usesFgat0InsteadOfKrkte
    var dualFuelMode by remember { mutableStateOf(false) }
    var writeE100InDualMode by remember { mutableStateOf(false) }
    var targetGdiOnMed17 by remember { mutableStateOf(false) }
    var e0Density by remember(profileVersion) { mutableStateOf(PrimaryFuelingPreferences.e0Density.toString()) }
    var e0Afr by remember(profileVersion) { mutableStateOf(PrimaryFuelingPreferences.e0Afr.toString()) }
    var e100Density by remember(profileVersion) { mutableStateOf(PrimaryFuelingPreferences.e100Density.toString()) }
    var e100Afr by remember(profileVersion) { mutableStateOf(PrimaryFuelingPreferences.e100Afr.toString()) }
    val e0Krkte by remember(
        displacement, numCylinders, airDensity, effectiveInjectorSize, offsetPercent,
        gasolineDensity, stoichiometricAfr, e0Density, e0Afr
    ) {
        derivedStateOf {
            val airDensityVal = airDensity.parseDecimalOrNull()?.takeIf { it > 0.0 } ?: return@derivedStateOf Double.NaN
            val dispVal = displacement.parseDecimalOrNull()?.takeIf { it > 0.0 } ?: return@derivedStateOf Double.NaN
            val cylVal = numCylinders.toIntOrNull()?.takeIf { it > 0 } ?: return@derivedStateOf Double.NaN
            if (!effectiveInjectorSize.isFinite() || effectiveInjectorSize <= 0.0) return@derivedStateOf Double.NaN
            val cylDisp = dispVal / cylVal
            val manualAfr = stoichiometricAfr.parseDecimalOrNull()?.takeIf { it > 0.0 }
            val manualDensity = gasolineDensity.parseDecimalOrNull()?.takeIf { it > 0.0 }
            val activeE0Density = if (manualDensity != null && (manualAfr == null || manualAfr >= 13.0)) {
                manualDensity
            } else {
                e0Density.parseDecimalOrNull()?.takeIf { it > 0.0 } ?: FuelPresets.E0.densityGPerCc
            }
            val activeE0Afr = if (manualAfr != null && manualAfr >= 13.0) {
                manualAfr
            } else {
                e0Afr.parseDecimalOrNull()?.takeIf { it > 0.0 } ?: FuelPresets.E0.stoichAfr
            }
            val base = KrkteCalculator.calculateKrkte(airDensityVal, cylDisp, effectiveInjectorSize, activeE0Density, activeE0Afr)
            if (offsetPercent == 0f) base else base * (1.0 + offsetPercent / 100.0)
        }
    }
    val e100Krkte by remember(displacement, numCylinders, airDensity, effectiveInjectorSize, offsetPercent, e100Density, e100Afr) {
        derivedStateOf {
            val airDensityVal = airDensity.parseDecimalOrNull()?.takeIf { it > 0.0 } ?: return@derivedStateOf Double.NaN
            val dispVal = displacement.parseDecimalOrNull()?.takeIf { it > 0.0 } ?: return@derivedStateOf Double.NaN
            val cylVal = numCylinders.toIntOrNull()?.takeIf { it > 0 } ?: return@derivedStateOf Double.NaN
            if (!effectiveInjectorSize.isFinite() || effectiveInjectorSize <= 0.0) return@derivedStateOf Double.NaN
            val cylDisp = dispVal / cylVal
            val activeE100Density = e100Density.parseDecimalOrNull()?.takeIf { it > 0.0 } ?: FuelPresets.E100.densityGPerCc
            val activeE100Afr = e100Afr.parseDecimalOrNull()?.takeIf { it > 0.0 } ?: FuelPresets.E100.stoichAfr
            val base = KrkteCalculator.calculateKrkte(airDensityVal, cylDisp, effectiveInjectorSize, activeE100Density, activeE100Afr)
            if (offsetPercent == 0f) base else base * (1.0 + offsetPercent / 100.0)
        }
    }

    // Write prerequisites
    val binFile by BinFilePreferences.file.collectAsState()
    val writeTarget = rememberWriteTarget()
    val binLoaded = binFile.exists() && binFile.isFile

    val krktePreference = remember(profileVersion, targetGdiOnMed17, supportsDualFuelFlex) {
        if (supportsDualFuelFlex) {
            if (targetGdiOnMed17) KrkteGdiPreferences else KrktePfiPreferences
        } else KrktePreferences
    }
    val activeLabel = if (supportsDualFuelFlex) {
        if (targetGdiOnMed17) "KRKATE_GDI" else label
    } else label

    var mapVersion by remember { mutableStateOf(0) }
    LaunchedEffect(krktePreference) { krktePreference.mapChanged.collect { mapVersion++ } }
    // What the BIN holds now: re-read whenever the app publishes a new parse (load, write).
    val parsedMaps by BinParser.mapList.collectAsState()
    val krkteMap = remember(parsedMaps, mapVersion, krktePreference) { krktePreference.getSelectedMap() }
    val krkteMapConfigured = krkteMap != null
    val krkteMapName = krkteMap?.first?.tableName
    val valueToWrite = if (supportsDualFuelFlex && dualFuelMode) {
        if (writeE100InDualMode) e100Krkte else e0Krkte
    } else adjustedKrkte
    val krkteValid = inputsValid && valueToWrite.isFinite() && valueToWrite > 0.0

    val canWrite = !usesFgat0 && binLoaded && krkteMapConfigured && krkteValid

    val binValue = remember(krkteMap) {
        krkteMap?.second?.zAxis?.firstOrNull()?.firstOrNull()
    }
    val ds1Slots = remember(parsedMaps, module, targetGdiOnMed17) {
        if (module.writeTargetPolicy.supportsMapSwitching) {
            val family = if (targetGdiOnMed17) {
                MapWriteTargetPolicy.CalibrationMapFamily.KRKATE_GDI
            } else {
                MapWriteTargetPolicy.CalibrationMapFamily.KRKATE_PFI
            }
            val catalog = module.writeTargetPolicy.discoverTargets(family, parsedMaps)
            KrkteCalculator.Ds1KrkteSlots(
                gasolineSlots = catalog.gasolineSlots.map { it.definition },
                ethanolSlots = catalog.ethanolSlots.map { it.definition }
            )
        } else KrkteCalculator.Ds1KrkteSlots(emptyList(), emptyList())
    }
    val canWriteDs1Slots = supportsDualFuelFlex && binLoaded && ds1Slots.hasSlots && inputsValid &&
        e0Krkte.isFinite() && e0Krkte > 0.0 && e100Krkte.isFinite() && e100Krkte > 0.0

    var showWriteConfirmation by remember { mutableStateOf(false) }
    var showWriteDs1SlotsConfirmation by remember { mutableStateOf(false) }
    var writeStatus by remember { mutableStateOf<BinWriteStatus>(BinWriteStatus.Idle) }

    LaunchedEffect(writeStatus) {
        if (writeStatus == BinWriteStatus.Success) {
            delay(3000)
            writeStatus = BinWriteStatus.Idle
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // Motronic safety notice: M2.x/M3.x/M5.x uses dimensionless FGAT0, not ME7 ms/% KRKTE
        if (usesFgat0) {
            Surface(
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.errorContainer,
                modifier = Modifier.fillMaxWidth().testTag("krkte-motronic-warning")
            ) {
                Text(
                    "Motronic M3.8 / M5.9 uses dimensionless injector constant FGAT0 (~1.0), not ME7 KRKTE (ms/%). " +
                        "Use the Injector Scaling tab to scale FGAT0 by Q_old / Q_new instead of writing ME7 KRKTE directly.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.padding(12.dp)
                )
            }
        }

        // Result card(s)
        if (supportsDualFuelFlex && dualFuelMode) {
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp), modifier = Modifier.fillMaxWidth()) {
                KrkteResultCard(e0Krkte, "$label (E0 Gasoline)", modifier = Modifier.weight(1f))
                KrkteResultCard(e100Krkte, "$label (E100 Ethanol)", modifier = Modifier.weight(1f))
            }
        } else {
            KrkteResultCard(adjustedKrkte, label)
        }

        // Injector offset slider
        InjectorOffsetSection(
            offsetPercent = offsetPercent,
            onOffsetChange = { offsetPercent = it },
            dualFuelMode = dualFuelMode,
            supportsDualFuelFlex = supportsDualFuelFlex,
            onDualFuelToggle = { dualFuelMode = it },
            targetGdiOnMed17 = targetGdiOnMed17,
            onTargetGdiChange = { targetGdiOnMed17 = it },
            writeE100InDualMode = writeE100InDualMode,
            onWriteE100Change = { writeE100InDualMode = it }
        )

        // Two-column layout for inputs
        Row(
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            modifier = Modifier.height(IntrinsicSize.Min)
        ) {
            EngineParametersSection(
                airDensity = airDensity,
                displacement = displacement,
                numCylinders = numCylinders,
                cylinderDisplacement = cylinderDisplacement,
                onDisplacementChange = { newValue ->
                    displacement = newValue
                    newValue.parseDecimalOrNull()?.takeIf { it > 0.0 }?.let { PrimaryFuelingPreferences.displacement = it }
                },
                onNumCylindersChange = { newValue ->
                    numCylinders = newValue
                    newValue.toIntOrNull()?.takeIf { it > 0 }?.let { PrimaryFuelingPreferences.numCylinders = it }
                },
                label = label,
                modifier = Modifier.weight(1f)
            )

            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                FuelPropertiesSection(
                    gasolineDensity = gasolineDensity,
                    stoichiometricAfr = stoichiometricAfr,
                    e0Density = e0Density,
                    e0Afr = e0Afr,
                    e100Density = e100Density,
                    e100Afr = e100Afr,
                    onE0DensityChange = { newValue ->
                        e0Density = newValue
                        newValue.parseDecimalOrNull()?.takeIf { it > 0.0 }?.let { PrimaryFuelingPreferences.e0Density = it }
                    },
                    onE0AfrChange = { newValue ->
                        e0Afr = newValue
                        newValue.parseDecimalOrNull()?.takeIf { it > 0.0 }?.let { PrimaryFuelingPreferences.e0Afr = it }
                    },
                    onE100DensityChange = { newValue ->
                        e100Density = newValue
                        newValue.parseDecimalOrNull()?.takeIf { it > 0.0 }?.let { PrimaryFuelingPreferences.e100Density = it }
                    },
                    onE100AfrChange = { newValue ->
                        e100Afr = newValue
                        newValue.parseDecimalOrNull()?.takeIf { it > 0.0 }?.let { PrimaryFuelingPreferences.e100Afr = it }
                    },
                    onGasolineDensityChange = { newValue ->
                        gasolineDensity = newValue
                        newValue.parseDecimalOrNull()?.takeIf { it > 0.0 }?.let { PrimaryFuelingPreferences.gasolineGramsPerCubicCentimeter = it }
                    },
                    onStoichiometricAfrChange = { newValue ->
                        stoichiometricAfr = newValue
                        newValue.parseDecimalOrNull()?.takeIf { it > 0.0 }?.let { PrimaryFuelingPreferences.stoichiometricAfr = it }
                    },
                    label = label
                )

                InjectorSection(
                    fuelInjectorSize = fuelInjectorSize,
                    onFuelInjectorSizeChange = { newValue ->
                        fuelInjectorSize = newValue
                        newValue.parseDecimalOrNull()?.takeIf { it > 0.0 }?.let { PrimaryFuelingPreferences.fuelInjectorSize = it }
                    },
                    usePressureAdjustment = usePressureAdjustment,
                    onUsePressureAdjustmentChange = { usePressureAdjustment = it },
                    ratedPressureBar = ratedPressureBar,
                    onRatedPressureChange = { ratedPressureBar = it },
                    operatingPressureBar = operatingPressureBar,
                    onOperatingPressureChange = { operatingPressureBar = it },
                    effectiveFlowCcMin = effectiveInjectorSize,
                    isAbsoluteRailPressure = supportsDualFuelFlex && targetGdiOnMed17
                )
            }
        }

        // Write to binary section
        WriteToBinarySection(
            binLoaded = binLoaded,
            binFileName = if (binLoaded) binFile.name else null,
            krkteMapConfigured = krkteMapConfigured,
            krkteMapName = krkteMapName,
            canWrite = canWrite,
            writeTarget = writeTarget,
            binValue = binValue,
            writeStatus = writeStatus,
            onWriteClick = { showWriteConfirmation = true },
            label = activeLabel,
            ds1Slots = ds1Slots,
            canWriteDs1Slots = canWriteDs1Slots,
            onWriteDs1SlotsClick = { showWriteDs1SlotsConfirmation = true }
        )
    }

    if (showWriteDs1SlotsConfirmation) {
        val injectorKind = if (targetGdiOnMed17) "GDI (KRKATE)" else "PFI (KRKATEPFI)"
        AlertDialog(
            onDismissRequest = { showWriteDs1SlotsConfirmation = false },
            title = { Text(writeTarget.writeQuestion("All DS1 $injectorKind Slots")) },
            text = {
                Text(
                    "Write ${ds1Slots.gasolineSlots.size} Gasoline slots (E0 = ${decimalFormat.format(e0Krkte)} ms/%) " +
                        "and ${ds1Slots.ethanolSlots.size} Ethanol slots (E100 = ${decimalFormat.format(e100Krkte)} ms/%) " +
                        "for $injectorKind to the binary?"
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        showWriteDs1SlotsConfirmation = false
                        writeStatus = binWriteStatusToDraft { draftBin ->
                            val e0Map = Map3d().apply { zAxis = arrayOf(arrayOf(e0Krkte)) }
                            val e100Map = Map3d().apply { zAxis = arrayOf(arrayOf(e100Krkte)) }
                            val batch = ds1Slots.gasolineSlots.map { it to e0Map } +
                                ds1Slots.ethanolSlots.map { it to e100Map }
                            BinWriter.writeBatch(draftBin, batch)
                        }
                    }
                ) {
                    Text("Yes")
                }
            },
            dismissButton = {
                TextButton(onClick = { showWriteDs1SlotsConfirmation = false }) {
                    Text("No")
                }
            }
        )
    }

    if (showWriteConfirmation) {
        val writeFuelSuffix = if (supportsDualFuelFlex && dualFuelMode) {
            if (writeE100InDualMode) " (E100 = ${decimalFormat.format(valueToWrite)} ms/%)"
            else " (E0 = ${decimalFormat.format(valueToWrite)} ms/%)"
        } else ""
        AlertDialog(
            onDismissRequest = { showWriteConfirmation = false },
            title = { Text(writeTarget.writeQuestion(activeLabel)) },
            text = { Text("Are you sure you want to write $activeLabel$writeFuelSuffix to the binary?") },
            confirmButton = {
                TextButton(
                    onClick = {
                        showWriteConfirmation = false
                        val krkteTable = krktePreference.getSelectedMap()
                        if (krkteTable != null) {
                            writeStatus = binWriteStatusToDraft { draftBin ->
                                val tableDefinition = krkteTable.first
                                val map = Map3d()
                                map.zAxis = arrayOf(arrayOf(valueToWrite))
                                BinWriter.write(draftBin, tableDefinition, map)
                            }
                        }
                    }
                ) {
                    Text("Yes")
                }
            },
            dismissButton = {
                TextButton(onClick = { showWriteConfirmation = false }) {
                    Text("No")
                }
            }
        )
    }
}

@Composable
private fun KrkteResultCard(krkteResult: Double, label: String = "KRKTE", modifier: Modifier = Modifier) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        tonalElevation = 2.dp,
        modifier = modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = "Calculated $label",
                style = MaterialTheme.typography.titleMedium
            )
            Text(
                text = "Primary fueling constant (injector open time per % load)",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 8.dp)
            )
            Row(
                verticalAlignment = Alignment.Bottom,
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                Text(
                    text = if (krkteResult.isFinite() && krkteResult > 0.0) decimalFormat.format(krkteResult) else "—",
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.testTag("krkte-result")
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "ms/%",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 4.dp)
                )
            }
        }
    }
}

@Composable
private fun InjectorOffsetSection(
    offsetPercent: Float,
    onOffsetChange: (Float) -> Unit,
    dualFuelMode: Boolean,
    supportsDualFuelFlex: Boolean,
    onDualFuelToggle: (Boolean) -> Unit,
    targetGdiOnMed17: Boolean = false,
    onTargetGdiChange: (Boolean) -> Unit = {},
    writeE100InDualMode: Boolean = false,
    onWriteE100Change: (Boolean) -> Unit = {}
) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        tonalElevation = 1.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column {
                    Text("Injector Offset: ${if (offsetPercent >= 0) "+" else ""}${offsetPercent.toInt()}%",
                        style = MaterialTheme.typography.labelMedium)
                    Text(
                        "Quick-adjust for measured injector variance",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (offsetPercent != 0f) {
                    TextButton(onClick = { onOffsetChange(0f) }) { Text("Reset") }
                }
            }
            Slider(
                value = offsetPercent,
                onValueChange = onOffsetChange,
                valueRange = -25f..25f,
                steps = 49
            )

            if (supportsDualFuelFlex) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(top = 4.dp)
                ) {
                    Text("Target map:", style = MaterialTheme.typography.labelMedium)
                    FilterChip(
                        selected = !targetGdiOnMed17,
                        onClick = { onTargetGdiChange(false) },
                        label = { Text("KRKATE_PFI") },
                        modifier = Modifier.testTag("krkte-target-pfi")
                    )
                    FilterChip(
                        selected = targetGdiOnMed17,
                        onClick = { onTargetGdiChange(true) },
                        label = { Text("KRKATE_GDI") },
                        modifier = Modifier.testTag("krkte-target-gdi")
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Checkbox(
                        checked = dualFuelMode,
                        onCheckedChange = onDualFuelToggle,
                        modifier = Modifier.testTag("krkte-dual-fuel-toggle")
                    )
                    Text("Dual Fuel Mode (E0 + E100)", style = MaterialTheme.typography.labelMedium)
                    if (dualFuelMode) {
                        FilterChip(
                            selected = !writeE100InDualMode,
                            onClick = { onWriteE100Change(false) },
                            label = { Text("Write E0") },
                            modifier = Modifier.testTag("krkte-write-e0")
                        )
                        FilterChip(
                            selected = writeE100InDualMode,
                            onClick = { onWriteE100Change(true) },
                            label = { Text("Write E100") },
                            modifier = Modifier.testTag("krkte-write-e100")
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun EngineParametersSection(
    airDensity: String,
    displacement: String,
    numCylinders: String,
    cylinderDisplacement: Double,
    onDisplacementChange: (String) -> Unit,
    onNumCylindersChange: (String) -> Unit,
    label: String = "KRKTE",
    modifier: Modifier = Modifier
) {
    var engineDropdownExpanded by remember { mutableStateOf(false) }

    Surface(
        shape = MaterialTheme.shapes.medium,
        tonalElevation = 1.dp,
        modifier = modifier.fillMaxHeight()
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = "Engine Parameters",
                style = MaterialTheme.typography.titleMedium
            )
            Text(
                text = "Physical engine characteristics",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 12.dp)
            )

            // Engine preset dropdown
            Box {
                OutlinedButton(onClick = { engineDropdownExpanded = true }, modifier = Modifier.fillMaxWidth()) {
                    Text("Apply Engine Preset")
                }
                DropdownMenu(expanded = engineDropdownExpanded, onDismissRequest = { engineDropdownExpanded = false }) {
                    EnginePresets.all.forEach { preset ->
                        DropdownMenuItem(
                            text = { Text(preset.name) },
                            onClick = {
                                onDisplacementChange((preset.displacementCc / 1000.0).toString())
                                onNumCylindersChange(preset.cylinderCount.toString())
                                engineDropdownExpanded = false
                            }
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.height(8.dp))

            DerivedRow(
                label = "Air Density",
                value = airDensity,
                unit = "g/dm\u00B3",
                description = "Constant at 0\u00B0C and 1013 hPa"
            )

            LabeledParameterRow(
                label = "Engine Displacement",
                value = displacement,
                unit = "dm\u00B3",
                tooltip = "Total swept displacement of the engine in litres (dm³). Determines cylinder volume and is used directly in the $label fuel constant calculation.",
                onValueChange = onDisplacementChange
            )

            LabeledParameterRow(
                label = "Number of Cylinders",
                value = numCylinders,
                unit = "",
                tooltip = "Number of engine cylinders. Divides total displacement into per-cylinder volume for the $label calculation.",
                onValueChange = onNumCylindersChange
            )

            DerivedRow(
                label = "Cylinder Displacement",
                value = decimalFormat.format(cylinderDisplacement),
                unit = "dm\u00B3",
                description = "Displacement / Cylinders",
                valueTag = "krkte-cylinder-displacement"
            )
        }
    }
}

@Composable
private fun FuelPropertiesSection(
    gasolineDensity: String,
    stoichiometricAfr: String,
    e0Density: String,
    e0Afr: String,
    e100Density: String,
    e100Afr: String,
    onE0DensityChange: (String) -> Unit,
    onE0AfrChange: (String) -> Unit,
    onE100DensityChange: (String) -> Unit,
    onE100AfrChange: (String) -> Unit,
    onGasolineDensityChange: (String) -> Unit,
    onStoichiometricAfrChange: (String) -> Unit,
    label: String = "KRKTE"
) {
    var fuelDropdownExpanded by remember { mutableStateOf(false) }
    var blendSliderValue by remember { mutableStateOf(0f) }
    var showBlendSlider by remember { mutableStateOf(false) }
    var expertMode by remember { mutableStateOf(false) }

    fun applyBlend(ethPct: Float) {
        val e0 = if (expertMode) FuelPreset(
            "E0",
            e0Density.parseDecimalOrNull()?.takeIf { it > 0.0 } ?: 0.755,
            e0Afr.parseDecimalOrNull()?.takeIf { it > 0.0 } ?: 14.7
        ) else FuelPresets.E0
        val e100 = if (expertMode) FuelPreset(
            "E100",
            e100Density.parseDecimalOrNull()?.takeIf { it > 0.0 } ?: 0.789,
            e100Afr.parseDecimalOrNull()?.takeIf { it > 0.0 } ?: 9.0
        ) else FuelPresets.E100
        val blended = FuelPresets.blend(ethPct.toDouble(), e0, e100)
        onGasolineDensityChange(blended.densityGPerCc.toString())
        onStoichiometricAfrChange(blended.stoichAfr.toString())
    }

    Surface(
        shape = MaterialTheme.shapes.medium,
        tonalElevation = 1.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = "Fuel Properties",
                style = MaterialTheme.typography.titleMedium
            )
            Text(
                text = "Fuel density and stoichiometric ratio",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 12.dp)
            )

            // Fuel preset dropdown
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(modifier = Modifier.weight(1f)) {
                    OutlinedButton(onClick = { fuelDropdownExpanded = true }, modifier = Modifier.fillMaxWidth()) {
                        Text("Apply Fuel Preset")
                    }
                    DropdownMenu(expanded = fuelDropdownExpanded, onDismissRequest = { fuelDropdownExpanded = false }) {
                        FuelPresets.all.forEach { preset ->
                            DropdownMenuItem(
                                text = { Text("${preset.name} (ρ=${preset.densityGPerCc}, AFR=${preset.stoichAfr})") },
                                onClick = {
                                    onGasolineDensityChange(preset.densityGPerCc.toString())
                                    onStoichiometricAfrChange(preset.stoichAfr.toString())
                                    fuelDropdownExpanded = false
                                    showBlendSlider = false
                                    expertMode = false
                                    blendSliderValue = if (preset.name.contains("E85")) 85f else 0f
                                }
                            )
                        }
                        DropdownMenuItem(
                            text = { Text("Ethanol Blend (E0–E100 slider)") },
                            onClick = {
                                showBlendSlider = true
                                fuelDropdownExpanded = false
                            }
                        )
                    }
                }
            }

            if (showBlendSlider) {
                Spacer(modifier = Modifier.height(8.dp))
                Text("Ethanol Blend: E${blendSliderValue.toInt()}", style = MaterialTheme.typography.labelMedium)
                Slider(
                    value = blendSliderValue,
                    onValueChange = {
                        blendSliderValue = it
                        applyBlend(it)
                    },
                    valueRange = 0f..100f,
                    steps = 19
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Expert", style = MaterialTheme.typography.labelMedium)
                    Spacer(modifier = Modifier.width(4.dp))
                    Checkbox(
                        checked = expertMode,
                        onCheckedChange = {
                            expertMode = it
                            applyBlend(blendSliderValue)
                        },
                        modifier = Modifier.testTag("krkte-expert-toggle")
                    )
                }
            }

            AnimatedVisibility(visible = expertMode && showBlendSlider) {
                Column {
                    Spacer(modifier = Modifier.height(8.dp))
                    Text("E0 Endpoint", style = MaterialTheme.typography.labelLarge)
                    LabeledParameterRow(
                        label = "Gasoline Density",
                        value = e0Density,
                        unit = "g/cc",
                        tooltip = "E0 (pure gasoline) density for flex fuel blending. Default 0.755 g/cc per FR BGKV; " +
                            "some references use 0.7135 g/cc (see gasoline density tooltip for details).",
                        onValueChange = {
                            onE0DensityChange(it)
                            applyBlend(blendSliderValue)
                        }
                    )
                    LabeledParameterRow(
                        label = "Stoichiometric AFR",
                        value = e0Afr,
                        unit = "",
                        tooltip = "E0 (pure gasoline) stoichiometric air-fuel ratio.",
                        onValueChange = {
                            onE0AfrChange(it)
                            applyBlend(blendSliderValue)
                        }
                    )

                    Spacer(modifier = Modifier.height(8.dp))
                    Text("E100 Endpoint", style = MaterialTheme.typography.labelLarge)
                    LabeledParameterRow(
                        label = "Ethanol Density",
                        value = e100Density,
                        unit = "g/cc",
                        tooltip = "E100 (pure ethanol) density for flex fuel blending.",
                        onValueChange = {
                            onE100DensityChange(it)
                            applyBlend(blendSliderValue)
                        }
                    )
                    LabeledParameterRow(
                        label = "Stoichiometric AFR",
                        value = e100Afr,
                        unit = "",
                        tooltip = "E100 (pure ethanol) stoichiometric air-fuel ratio.",
                        onValueChange = {
                            onE100AfrChange(it)
                            applyBlend(blendSliderValue)
                        }
                    )

                    Spacer(modifier = Modifier.height(8.dp))
                    Text("Current Blend (derived)", style = MaterialTheme.typography.labelLarge)
                    DerivedRow(
                        label = "Density",
                        value = gasolineDensity,
                        unit = "g/cc"
                    )
                    DerivedRow(
                        label = "Stoichiometric AFR",
                        value = stoichiometricAfr,
                        unit = ""
                    )
                }
            }

            // Only show manual density/AFR fields when NOT in expert blend mode
            if (!(expertMode && showBlendSlider)) {
                Spacer(modifier = Modifier.height(8.dp))

                LabeledParameterRow(
                    label = "Gasoline Density",
                    value = gasolineDensity,
                    unit = "g/cc",
                    tooltip = "Mass of gasoline per cubic centimetre (g/cc). Default: 0.755 g/cc per the Funktionsrahmen " +
                        "BGKV section (ρ₀ₖₛ = 755 g/dm³). Note: the ME7.5 guide and the FR KRKATE section derive " +
                        "the 1.05 valve correction factor from 0.7135 g/cc, creating a contradiction. " +
                        "Using 0.7135 produces a richer calibration (safer for modified injectors). " +
                        "Editable — enter any value to match your fuel or preference.",
                    onValueChange = onGasolineDensityChange
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.padding(top = 4.dp, bottom = 4.dp)
                ) {
                    val curDensity = gasolineDensity.parseDecimalOrNull()
                    FilterChip(
                        selected = curDensity != null && kotlin.math.abs(curDensity - 0.755) < 0.001,
                        onClick = { onGasolineDensityChange("0.755") },
                        label = { Text("0.755 (FR BGKV)") },
                        modifier = Modifier.testTag("krkte-density-0755")
                    )
                    FilterChip(
                        selected = curDensity != null && kotlin.math.abs(curDensity - 0.7135) < 0.001,
                        onClick = { onGasolineDensityChange("0.7135") },
                        label = { Text("0.7135 (Bosch FR)") },
                        modifier = Modifier.testTag("krkte-density-07135")
                    )
                }

                LabeledParameterRow(
                    label = "Stoichiometric A/F Ratio",
                    value = stoichiometricAfr,
                    unit = "",
                    tooltip = "Mass ratio of air to fuel at complete combustion. Gasoline ≈ 14.7:1. Affects the calculated fuel mass per cycle in $label.",
                    onValueChange = onStoichiometricAfrChange
                )
            }
        }
    }
}

@Composable
private fun InjectorSection(
    fuelInjectorSize: String,
    onFuelInjectorSizeChange: (String) -> Unit,
    usePressureAdjustment: Boolean = false,
    onUsePressureAdjustmentChange: (Boolean) -> Unit = {},
    ratedPressureBar: String = "3.0",
    onRatedPressureChange: (String) -> Unit = {},
    operatingPressureBar: String = "3.0",
    onOperatingPressureChange: (String) -> Unit = {},
    effectiveFlowCcMin: Double = Double.NaN,
    isAbsoluteRailPressure: Boolean = false
) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        tonalElevation = 1.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = "Fuel Injector",
                style = MaterialTheme.typography.titleMedium
            )
            Text(
                text = "Injector flow rate",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 12.dp)
            )

            LabeledParameterRow(
                label = "Injector Size",
                value = fuelInjectorSize,
                unit = "cc/min",
                tooltip = "Static injector flow rate (cc/min). If operating fuel rail pressure differs from the datasheet rated pressure (e.g. 4-bar rated PFI on 3-bar RS3 rail, or 3-bar rated injector on 4-bar ME7 FPR), enable the rail-pressure adjustment below.",
                onValueChange = onFuelInjectorSizeChange
            )

            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.padding(top = 6.dp)
            ) {
                Checkbox(
                    checked = usePressureAdjustment,
                    onCheckedChange = onUsePressureAdjustmentChange,
                    modifier = Modifier.testTag("krkte-pressure-adjust-toggle")
                )
                Text(
                    text = "Adjust for rail pressure (rated vs operating)",
                    style = MaterialTheme.typography.bodySmall
                )
            }

            AnimatedVisibility(visible = usePressureAdjustment) {
                val pressureUnit = if (isAbsoluteRailPressure) "bar abs" else "bar gauge (ΔP)"
                Column(modifier = Modifier.padding(top = 6.dp)) {
                    LabeledParameterRow(
                        label = if (isAbsoluteRailPressure) "Rated Pressure (abs)" else "Rated Pressure (gauge)",
                        value = ratedPressureBar,
                        unit = pressureUnit,
                        tooltip = if (isAbsoluteRailPressure) {
                            "Datasheet test pressure (bar absolute) at which the GDI injector flow rate was rated (e.g. 240 bar abs)."
                        } else {
                            "Datasheet test differential pressure (bar gauge / ΔP) at which the injector size above was rated (e.g. 3.0 bar gauge standard)."
                        },
                        onValueChange = onRatedPressureChange
                    )
                    LabeledParameterRow(
                        label = if (isAbsoluteRailPressure) "Operating Rail (abs)" else "Operating Rail (gauge)",
                        value = operatingPressureBar,
                        unit = pressureUnit,
                        tooltip = if (isAbsoluteRailPressure) {
                            "Actual operating HPFP fuel rail pressure (bar absolute). Effective flow = Q_rated × √(P_operating / P_rated)."
                        } else {
                            "Actual operating fuel rail differential pressure (bar gauge / ΔP). Effective flow = Q_rated × √(P_operating / P_rated)."
                        },
                        onValueChange = onOperatingPressureChange
                    )
                    if (effectiveFlowCcMin.isFinite() && effectiveFlowCcMin > 0.0) {
                        DerivedRow(
                            label = "Effective Flow",
                            value = String.format(java.util.Locale.ROOT, "%.1f", effectiveFlowCcMin),
                            unit = "cc/min"
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun WriteToBinarySection(
    binLoaded: Boolean,
    binFileName: String?,
    krkteMapConfigured: Boolean,
    krkteMapName: String?,
    canWrite: Boolean,
    writeTarget: WriteTarget,
    binValue: Double?,
    writeStatus: BinWriteStatus,
    onWriteClick: () -> Unit,
    label: String = "KRKTE",
    ds1Slots: KrkteCalculator.Ds1KrkteSlots = KrkteCalculator.Ds1KrkteSlots(emptyList(), emptyList()),
    canWriteDs1Slots: Boolean = false,
    onWriteDs1SlotsClick: () -> Unit = {}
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
                label = "$label map",
                detail = if (krkteMapConfigured) krkteMapName!! else "Not configured",
                met = krkteMapConfigured
            )

            if (binValue != null) {
                Text(
                    text = "In BIN: %.6f ms/%%".format(Locale.ROOT, binValue),
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(top = 4.dp).testTag("krkte-bin-value")
                )
            }

            if (ds1Slots.hasSlots) {
                Text(
                    text = "DS1 flex-fuel map-switch slots detected (${ds1Slots.gasolineSlots.size} Gasoline + ${ds1Slots.ethanolSlots.size} Ethanol). " +
                        "DS1 tunes read those active slots instead of the single stock scalar.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.secondary,
                    modifier = Modifier.padding(top = 6.dp)
                )
            }

            Spacer(modifier = Modifier.height(12.dp))

            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Button(
                    onClick = onWriteClick,
                    enabled = canWrite && writeTarget.isWritable
                ) {
                    Text(writeTarget.writeLabel(label))
                }

                if (ds1Slots.hasSlots) {
                    OutlinedButton(
                        onClick = onWriteDs1SlotsClick,
                        enabled = canWriteDs1Slots && writeTarget.isWritable,
                        modifier = Modifier.testTag("krkte-write-ds1-slots")
                    ) {
                        Text("Write All DS1 E0 + E100 Slots")
                    }
                }

                WriteStatusLine(
                    status = writeStatus,
                    modifier = Modifier.testTag("krkte-write-status")
                )
            }

            WriteTargetNote(writeTarget)

            if (!canWrite) {
                val message = when {
                    !binLoaded && !krkteMapConfigured -> "Load a BIN file and configure the $label map in the Configuration screen."
                    !binLoaded -> "Load a BIN file to write."
                    else -> "Configure the $label map definition in the Configuration screen."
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
            modifier = Modifier.width(80.dp)
        )

        Text(
            text = detail,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun DerivedRow(label: String, value: String, unit: String, description: String? = null, valueTag: String? = null) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "$label:",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f)
            )
            Text(
                text = value,
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.End,
                modifier = Modifier.width(120.dp).then(if (valueTag != null) Modifier.testTag(valueTag) else Modifier)
            )
            if (unit.isNotEmpty()) {
                Text(
                    text = unit,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 8.dp).width(60.dp)
                )
            } else {
                Spacer(modifier = Modifier.width(68.dp))
            }
        }
        if (description != null) {
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.outline,
                modifier = Modifier.padding(top = 2.dp)
            )
        }
    }
}

// LabeledParameterRow used here is defined in ui.components.InfoTooltip
