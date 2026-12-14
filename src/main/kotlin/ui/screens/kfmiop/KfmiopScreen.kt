package ui.screens.kfmiop

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import data.parser.xdf.SharedAxisQuery
import androidx.compose.ui.unit.dp
import data.parser.bin.BinParser
import data.parser.med17log.Med17LogParser
import data.parser.xdf.TableDefinition
import data.preferences.MapPreference
import data.preferences.bin.BinFilePreferences
import data.preferences.kfmiop.KfmiopPreferences
import data.preferences.plsol.PlsolPreferences
import data.preferences.SharedAxisPreferences
import data.profile.ProfileManager
import data.writer.BinWriter
import domain.math.AxisRescaler
import domain.math.map.Map3d
import domain.model.kfmiop.Kfmiop
import domain.model.plsol.Plsol
import domain.model.rlsol.Rlsol
import data.preferences.platform.EcuPlatformPreference
import ecu.api.EcuPhysicsModel
import ecu.registry.EcuModules
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlin.math.ceil
import kotlin.math.roundToInt
import ui.screens.logs.LogTool
import ui.screens.logs.rememberToolLogs
import ui.components.rememberTableDefinitions
import ui.components.ChartSeries
import ui.components.LineChart
import ui.components.MapAxis
import ui.components.MapPickerDialog
import ui.components.MapTable
import ui.components.ParameterField
import ui.components.SettingsAndComparison
import data.writer.SharedAxisBatch
import ui.components.BinWriteStatus
import ui.components.SharedAxisConfirmationText
import ui.components.confirmResamplesListedMaps
import ui.components.refuseUnreliableKpResample
import ui.components.sharedAxisSiblingPairs
import ui.components.BoundedWriteStatusLine
import ui.components.binWriteStatusOf
import ui.components.WriteTargetNote
import ui.components.parseDecimalOrNull
import ui.components.binWriteStatusToDraft
import ui.components.isWritable
import ui.components.rememberWriteTarget
import ui.components.writeLabel
import ui.components.writeQuestion
import data.project.CurrentProject
import data.project.draft.WriteTarget
import domain.model.me7.Me7ProtectionMaps
import ui.components.WriteStatusLine
import ui.components.valueAboveMaximumText
import ui.navigation.CalibrationTab
import ui.theme.ChartRed
import ui.theme.Primary

private enum class BoostUnit(val label: String) {
    PSI("PSI"),
    MBAR("mbar abs");

    fun convert(psiValue: Double): Double = when (this) {
        PSI -> psiValue
        MBAR -> psiValue / 0.0145038 + 1013.0
    }

    fun convertMap(map: Map3d): Map3d {
        if (this == PSI) return map
        val newZ = Array(map.zAxis.size) { r ->
            Array(map.zAxis[r].size) { c -> convert(map.zAxis[r][c]) }
        }
        return Map3d(map.xAxis, map.yAxis, newZ)
    }

    fun convertPoints(points: List<Pair<Double, Double>>): List<Pair<Double, Double>> {
        if (this == PSI) return points
        return points.map { (rpm, psi) -> Pair(rpm, convert(psi)) }
    }
}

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

@Composable
fun KfmiopScreen() {
    val mapList by BinParser.mapList.collectAsState()
    val tableDefinitions = rememberTableDefinitions()

    var showMapPicker by remember { mutableStateOf(false) }

    // Reactive map selection — recompose when user picks a new map
    var mapVersion by remember { mutableStateOf(0) }
    LaunchedEffect(Unit) { KfmiopPreferences.mapChanged.collect { mapVersion++ } }
    val kfmiopPair = remember(mapList, mapVersion) { findMap(mapList, KfmiopPreferences) }
    val inputKfmiop = kfmiopPair?.second
    val platform = EcuPlatformPreference.platform
    val ecuModule = EcuModules.forPlatform(platform)
    val physics = ecuModule.physics
    val workflow = ecuModule.workflow
    val caps = workflow.capabilities

    // MED9 stores KFMIOP with RPM on x and load on y — the inverse of the algorithm
    // convention. Detect the stored orientation from axis metadata and normalize to
    // xAxis=load, yAxis=RPM before any calculation, display, or edit. ME7 passes through.
    val storedRpmOnX = remember(kfmiopPair, platform) {
        KfmiopAxisConvention.storedRpmOnX(kfmiopPair?.first, platform)
    }
    val normalizedKfmiop = remember(inputKfmiop, storedRpmOnX) {
        if (inputKfmiop != null) KfmiopAxisConvention.normalize(inputKfmiop, storedRpmOnX) else null
    }

    // Detect scalar KFMIOP (MED17/DS1: 1×1 map with empty axes)
    val isScalar = normalizedKfmiop != null && normalizedKfmiop.xAxis.isEmpty() && normalizedKfmiop.yAxis.isEmpty()
    val mapLabel = CalibrationTab.KFMIOP.labelFor(platform)

    // --- Scalar mode state (MED17/DS1) ---
    val currentScalarValue = if (isScalar) {
        normalizedKfmiop!!.zAxis.firstOrNull()?.firstOrNull() ?: 0.0
    } else 0.0

    var editedScalarValue by remember(currentScalarValue) {
        mutableStateOf(currentScalarValue.toString())
    }

    val scalarTargetRefusal: String? = remember(editedScalarValue, isScalar) {
        if (!isScalar) return@remember null
        val v = editedScalarValue.parseDecimalOrNull()
        if (v == null || !v.isFinite() || v <= 0.0) {
            "Target max load ceiling must be a finite positive percentage."
        } else null
    }

    val scalarOutputMap = remember(editedScalarValue, scalarTargetRefusal, kfmiopPair, isScalar) {
        if (isScalar && scalarTargetRefusal == null) {
            val newValue = editedScalarValue.parseDecimalOrNull()!!
            Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(newValue)))
        } else null
    }

    // --- 2D mode state (ME7 / MED17 2D) ---
    val profileVersion by ProfileManager.profileVersion.collectAsState()
    var desiredMaxMapPressure by remember(profileVersion) {
        mutableStateOf(KfmiopPreferences.maxMapPressure.toString())
    }
    var desiredMaxBoostPressure by remember(profileVersion) {
        mutableStateOf(KfmiopPreferences.maxBoostPressure.toString())
    }
    // MED17 opt-in native PLSOL (fupsrls_w / pbrints_w) pressure model + logged WOT envelope overlay
    var useMed17PlsolModel by remember(profileVersion) { mutableStateOf(false) }
    var med17Fupsrls by remember(profileVersion) {
        mutableStateOf(PlsolPreferences.kfurl.takeIf { it.isFinite() && it > 0.0 } ?: 0.1037)
    }
    var med17Pbrints by remember(profileVersion) {
        mutableStateOf(PlsolPreferences.pbrints.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0)
    }
    var showChartGuide by remember { mutableStateOf(false) }
    val med17ToolLogs = if (physics.usesAdaptiveVeModel) rememberToolLogs(LogTool.PLSOL) else null
    var loggedEnvelope by remember { mutableStateOf<Kfmiop.LoggedEnvelopeSummary?>(null) }
    LaunchedEffect(ecuModule, med17ToolLogs?.signature, normalizedKfmiop) {
        if (!physics.usesAdaptiveVeModel) {
            loggedEnvelope = null
            return@LaunchedEffect
        }
        val files = med17ToolLogs?.files.orEmpty()
        if (files.isEmpty()) {
            loggedEnvelope = null
            return@LaunchedEffect
        }
        loggedEnvelope = withContext(Dispatchers.IO) {
            ecuModule.logs.summarizeKfmiopEnvelope(files, normalizedKfmiop)
        }
    }
    val pressureToLoadFn: (Double) -> Double = remember(physics, useMed17PlsolModel, med17Fupsrls, med17Pbrints) {
        val params = EcuPhysicsModel.LoadPressureParams(
            baroMbar = Kfmiop.AMBIENT_PRESSURE_MBAR,
            intakeTempC = 0.0,
            coolantTempC = 96.0,
            kfurl = 0.106,
            fupsrls = med17Fupsrls,
            pbrintsMbar = med17Pbrints,
            useNativeMed17Model = physics.usesAdaptiveVeModel && useMed17PlsolModel
        )
        val fn: (Double) -> Double = { p -> physics.pressureToLoad(p, params) }
        fn
    }
    val loadToPressureFn: (Double) -> Double = remember(physics, useMed17PlsolModel, med17Fupsrls, med17Pbrints) {
        val params = EcuPhysicsModel.LoadPressureParams(
            baroMbar = Kfmiop.AMBIENT_PRESSURE_MBAR,
            intakeTempC = 0.0,
            coolantTempC = 96.0,
            kfurl = 0.106,
            fupsrls = med17Fupsrls,
            pbrintsMbar = med17Pbrints,
            useNativeMed17Model = physics.usesAdaptiveVeModel && useMed17PlsolModel
        )
        val fn: (Double) -> Double = { load -> physics.loadToPressure(load, params) }
        fn
    }

    // Torque normalization scalar (MDNORM, Nm) — supported on MED17.
    val mdnormPair = remember(mapList, physics.supportsMdnormScaling, isScalar) {
        if (physics.supportsMdnormScaling && !isScalar) Kfmiop.findMdnormMap(mapList) else null
    }
    val currentMdnormNm = mdnormPair?.second?.zAxis?.firstOrNull()?.firstOrNull()
    val mdnormEncodableRange = remember(mdnormPair) {
        mdnormPair?.first?.zAxis?.let { z -> runCatching { BinWriter.encodableRange(z) }.getOrNull() }
    }
    var targetMdnormText by remember(currentMdnormNm) {
        mutableStateOf(
            currentMdnormNm?.let {
                if (it % 1.0 == 0.0) it.toLong().toString() else "%.1f".format(java.util.Locale.ROOT, it)
            } ?: ""
        )
    }
    val mdnormTargetRefusal: String? = remember(mdnormPair, currentMdnormNm, targetMdnormText, mdnormEncodableRange) {
        if (mdnormPair == null || currentMdnormNm == null || targetMdnormText.isBlank()) return@remember null
        val v = targetMdnormText.parseDecimalOrNull()
        val maxNm = mdnormEncodableRange?.endInclusive ?: 2550.0
        when {
            v == null || !v.isFinite() || v <= 0.0 -> "Target MDNORM must be a finite positive torque (Nm)."
            v > maxNm + 1e-6 -> "Target MDNORM (${"%.0f".format(java.util.Locale.ROOT, v)} Nm) exceeds maximum encodable ${"%.0f".format(java.util.Locale.ROOT, maxNm)} Nm."
            else -> null
        }
    }
    val targetMdnormNm: Double? = remember(mdnormPair, currentMdnormNm, targetMdnormText, mdnormTargetRefusal) {
        if (mdnormPair == null || currentMdnormNm == null || mdnormTargetRefusal != null) null
        else targetMdnormText.parseDecimalOrNull() ?: currentMdnormNm
    }
    val mdnormChanged = currentMdnormNm != null && targetMdnormNm != null && kotlin.math.abs(targetMdnormNm - currentMdnormNm) > 0.5
    val mdnormScale = if (mdnormChanged && targetMdnormNm > 0.0) {
        currentMdnormNm / targetMdnormNm
    } else 1.0

    val targetPressuresRefusal: String? = remember(desiredMaxMapPressure, desiredMaxBoostPressure, normalizedKfmiop, isScalar, pressureToLoadFn) {
        if (isScalar) return@remember null
        val mapVal = desiredMaxMapPressure.parseDecimalOrNull()
        val boostVal = desiredMaxBoostPressure.parseDecimalOrNull()
        val mapLoad = if (mapVal != null && mapVal.isFinite() && mapVal > 0.0) {
            pressureToLoadFn(mapVal)
        } else Double.NaN
        val boostLoad = if (boostVal != null && boostVal.isFinite() && boostVal > 0.0) {
            pressureToLoadFn(boostVal)
        } else Double.NaN
        val axisStart = normalizedKfmiop?.xAxis?.takeIf { it.size >= 2 && it.last() > it.first() }?.firstOrNull()
        when {
            mapVal == null || !mapVal.isFinite() || mapVal <= 0.0 ->
                "Target MAP Sensor Max must be a positive pressure (mbar)."
            boostVal == null || !boostVal.isFinite() || boostVal <= 0.0 ->
                "Target Boost Pressure Max must be a positive pressure (mbar)."
            !mapLoad.isFinite() || mapLoad <= 0.0 ->
                "Target MAP Sensor Max ($mapVal mbar) is too low to produce positive engine load."
            !boostLoad.isFinite() || boostLoad <= 0.0 ->
                "Target Boost Pressure Max ($boostVal mbar) is too low to produce positive engine load."
            axisStart != null && boostLoad <= axisStart ->
                "Target Boost Pressure Max ($boostVal mbar) corresponds to ${String.format(java.util.Locale.ROOT, "%.1f", boostLoad)}% load, which must exceed the first load breakpoint (${String.format(java.util.Locale.ROOT, "%.1f", axisStart)}%)."
            else -> null
        }
    }

    val kfmiopResult = remember(
        normalizedKfmiop, desiredMaxMapPressure, desiredMaxBoostPressure, targetPressuresRefusal,
        isScalar, mdnormScale, pressureToLoadFn, loadToPressureFn
    ) {
        if (!isScalar && normalizedKfmiop != null && targetPressuresRefusal == null) {
            val maxMapPressureVal = desiredMaxMapPressure.parseDecimalOrNull()!!
            val maxBoostPressureVal = desiredMaxBoostPressure.parseDecimalOrNull()!!

            val maxMapSensorLoad = pressureToLoadFn(maxMapPressureVal)
            val maxBoostPressureLoad = pressureToLoadFn(maxBoostPressureVal)
            Kfmiop.calculateKfmiop(
                baseKfmiop = normalizedKfmiop,
                maxMapSensorLoad = maxMapSensorLoad,
                maxBoostPressureLoad = maxBoostPressureLoad,
                mdnormScale = mdnormScale,
                loadToPressureFn = loadToPressureFn
            )
        } else null
    }
    // Unscaled peak torque (at mdnormScale = 1.0) so we can suggest a recommended MDNORM whenever cells overflow
    val rawPeakTorquePct = remember(kfmiopResult, mdnormScale) {
        val z = kfmiopResult?.outputKfmiop?.zAxis ?: return@remember 0.0
        val scaledPeak = z.maxOfOrNull { row -> row.filter { it.isFinite() }.maxOrNull() ?: 0.0 } ?: 0.0
        if (mdnormScale > 0.0) scaledPeak / mdnormScale else scaledPeak
    }

    // Editable Y-axis (RPM breakpoints) for output KFMIOP
    var editedYAxis by remember(normalizedKfmiop, isScalar) {
        mutableStateOf(
            if (!isScalar && normalizedKfmiop != null && normalizedKfmiop.yAxis.isNotEmpty())
                arrayOf(normalizedKfmiop.yAxis.copyOf())
            else arrayOf(emptyArray<Double>())
        )
    }

    // Rescale output when Y-axis is edited
    val yAxisRescaleResult = remember(kfmiopResult, editedYAxis, isScalar) {
        if (isScalar) return@remember null
        val output = kfmiopResult?.outputKfmiop ?: return@remember null
        val hasYAxisEdit = editedYAxis.isNotEmpty() && editedYAxis[0].isNotEmpty()
        if (!hasYAxisEdit) return@remember null
        try {
            AxisRescaler.rescaleMap(output, newYAxis = editedYAxis[0])
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    val finalOutputKfmiop = yAxisRescaleResult?.rescaledMap ?: kfmiopResult?.outputKfmiop

    // Rescale outputBoost onto editedYAxis too so the Boost table and Boost Comparison chart
    // reflect edited RPM breakpoints (e.g. 7000 -> 9000 RPM) just like the Torque table.
    val finalOutputBoost = remember(kfmiopResult, editedYAxis, isScalar) {
        if (isScalar) return@remember null
        val boost = kfmiopResult?.outputBoost ?: return@remember null
        val hasYAxisEdit = editedYAxis.isNotEmpty() && editedYAxis[0].isNotEmpty()
        if (!hasYAxisEdit) return@remember boost
        try {
            AxisRescaler.rescaleMap(boost, newYAxis = editedYAxis[0]).rescaledMap
        } catch (_: IllegalArgumentException) {
            boost
        }
    }

    // Torque is stored as an integer, 99.998 % at most on 404E. A calculated
    // cell more than one 16-bit count above that means the target does not fit
    // the torque scale: refuse the write and name the cells; clamping them would
    // silently change the torque model (bug #15 follow-up). A cell at most one
    // count above is 100 % against a scale that ends one count short of it
    // (MAP sensor max = boost max): it is written as the maximum, and the
    // write section says so.
    val zEncoding = remember(kfmiopPair) {
        kfmiopPair?.first?.zAxis?.let { z ->
            runCatching { BinWriter.encodableRange(z) }.getOrNull()?.let { range ->
                TorqueEncoding(range.endInclusive, z.sizeBits)
            }
        }
    }
    val torqueRefusal: String? = remember(finalOutputKfmiop, zEncoding, mapLabel, isScalar) {
        val map = finalOutputKfmiop
        if (isScalar || map == null || zEncoding == null) null
        else torqueAboveMaximumRefusal(map, zEncoding, mapLabel)
    }
    val writableKfmiop = remember(finalOutputKfmiop, zEncoding, torqueRefusal, isScalar) {
        val map = finalOutputKfmiop
        if (isScalar || map == null || zEncoding == null || torqueRefusal != null) map
        else atEncodableMaximum(map, zEncoding.max)
    }
    val atMaximumNotice: String? = remember(finalOutputKfmiop, zEncoding, torqueRefusal, isScalar) {
        val map = finalOutputKfmiop
        if (isScalar || map == null || zEncoding == null || torqueRefusal != null) null
        else writtenAtMaximumNotice(map, zEncoding)
    }

    val binFile by BinFilePreferences.file.collectAsState()
    val openCar by CurrentProject.car.collectAsState()
    val hack5120 = caps.has5120Hack && openCar?.hack5120 == true
    val writeTarget = rememberWriteTarget()
    val binLoaded = binFile.exists() && binFile.isFile

    // After writing KFMIOP to disk, BinParser re-reads the written BIN while this screen is still
    // open. If RPM axis editing or quantization lowered maxTorque, re-running calculateKfmiop on
    // the already-written BIN would produce an unwritten second-pass rescaled map and overwrite
    // SharedAxisPreferences.kfmiopCalculatedMap — breaking the KFLMIOP <-> KFLMIRL inverse when
    // the user clicks "Use in KFLMIRL". Pin the shared hand-off to the exact map that was written
    // until the user edits a target pressure or axis again.
    var writtenCalculatedMap by remember(binFile.absolutePath, kfmiopPair?.first, profileVersion) {
        mutableStateOf<Map3d?>(null)
    }
    val publishedKfmiop: Map3d? = writtenCalculatedMap ?: writableKfmiop

    // Level-2 torque monitor companion audit (KFMIZUFIL vs rescaled KFMIOP) on platforms that support it
    val kfmizufilPair = remember(mapList, caps.hasKfmizufilAudit, isScalar) {
        if (caps.hasKfmizufilAudit && !isScalar) {
            Me7ProtectionMaps.resolve(mapList, Me7ProtectionMaps.Me7MapSpec.KFMIZUFIL, hack5120)
        } else null
    }
    val kfmizufilAudit = remember(publishedKfmiop, kfmizufilPair) {
        val iop = publishedKfmiop ?: return@remember null
        val (zuDef, zuMap) = kfmizufilPair ?: return@remember null
        val maxEnc = runCatching { BinWriter.encodableRange(zuDef.zAxis)?.endInclusive }.getOrNull() ?: 99.6
        Me7ProtectionMaps.checkKfmizufil(iop, zuMap, encodableMaxPct = maxEnc)
    }
    var showKfmizufilConfirm by remember { mutableStateOf(false) }
    var kfmizufilWriteStatus by remember { mutableStateOf<BinWriteStatus>(BinWriteStatus.Idle) }
    LaunchedEffect(kfmizufilWriteStatus) {
        if (kfmizufilWriteStatus == BinWriteStatus.Success) {
            delay(3000)
            kfmizufilWriteStatus = BinWriteStatus.Idle
        }
    }

    LaunchedEffect(publishedKfmiop) {
        SharedAxisPreferences.setKfmiopCalculatedMap(publishedKfmiop)
    }

    // Emit Y-axis edits for cross-screen sync
    LaunchedEffect(editedYAxis) {
        if (!isScalar && editedYAxis.isNotEmpty() && editedYAxis[0].isNotEmpty()) {
            SharedAxisPreferences.setKfmiopEditedYAxis(editedYAxis[0])
        }
    }

    // Emit output X-axis (load) for KFZW/KFZWOP sync
    LaunchedEffect(publishedKfmiop) {
        val xAxis = publishedKfmiop?.xAxis
        if (!isScalar && xAxis != null && xAxis.isNotEmpty()) {
            SharedAxisPreferences.setKfmiopEditedXAxis(xAxis)
        }
    }

    // Collect Y-axis edits from KFMIRL for sync
    val kfmirlSyncYAxis by SharedAxisPreferences.kfmirlEditedYAxis.collectAsState(initial = null)

    // Boost comparison chart data — peak boost per RPM (uses finalOutputBoost so edited RPMs appear)
    val boostChartData = remember(kfmiopResult, finalOutputBoost) {
        val result = kfmiopResult ?: return@remember Pair(emptyList<Pair<Double, Double>>(), emptyList<Pair<Double, Double>>())
        val inputBoost = result.inputBoost
        val outputBoost = finalOutputBoost ?: result.outputBoost

        val currentPeaks = inputBoost.yAxis.mapIndexedNotNull { i, rpm ->
            if (i < inputBoost.zAxis.size) {
                val peakBoost = inputBoost.zAxis[i].maxOrNull() ?: 0.0
                Pair(rpm, peakBoost)
            } else null
        }
        val targetPeaks = outputBoost.yAxis.mapIndexedNotNull { i, rpm ->
            if (i < outputBoost.zAxis.size) {
                val peakBoost = outputBoost.zAxis[i].maxOrNull() ?: 0.0
                Pair(rpm, peakBoost)
            } else null
        }
        Pair(currentPeaks, targetPeaks)
    }

    // Write prerequisites — scalar mode uses scalarOutputMap, 2D uses kfmiopResult
    val kfmiopMapConfigured = kfmiopPair != null
    val writeRefusal = scalarTargetRefusal ?: targetPressuresRefusal ?: mdnormTargetRefusal ?: torqueRefusal
    val canWrite = binLoaded && kfmiopMapConfigured && writeRefusal == null && (
        if (isScalar) scalarOutputMap != null
        else finalOutputKfmiop != null
    )

    var showWriteConfirmation by remember { mutableStateOf(false) }
    var writeStatus by remember { mutableStateOf<BinWriteStatus>(BinWriteStatus.Idle) }
    var selectedTab by remember { mutableStateOf(0) }

    // Success auto-hides; an error stays visible until the next write attempt
    // so the reason can actually be read (bug #15).
    LaunchedEffect(writeStatus) {
        if (writeStatus == BinWriteStatus.Success) {
            delay(3000)
            writeStatus = BinWriteStatus.Idle
        }
    }

    // Dialogs
    if (showMapPicker) {
        MapPickerDialog(
            title = "Select $mapLabel Map",
            tableDefinitions = tableDefinitions,
            initialValue = kfmiopPair?.first,
            onSelected = { KfmiopPreferences.setSelectedMap(it) },
            onDismiss = { showMapPicker = false },
            initialFilter = CalibrationTab.KFMIOP.label
        )
    }

    if (showWriteConfirmation) {
        val writeDialogTitle = writeTarget.writeQuestion(
            when {
                isScalar -> "Max Load Ceiling"
                mdnormChanged -> "$mapLabel + MDNORM"
                else -> mapLabel
            }
        )
        val writeDialogText = when {
            isScalar -> "Are you sure you want to write the max load ceiling to the binary?"
            mdnormChanged ->
                "Are you sure you want to write $mapLabel and update MDNORM from " +
                    "${"%.0f".format(java.util.Locale.ROOT, currentMdnormNm)} Nm to " +
                    "${"%.0f".format(java.util.Locale.ROOT, targetMdnormNm)} Nm atomically to the binary?"
            else -> "Are you sure you want to write $mapLabel to the binary?"
        }
        val outputMap = if (isScalar) scalarOutputMap else writableKfmiop
        val tableDef = kfmiopPair?.first
        // Restore the binary's stored axis convention (RPM on x for MED9)
        // before writing; scalar maps are never swapped.
        val writeMap = if (outputMap != null && !isScalar) {
            KfmiopAxisConvention.denormalize(outputMap, storedRpmOnX)
        } else outputMap
        val sharedAxisImpacts = remember(writeMap, tableDef, tableDefinitions) {
            if (writeMap != null && tableDef != null) {
                SharedAxisQuery.affectedTables(tableDefinitions, tableDef, writeMap, kfmiopPair?.second)
            } else emptyList()
        }
        // The batch Yes submits; the dialog's wording is derived from it.
        val confirmBatch: (() -> List<Pair<TableDefinition, Map3d>>)? =
            if (writeMap != null && tableDef != null) {
                {
                    val baseBatch = SharedAxisBatch.build(tableDef to writeMap, sharedAxisSiblingPairs(sharedAxisImpacts))
                    val checked = refuseUnreliableKpResample(baseBatch, listOf(tableDef))
                    if (mdnormChanged) {
                        checked + (mdnormPair!!.first to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(targetMdnormNm))))
                    } else checked
                }
            } else null
        val listedMapsResampled = remember(sharedAxisImpacts, writeMap, tableDef) {
            confirmResamplesListedMaps(sharedAxisImpacts, confirmBatch)
        }
        AlertDialog(
            onDismissRequest = { showWriteConfirmation = false },
            title = { Text(writeDialogTitle) },
            text = {
                SharedAxisConfirmationText(
                    baseText = writeDialogText,
                    impacts = sharedAxisImpacts,
                    listedMapsResampled = listedMapsResampled
                )
            },
            confirmButton = {
                TextButton(
                    modifier = Modifier.testTag("write-confirm-yes"),
                    onClick = {
                        showWriteConfirmation = false
                        if (confirmBatch != null && torqueRefusal == null) {
                            val writtenMap = writableKfmiop?.let { Map3d(it) }
                            writeStatus = binWriteStatusToDraft { draftBin ->
                                BinWriter.writeBatch(draftBin, confirmBatch())
                            }
                            if (writeStatus == BinWriteStatus.Success && !isScalar) {
                                writtenCalculatedMap = writtenMap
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

    if (showKfmizufilConfirm && kfmizufilPair != null && kfmizufilAudit != null) {
        val (zuDef, _) = kfmizufilPair
        AlertDialog(
            onDismissRequest = { showKfmizufilConfirm = false },
            title = { Text(writeTarget.writeQuestion(zuDef.tableName)) },
            text = {
                Text(
                    "Raise ${kfmizufilAudit.exceededCellCount} cell(s) in ${zuDef.tableName} above the rescaled KFMIOP " +
                        "(+2.0% safety margin) to prevent ME7 Level-2 torque intervention? Axes remain untouched."
                )
            },
            confirmButton = {
                TextButton(
                    modifier = Modifier.testTag("write-confirm-yes"),
                    onClick = {
                        showKfmizufilConfirm = false
                        kfmizufilWriteStatus = binWriteStatusToDraft { draftBin ->
                            BinWriter.write(draftBin, zuDef, kfmizufilAudit.proposedKfmizufil)
                        }
                    }
                ) { Text("Yes") }
            },
            dismissButton = {
                TextButton(onClick = { showKfmizufilConfirm = false }) { Text("No") }
            }
        )
    }

    // Main layout: Configure -> Compare -> Write
    Column(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Scalar mode: simplified UI for DS1 max load ceiling
        if (isScalar) {
            val scalarNote = workflow.kfmiopPlatformNote(isScalar = true)
            if (scalarNote != null) {
                Surface(
                    shape = MaterialTheme.shapes.small,
                    tonalElevation = 1.dp,
                    color = MaterialTheme.colorScheme.tertiaryContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        scalarNote,
                        modifier = Modifier.padding(12.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onTertiaryContainer
                    )
                }
            }
            ScalarConfigurationCard(
                currentValue = currentScalarValue,
                editedValue = editedScalarValue,
                onEditedValueChange = { editedScalarValue = it },
                mapLabel = mapLabel
            )

            // Spacer fills the comparison area
            Box(modifier = Modifier.weight(1f)) {
                Column(modifier = Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        "$mapLabel is a scalar on this ECU (DS1). " +
                            "Edit the max load ceiling above and write to binary.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        } else {
            // 2D mode: full pressure calculator (ME7 / non-DS1). Scroll settings + comparison together on laptop screens.
            SettingsAndComparison(
                modifier = Modifier.weight(1f),
                minComparisonHeight = 380.dp,
                settings = {
                    val gridNote = workflow.kfmiopPlatformNote(isScalar = false)
                    if (gridNote != null) {
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            tonalElevation = 1.dp,
                            color = MaterialTheme.colorScheme.tertiaryContainer,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                gridNote,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onTertiaryContainer
                            )
                        }
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        ConfigurationCard(
                            analyzedMaxMapPressure = kfmiopResult?.maxMapSensorPressure,
                            analyzedMaxBoostPressure = kfmiopResult?.maxBoostPressure,
                            desiredMaxMapPressure = desiredMaxMapPressure,
                            desiredMaxBoostPressure = desiredMaxBoostPressure,
                            onDesiredMaxMapPressureChange = {
                                writtenCalculatedMap = null
                                desiredMaxMapPressure = it
                                it.parseDecimalOrNull()?.takeIf { v -> v > 0.0 }?.let { v -> KfmiopPreferences.maxMapPressure = v }
                            },
                            onDesiredMaxBoostPressureChange = {
                                writtenCalculatedMap = null
                                desiredMaxBoostPressure = it
                                it.parseDecimalOrNull()?.takeIf { v -> v > 0.0 }?.let { v -> KfmiopPreferences.maxBoostPressure = v }
                            },
                            mapDefinitionName = kfmiopPair?.first?.tableName,
                            onSelectMap = { showMapPicker = true },
                            editedYAxis = editedYAxis,
                            onYAxisChanged = {
                                writtenCalculatedMap = null
                                editedYAxis = it
                            },
                            extrapolatedCount = yAxisRescaleResult?.extrapolatedCount ?: 0,
                            totalCells = yAxisRescaleResult?.totalCells ?: 0,
                            mapLabel = mapLabel,
                            syncYAxis = kfmirlSyncYAxis,
                            onApplySyncYAxis = { syncAxis ->
                                writtenCalculatedMap = null
                                editedYAxis = arrayOf(syncAxis)
                            },
                            hack5120 = hack5120
                        )
                        if (physics.supportsMdnormScaling) {
                            Surface(
                                shape = MaterialTheme.shapes.small,
                                tonalElevation = 1.dp,
                                modifier = Modifier.fillMaxWidth().testTag("kfmiop-mdnorm-card")
                            ) {
                                Column(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    if (mdnormPair != null && currentMdnormNm != null) {
                                        val maxMdnormNm = mdnormEncodableRange?.endInclusive ?: 2550.0
                                        val recommendedNm = Kfmiop.recommendMdnorm(
                                            currentMdnormNm = currentMdnormNm,
                                            rawPeakTorquePct = rawPeakTorquePct,
                                            maxEncodableNm = maxMdnormNm
                                        )
                                        val needsHigherMdnorm = zEncoding != null && rawPeakTorquePct > zEncoding.max + TORQUE_COUNT_PERCENT
                                        Row(
                                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(
                                                    "MDNORM Torque Normalization (${mdnormPair.first.tableName})",
                                                    style = MaterialTheme.typography.labelLarge
                                                )
                                                Text(
                                                    "Current BIN: ${"%.0f".format(java.util.Locale.ROOT, currentMdnormNm)} Nm" +
                                                        if (mdnormChanged) {
                                                            " → Target: ${"%.0f".format(java.util.Locale.ROOT, targetMdnormNm)} Nm " +
                                                                "(KFMIOP Z × ${"%.3f".format(java.util.Locale.ROOT, mdnormScale)}, written atomically)"
                                                        } else {
                                                            " · Unchanged (scale 1.000)"
                                                        },
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    modifier = Modifier.testTag("kfmiop-mdnorm-status")
                                                )
                                            }
                                            OutlinedTextField(
                                                value = targetMdnormText,
                                                onValueChange = {
                                                    writtenCalculatedMap = null
                                                    targetMdnormText = it
                                                },
                                                label = { Text("Target MDNORM (Nm)") },
                                                singleLine = true,
                                                modifier = Modifier.width(175.dp).testTag("kfmiop-target-mdnorm")
                                            )
                                            if (needsHigherMdnorm && recommendedNm > currentMdnormNm + 0.5) {
                                                Button(
                                                    onClick = {
                                                        writtenCalculatedMap = null
                                                        targetMdnormText = recommendedNm.toLong().toString()
                                                    },
                                                    modifier = Modifier.testTag("kfmiop-mdnorm-autofit")
                                                ) {
                                                    Text("Auto-fit (${recommendedNm.toLong()} Nm)")
                                                }
                                            }
                                        }
                                    }
                                    Row(
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Text(
                                            "Pressure model:",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                        FilterChip(
                                            selected = !useMed17PlsolModel,
                                            onClick = { writtenCalculatedMap = null; useMed17PlsolModel = false },
                                            label = { Text("Standard (KFURL 0.106)") },
                                            modifier = Modifier.testTag("kfmiop-model-standard")
                                        )
                                        FilterChip(
                                            selected = useMed17PlsolModel,
                                            onClick = { writtenCalculatedMap = null; useMed17PlsolModel = true },
                                            label = {
                                                Text(
                                                    "MED17 PLSOL (fupsrls=%.4f, pbrints=%.0f)".format(
                                                        java.util.Locale.ROOT, med17Fupsrls, med17Pbrints
                                                    )
                                                )
                                            },
                                            modifier = Modifier.testTag("kfmiop-med17-plsol-toggle")
                                        )
                                        FilterChip(
                                            selected = showChartGuide,
                                            onClick = { showChartGuide = !showChartGuide },
                                            label = { Text(if (showChartGuide) "Hide Chart Guide" else "Chart Guide") },
                                            modifier = Modifier.testTag("kfmiop-chart-guide-toggle")
                                        )
                                    }
                                    loggedEnvelope?.let { env ->
                                        val ceilingNote = buildString {
                                            if (env.exceedsCurrentLoadCeiling) append(" · EXCEEDS BIN LOAD CEILING")
                                            if (env.exceedsCurrentRpmCeiling) append(" · EXCEEDS BIN RPM CEILING")
                                        }
                                        Row(
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text(
                                                String.format(
                                                    java.util.Locale.ROOT,
                                                    "Logged WOT (%d pts): peak %.1f%% load · %.0f mbar abs · %.0f RPM%s",
                                                    env.wotSampleCount, env.peakLoadPercent, env.peakBoostMbarAbs, env.peakRpm, ceilingNote
                                                ),
                                                style = MaterialTheme.typography.bodySmall,
                                                color = if (env.exceedsCurrentLoadCeiling || env.exceedsCurrentRpmCeiling) {
                                                    MaterialTheme.colorScheme.error
                                                } else MaterialTheme.colorScheme.primary,
                                                modifier = Modifier.weight(1f).testTag("kfmiop-log-envelope-summary")
                                            )
                                            if (env.meanFupsrls != null) {
                                                OutlinedButton(
                                                    onClick = {
                                                        writtenCalculatedMap = null
                                                        med17Fupsrls = env.meanFupsrls
                                                        PlsolPreferences.kfurl = env.meanFupsrls
                                                        env.meanPbrintsMbar?.let {
                                                            med17Pbrints = it
                                                            PlsolPreferences.pbrints = it
                                                        }
                                                        useMed17PlsolModel = true
                                                    },
                                                    modifier = Modifier.testTag("kfmiop-apply-log-plsol")
                                                ) {
                                                    Text("Use Log fupsrls (%.4f)".format(java.util.Locale.ROOT, env.meanFupsrls))
                                                }
                                            }
                                            if (env.exceedsCurrentLoadCeiling && env.peakBoostMbarAbs > 1500.0) {
                                                val suggestedBoostMbar = (ceil((env.peakBoostMbarAbs * 1.05) / 100.0) * 100.0).toInt()
                                                OutlinedButton(
                                                    onClick = {
                                                        writtenCalculatedMap = null
                                                        desiredMaxBoostPressure = suggestedBoostMbar.toString()
                                                        KfmiopPreferences.maxBoostPressure = suggestedBoostMbar.toDouble()
                                                    },
                                                    modifier = Modifier.testTag("kfmiop-fit-log-boost")
                                                ) {
                                                    Text("Fit Boost ($suggestedBoostMbar mbar)")
                                                }
                                            }
                                        }
                                    }
                                    AnimatedVisibility(visible = showChartGuide) {
                                        Text(
                                            "How to read these tabs: Torque shows % of MDNORM vs Load% × RPM — keep peak cells ≤99.99% (raise MDNORM if higher targets clip at 16-bit max). " +
                                                "Boost & Boost Comparison convert each torque cell to equivalent boost pressure (switch PSI / mbar abs) so you can verify your target boost envelope matches your MAP sensor and logs before syncing to KFLMIRL.",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.testTag("kfmiop-chart-guide-body")
                                        )
                                    }
                                }
                            }
                        }
                        if (kfmizufilAudit != null && kfmizufilPair != null && (kfmizufilAudit.exceededCellCount > 0 || kfmizufilWriteStatus != BinWriteStatus.Idle)) {
                            Surface(
                                color = if (kfmizufilAudit.exceededCellCount > 0)
                                    MaterialTheme.colorScheme.errorContainer
                                else MaterialTheme.colorScheme.surfaceVariant,
                                shape = MaterialTheme.shapes.small,
                                modifier = Modifier.fillMaxWidth().testTag("kfmiop-kfmizufil-warning")
                            ) {
                                Row(
                                    modifier = Modifier.padding(12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                                ) {
                                    if (kfmizufilAudit.exceededCellCount > 0) {
                                        Icon(
                                            imageVector = Icons.Default.Warning,
                                            contentDescription = "KFMIZUFIL warning",
                                            tint = MaterialTheme.colorScheme.onErrorContainer,
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Text(
                                            text = kfmizufilAudit.warning ?: "KFMIZUFIL covers all rescaled KFMIOP cells.",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = if (kfmizufilAudit.exceededCellCount > 0)
                                                MaterialTheme.colorScheme.onErrorContainer
                                            else MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                        WriteStatusLine(
                                            status = kfmizufilWriteStatus,
                                            modifier = Modifier.testTag("kfmiop-kfmizufil-status")
                                        )
                                    }
                                    if (kfmizufilAudit.exceededCellCount > 0) {
                                        Button(
                                            onClick = { showKfmizufilConfirm = true },
                                            enabled = binLoaded && writeTarget.isWritable,
                                            modifier = Modifier.testTag("kfmiop-sync-kfmizufil")
                                        ) {
                                            Text("Sync & Write KFMIZUFIL")
                                        }
                                    }
                                }
                            }
                        }
                    }
                },
                comparison = {
                    ComparisonArea(
                        modifier = Modifier.fillMaxSize(),
                        selectedTab = selectedTab,
                        onTabSelected = { selectedTab = it },
                        inputKfmiop = normalizedKfmiop,
                        kfmiopResult = kfmiopResult,
                        finalOutputKfmiop = finalOutputKfmiop,
                        finalOutputBoost = finalOutputBoost,
                        currentPeakBoost = boostChartData.first,
                        targetPeakBoost = boostChartData.second
                    )
                }
            )
        }

        WriteToBinarySection(
            binLoaded = binLoaded,
            binFileName = if (binLoaded) binFile.name else null,
            kfmiopMapConfigured = kfmiopMapConfigured,
            kfmiopMapName = kfmiopPair?.first?.tableName,
            canWrite = canWrite,
            writeTarget = writeTarget,
            writeStatus = if (writeRefusal != null) BinWriteStatus.Error(writeRefusal) else writeStatus,
            refused = writeRefusal != null,
            atMaximumNotice = atMaximumNotice,
            onWriteClick = { showWriteConfirmation = true },
            mapLabel = mapLabel,
            isScalar = isScalar
        )
    }
}

/** One count of a 16-bit torque cell, in percent: the most a cell may exceed the maximum and still be written. */
private const val TORQUE_COUNT_PERCENT = 100.0 / 65536

/** What the torque cells can hold: up to [max] percent, in [bits]-bit counts. */
private class TorqueEncoding(val max: Double, val bits: Int)

/** [map] with every cell above [max] lowered to it; only for maps that are not refused. */
private fun atEncodableMaximum(map: Map3d, max: Double): Map3d =
    Map3d(map.xAxis, map.yAxis, Array(map.zAxis.size) { r -> Array(map.zAxis[r].size) { c -> minOf(map.zAxis[r][c], max) } })

/** The write section's line about the cells [atEncodableMaximum] lowers; null when there are none. */
private fun writtenAtMaximumNotice(map: Map3d, encoding: TorqueEncoding): String? {
    val above = map.zAxis.flatMap { row -> row.filter { it > encoding.max + 1e-9 } }
    if (above.isEmpty()) return null
    val shown = above.map { valueAboveMaximumText(it, encoding.max) }
    val value = if (shown.distinct().size == 1) "${shown.first()} %"
    else "up to ${valueAboveMaximumText(above.max(), encoding.max)} %"
    val cells = if (above.size == 1) "cell" else "cells"
    return "${above.size} $cells at $value written as ${"%.3f".format(java.util.Locale.ROOT, encoding.max)} %, " +
        "the ${encoding.bits}-bit maximum"
}

/**
 * Why a calculated KFMIOP cannot be written, naming every torque cell above the
 * encodable maximum, or null when none is more than [TORQUE_COUNT_PERCENT] above it. [map]
 * is in the normalised convention (RPM on y, load on x).
 */
private fun torqueAboveMaximumRefusal(map: Map3d, encoding: TorqueEncoding, mapLabel: String): String? {
    val max = encoding.max
    // "None above" rather than "all within": the NaN cells of an all-zero map are neither.
    if (map.zAxis.none { row -> row.any { it > max + TORQUE_COUNT_PERCENT + 1e-9 } }) return null
    val cells = map.zAxis.indices.flatMap { r ->
        map.zAxis[r].indices.filter { map.zAxis[r][it] > max + 1e-9 }.map { c ->
            val rpm = map.yAxis[r]
            val rpmText = if (rpm % 1.0 == 0.0) rpm.toLong().toString() else "%.2f".format(java.util.Locale.ROOT, rpm)
            "($rpmText rpm, ${"%.1f".format(java.util.Locale.ROOT, map.xAxis[c])} % load) = " +
                "${valueAboveMaximumText(map.zAxis[r][c], max)} %"
        }
    }
    return "Calculated $mapLabel torque exceeds the maximum encodable ${"%.3f".format(java.util.Locale.ROOT, max)} % " +
        "in ${cells.size} cell(s). $mapLabel torque is normalised to MDNORM, which sets the " +
        "torque scale: check MDNORM or reduce the target boost. Cells: ${cells.joinToString("; ")}"
}

@Composable
private fun ScalarConfigurationCard(
    currentValue: Double,
    editedValue: String,
    onEditedValueChange: (String) -> Unit,
    mapLabel: String = "KFMIOP"
) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        tonalElevation = 2.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text(
                text = "$mapLabel — Max Load Ceiling",
                style = MaterialTheme.typography.titleMedium
            )
            Text(
                text = "DS1 uses a single scalar value as the maximum load ceiling. " +
                    "Adjust the target value to raise/lower the ceiling.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 12.dp)
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Current Value", style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    ParameterField(
                        value = String.format(java.util.Locale.ROOT, "%.2f", currentValue),
                        onValueChange = {},
                        label = "%",
                        tooltip = "Current max load ceiling from the BIN (read-only).",
                        readOnly = true,
                        textStyle = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.width(180.dp)
                    )
                }

                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                    contentDescription = "transforms to",
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(24.dp)
                )

                Column(modifier = Modifier.weight(1f)) {
                    Text("Target Value", style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary)
                    ParameterField(
                        value = editedValue,
                        onValueChange = onEditedValueChange,
                        label = "%",
                        tooltip = "Target max load ceiling. DS1 OTS is typically ~400%. " +
                            "High-power builds may need 450-470%.",
                        readOnly = false,
                        textStyle = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.width(180.dp)
                    )
                }
            }

            HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))

            // Boost → load ceiling helper (delegates to EcuPhysicsModel)
            var boostPressureInput by remember { mutableStateOf("") }
            val helperPhysics = EcuModules.forPlatform(EcuPlatformPreference.platform).physics
            val suggestedLoad = remember(boostPressureInput, helperPhysics) {
                val pressure = boostPressureInput.parseDecimalOrNull()
                if (pressure != null && pressure.isFinite() && pressure > 0.0) {
                    val params = EcuPhysicsModel.LoadPressureParams(
                        baroMbar = 1013.0,
                        intakeTempC = 20.0,
                        coolantTempC = 90.0,
                        kfurl = 0.106,
                        fupsrls = data.preferences.plsol.PlsolPreferences.kfurl.takeIf { it > 0.0 } ?: 0.106,
                        pbrintsMbar = data.preferences.plsol.PlsolPreferences.pbrints,
                        useNativeMed17Model = helperPhysics.usesAdaptiveVeModel
                    )
                    helperPhysics.pressureToLoad(pressure, params).takeIf { it.isFinite() && it > 0.0 }
                } else null
            }

            Text(
                text = "Boost \u2192 Load Helper",
                style = MaterialTheme.typography.labelLarge,
                modifier = Modifier.padding(bottom = 4.dp)
            )
            Text(
                text = if (helperPhysics.usesAdaptiveVeModel)
                    "Enter desired manifold pressure to calculate the load ceiling using MED17 psrs_w (rlsol = (psrs − pbrints_w) × fupsrls_w)."
                else
                    "Enter desired manifold pressure to calculate the corresponding load ceiling.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 8.dp)
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                ParameterField(
                    value = boostPressureInput,
                    onValueChange = { boostPressureInput = it },
                    label = "Boost (mbar abs)",
                    tooltip = "Target manifold absolute pressure in mbar (e.g. 3500 for ~2.5 bar boost).",
                    readOnly = false,
                    textStyle = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.width(180.dp)
                )

                if (suggestedLoad != null) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                        contentDescription = "yields",
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(24.dp)
                    )
                    Text(
                        text = "\u2248 ${String.format(java.util.Locale.ROOT, "%.1f", suggestedLoad)}%",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                    TextButton(onClick = {
                        onEditedValueChange(String.format(java.util.Locale.ROOT, "%.2f", suggestedLoad))
                    }) {
                        Text("Apply")
                    }
                }
            }
        }
    }
}

/**
 * An analyzed pressure to the nearest mbar: a map written for 5200 mbar reads back 5199.886 off its
 * counts. Blank when there is none, as for an all-zero map, where it is 0 / 0.
 */
private fun analyzedPressureText(mbar: Double?): String =
    mbar?.takeIf { it.isFinite() }?.roundToInt()?.toString() ?: ""

@Composable
private fun ConfigurationCard(
    analyzedMaxMapPressure: Double?,
    analyzedMaxBoostPressure: Double?,
    desiredMaxMapPressure: String,
    desiredMaxBoostPressure: String,
    onDesiredMaxMapPressureChange: (String) -> Unit,
    onDesiredMaxBoostPressureChange: (String) -> Unit,
    mapDefinitionName: String?,
    onSelectMap: () -> Unit,
    editedYAxis: Array<Array<Double>> = arrayOf(emptyArray()),
    onYAxisChanged: (Array<Array<Double>>) -> Unit = {},
    extrapolatedCount: Int = 0,
    totalCells: Int = 0,
    mapLabel: String = "KFMIOP",
    syncYAxis: Array<Double>? = null,
    onApplySyncYAxis: (Array<Double>) -> Unit = {},
    hack5120: Boolean = false
) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        tonalElevation = 2.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = "$mapLabel Calculator",
                    style = MaterialTheme.typography.titleMedium
                )
                if (hack5120) {
                    Surface(
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        shape = MaterialTheme.shapes.extraSmall,
                        modifier = Modifier.testTag("kfmiop-5120-badge")
                    ) {
                        Text(
                            text = "5120 Mode (2× pressure)",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                        )
                    }
                }
            }
            Text(
                text = "Rescale optimal torque table for upgraded MAP sensor",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 6.dp)
            )
            if (EcuModules.forPlatform(EcuPlatformPreference.platform).workflow.capabilities.hasKfmizufilAudit) {
                Text(
                    text = "ME7 torque-model note: After rescaling KFMIOP, verify companion tables KFMIZUFIL / KFMIZUOF (Level-2 torque monitor), KFMDS, and MDNORM so high-load torque does not trip torque intervention.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.tertiary,
                    modifier = Modifier.padding(bottom = 10.dp).testTag("kfmiop-me7-companion-note")
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                PressureColumn(
                    title = "Current (Analyzed)",
                    titleColor = MaterialTheme.colorScheme.onSurfaceVariant,
                    mapPressure = analyzedPressureText(analyzedMaxMapPressure),
                    boostPressure = analyzedPressureText(analyzedMaxBoostPressure),
                    editable = false,
                    onMapPressureChange = {},
                    onBoostPressureChange = {},
                    modifier = Modifier.weight(1f),
                    testTagPrefix = "kfmiop-current"
                )

                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                    contentDescription = "transforms to",
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(24.dp)
                )

                PressureColumn(
                    title = "Target (Desired)",
                    titleColor = MaterialTheme.colorScheme.primary,
                    mapPressure = desiredMaxMapPressure,
                    boostPressure = desiredMaxBoostPressure,
                    editable = true,
                    onMapPressureChange = onDesiredMaxMapPressureChange,
                    onBoostPressureChange = onDesiredMaxBoostPressureChange,
                    modifier = Modifier.weight(1f),
                    testTagPrefix = "kfmiop-target"
                )
            }

            HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text(
                    text = "Map Definition:",
                    style = MaterialTheme.typography.bodyMedium
                )
                Text(
                    text = mapDefinitionName ?: "No Definition Selected",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f)
                )
                OutlinedButton(onClick = onSelectMap) {
                    Text("Select Map")
                }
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
                        text = "$mapLabel RPM Axis (Editable)",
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
                    testTagPrefix = "kfmiop-output-y"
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

            // Sync banner from KFMIRL
            if (syncYAxis != null && syncYAxis.isNotEmpty() &&
                editedYAxis.isNotEmpty() && editedYAxis[0].isNotEmpty() &&
                !syncYAxis.contentEquals(editedYAxis[0])) {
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
                        Text(
                            text = "KFMIRL RPM axis was edited.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onTertiaryContainer,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = { onApplySyncYAxis(syncYAxis) }) {
                            Text("Apply to $mapLabel")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PressureColumn(
    title: String,
    titleColor: androidx.compose.ui.graphics.Color,
    mapPressure: String,
    boostPressure: String,
    editable: Boolean,
    onMapPressureChange: (String) -> Unit,
    onBoostPressureChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    testTagPrefix: String? = null
) {
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelMedium,
            color = titleColor
        )
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text("MAP Sensor Max:", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
            ParameterField(
                value = mapPressure,
                onValueChange = onMapPressureChange,
                label = "mbar",
                tooltip = "Maximum pressure the MAP sensor can measure (mbar absolute). Sets the upper axis limit for the KFMIOP table. A 4-bar sensor = 4000 mbar, 3.5-bar = 3500 mbar.",
                readOnly = !editable,
                textStyle = MaterialTheme.typography.bodySmall,
                modifier = Modifier.width(130.dp)
                    .let { m -> testTagPrefix?.let { m.testTag("$it-map-pressure") } ?: m }
            )
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text("Boost Pressure Max:", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
            ParameterField(
                value = boostPressure,
                onValueChange = onBoostPressureChange,
                label = "mbar",
                tooltip = "Maximum boost pressure target (mbar absolute). Sets the top of the KFMIOP suggested correction range. Should be ≤ MAP sensor max and within turbo limits.",
                readOnly = !editable,
                textStyle = MaterialTheme.typography.bodySmall,
                modifier = Modifier.width(130.dp)
                    .let { m -> testTagPrefix?.let { m.testTag("$it-boost-pressure") } ?: m }
            )
        }
    }
}

@Composable
private fun ComparisonArea(
    modifier: Modifier = Modifier,
    selectedTab: Int,
    onTabSelected: (Int) -> Unit,
    inputKfmiop: Map3d?,
    kfmiopResult: Kfmiop?,
    finalOutputKfmiop: Map3d?,
    finalOutputBoost: Map3d?,
    currentPeakBoost: List<Pair<Double, Double>>,
    targetPeakBoost: List<Pair<Double, Double>>
) {
    var boostUnit by remember { mutableStateOf(BoostUnit.PSI) }

    Column(modifier = modifier) {
        PrimaryTabRow(selectedTabIndex = selectedTab) {
            Tab(
                selected = selectedTab == 0,
                onClick = { onTabSelected(0) },
                text = { Text("Torque") }
            )
            Tab(
                selected = selectedTab == 1,
                onClick = { onTabSelected(1) },
                text = { Text("Boost") }
            )
            Tab(
                selected = selectedTab == 2,
                onClick = { onTabSelected(2) },
                text = { Text("Boost Comparison") }
            )
        }

        when (selectedTab) {
            0 -> {
                if (finalOutputKfmiop != null) {
                    OutputAxisBanner(outputKfmiop = finalOutputKfmiop)
                }
                SideBySideTables(
                    inputLabel = "KFMIOP (Current)",
                    inputMap = inputKfmiop,
                    outputLabel = "KFMIOP (Rescaled)",
                    outputMap = finalOutputKfmiop,
                    modifier = Modifier.fillMaxWidth().weight(1f)
                )
            }
            1 -> {
                BoostUnitToggle(boostUnit) { boostUnit = it }
                SideBySideTables(
                    inputLabel = "Boost (Current) — ${boostUnit.label}",
                    inputMap = kfmiopResult?.inputBoost?.let { boostUnit.convertMap(it) },
                    outputLabel = "Boost (Rescaled) — ${boostUnit.label}",
                    outputMap = (finalOutputBoost ?: kfmiopResult?.outputBoost)?.let { boostUnit.convertMap(it) },
                    modifier = Modifier.fillMaxWidth().weight(1f)
                )
            }
            2 -> {
                BoostUnitToggle(boostUnit) { boostUnit = it }
                BoostComparisonChart(
                    currentPeakBoost = boostUnit.convertPoints(currentPeakBoost),
                    targetPeakBoost = boostUnit.convertPoints(targetPeakBoost),
                    yAxisLabel = boostUnit.label,
                    modifier = Modifier.fillMaxWidth().weight(1f).padding(8.dp)
                )
            }
        }
    }
}

@Composable
private fun OutputAxisBanner(outputKfmiop: Map3d) {
    Surface(
        shape = MaterialTheme.shapes.small,
        tonalElevation = 1.dp,
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = "Rescaled Load Axis",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary
                )
                Text(
                    text = "(shared with KFZWOP, KFZW)",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(Modifier.height(4.dp))
            val xAxisData = remember(outputKfmiop) {
                arrayOf(outputKfmiop.xAxis.copyOf())
            }
            MapAxis(
                data = xAxisData,
                editable = false,
                testTagPrefix = "kfmiop-shared-x"
            )
        }
    }
}

@Composable
private fun SideBySideTables(
    inputLabel: String,
    inputMap: Map3d?,
    outputLabel: String,
    outputMap: Map3d?,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Input (current)
        Column(modifier = Modifier.weight(1f).fillMaxHeight()) {
            Text(
                text = inputLabel,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(vertical = 4.dp)
            )
            if (inputMap != null) {
                Box(modifier = Modifier.fillMaxSize()) {
                    MapTable(
                        map = inputMap,
                        editable = false,
                        testTagPrefix = "kfmiop-input"
                    )
                }
            } else {
                Text("No map loaded", style = MaterialTheme.typography.bodyMedium)
            }
        }

        // Output (rescaled)
        Column(modifier = Modifier.weight(1f).fillMaxHeight()) {
            Text(
                text = outputLabel,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(vertical = 4.dp)
            )
            if (outputMap != null) {
                Box(modifier = Modifier.fillMaxSize()) {
                    MapTable(
                        map = outputMap,
                        editable = false,
                        testTagPrefix = "kfmiop-output"
                    )
                }
            } else {
                Text("No data", style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

@Composable
private fun BoostUnitToggle(selected: BoostUnit, onSelected: (BoostUnit) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.End,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text("Unit:", style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(end = 8.dp))
        SingleChoiceSegmentedButtonRow {
            BoostUnit.entries.forEachIndexed { index, unit ->
                SegmentedButton(
                    selected = selected == unit,
                    onClick = { onSelected(unit) },
                    shape = SegmentedButtonDefaults.itemShape(index = index, count = BoostUnit.entries.size)
                ) {
                    Text(unit.label, style = MaterialTheme.typography.labelSmall)
                }
            }
        }
    }
}

@Composable
private fun BoostComparisonChart(
    currentPeakBoost: List<Pair<Double, Double>>,
    targetPeakBoost: List<Pair<Double, Double>>,
    yAxisLabel: String = "PSI",
    modifier: Modifier = Modifier
) {
    Box(modifier = modifier) {
        LineChart(
            series = listOf(
                ChartSeries(
                    name = "Current Peak Boost",
                    points = currentPeakBoost,
                    color = Primary
                ),
                ChartSeries(
                    name = "Target Peak Boost",
                    points = targetPeakBoost,
                    color = ChartRed
                )
            ),
            title = "Peak Boost Comparison",
            xAxisLabel = "RPM",
            yAxisLabel = yAxisLabel
        )
    }
}

@Composable
private fun WriteToBinarySection(
    binLoaded: Boolean,
    binFileName: String?,
    kfmiopMapConfigured: Boolean,
    kfmiopMapName: String?,
    canWrite: Boolean,
    writeTarget: WriteTarget,
    writeStatus: BinWriteStatus,
    refused: Boolean,
    atMaximumNotice: String?,
    onWriteClick: () -> Unit,
    mapLabel: String = "KFMIOP",
    isScalar: Boolean = false
) {
    val writeButtonText = writeTarget.writeLabel(if (isScalar) "Max Load Ceiling" else mapLabel)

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
                label = "$mapLabel map",
                detail = if (kfmiopMapConfigured) kfmiopMapName!! else "Not configured",
                met = kfmiopMapConfigured
            )

            Spacer(modifier = Modifier.height(12.dp))

            Row(verticalAlignment = Alignment.CenterVertically) {
                Button(
                    onClick = onWriteClick,
                    enabled = canWrite && writeTarget.isWritable,
                    modifier = Modifier.testTag("kfmiop-write-button")
                ) {
                    Text(writeButtonText)
                }

                Spacer(modifier = Modifier.width(12.dp))

                BoundedWriteStatusLine(
                    status = writeStatus,
                    modifier = Modifier.testTag("kfmiop-write-status")
                )
            }

            WriteTargetNote(writeTarget)

            if (atMaximumNotice != null) {
                Text(
                    text = atMaximumNotice,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp)
                )
            }

            if (!canWrite && !refused) {
                val message = when {
                    !binLoaded && !kfmiopMapConfigured -> "Load a BIN file and select the $mapLabel map definition."
                    !binLoaded -> "Load a BIN file to write."
                    else -> "Select the $mapLabel map definition above."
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
