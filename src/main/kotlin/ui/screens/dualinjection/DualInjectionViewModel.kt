package ui.screens.dualinjection

import data.contract.Med17LogFileContract
import data.parser.xdf.TableDefinition
import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.model.injector.InjectorScalingSolver
import domain.model.injector.InjectorSpec
import domain.model.injector.KrkteScalingResult
import domain.model.injector.TvubResult
import domain.model.krkte.KrkteCalculator
import domain.model.pfi.*
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.port.DualInjectionSettings
import domain.session.CarSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import ui.components.parseDecimalOrNull
import ui.components.writeQuestion
import java.io.Closeable
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

enum class PfiShareSource { MANUAL, DEFAULT_CURVE, LOGGED_CURVE, LOGGED_SURFACE }
enum class ReverseCalcMode { LOG_DRIVEN, ANALYTICAL }
enum class Ds1KrkateSlotScope { ALL_GASOLINE, ALL_ETHANOL, ALL_SWITCH_AND_NATIVE }

private const val STD_BARO_BAR = 1.01325

/** Prepared confirmation dialog payloads for Dual Injection writes across all 3 tabs. */
sealed interface DualInjectionPendingWrite {
    val title: String
    val message: String

    data class PortKrkte(
        override val title: String,
        override val message: String,
        val definition: TableDefinition,
        val newValue: Double
    ) : DualInjectionPendingWrite

    data class PortTvub(
        override val title: String,
        override val message: String,
        val definition: TableDefinition,
        val resampledMap: Map3d
    ) : DualInjectionPendingWrite

    data class PortDs1Batch(
        override val title: String,
        override val message: String,
        val writes: List<Pair<TableDefinition, Map3d>>
    ) : DualInjectionPendingWrite

    data class DirectKrkte(
        override val title: String,
        override val message: String,
        val definition: TableDefinition,
        val newValue: Double
    ) : DualInjectionPendingWrite

    data class DirectDs1Batch(
        override val title: String,
        override val message: String,
        val writes: List<Pair<TableDefinition, Map3d>>
    ) : DualInjectionPendingWrite

    data class SplitShareBatch(
        override val title: String,
        override val message: String,
        val writes: List<Pair<TableDefinition, Map3d>>
    ) : DualInjectionPendingWrite
}

data class PortInjectorTabState(
    val oldFlowRate: String = "145.0",
    val oldPressure: String = "4.0",
    val oldDeadTime: String = "",
    val newFlowRate: String = "",
    val newPressure: String = "4.0",
    val newDeadTime: String = "",
    val newTvubPairs: String = "",
    val scalingResult: KrkteScalingResult? = null,
    val tvubResult: TvubResult? = null,
    val errorMessage: String? = null,
    val pfiMap: Pair<TableDefinition, Map3d>? = null,
    val tvubPfiMap: Pair<TableDefinition, Map3d>? = null,
    val currentKrktePfi: Double? = null,
    val ds1Slots: KrkteCalculator.Ds1KrkteSlots = KrkteCalculator.Ds1KrkteSlots(emptyList(), emptyList()),
    val ds1Scope: Ds1KrkateSlotScope = Ds1KrkateSlotScope.ALL_SWITCH_AND_NATIVE,
    val writeOutcome: BinWriteOutcome? = null,
    val ds1WriteOutcome: BinWriteOutcome? = null,
    val tvubWriteOutcome: BinWriteOutcome? = null
) {
    val pfiMapConfigured: Boolean get() = pfiMap != null
    val ds1TargetCount: Int
        get() = when (ds1Scope) {
            Ds1KrkateSlotScope.ALL_GASOLINE -> ds1Slots.gasolineSlots.size
            Ds1KrkateSlotScope.ALL_ETHANOL -> ds1Slots.ethanolSlots.size
            Ds1KrkateSlotScope.ALL_SWITCH_AND_NATIVE -> ds1Slots.totalCount + if (pfiMap != null) 1 else 0
        }
}

data class DirectInjectorTabState(
    val oldFlowRate: String = "1077.0",
    val oldPressure: String = "240.0",
    val newFlowRate: String = "",
    val newPressure: String = "240.0",
    val scalingResult: KrkteScalingResult? = null,
    val errorMessage: String? = null,
    val gdiMap: Pair<TableDefinition, Map3d>? = null,
    val currentKrkteGdi: Double? = null,
    val ds1Slots: KrkteCalculator.Ds1KrkteSlots = KrkteCalculator.Ds1KrkteSlots(emptyList(), emptyList()),
    val ds1Scope: Ds1KrkateSlotScope = Ds1KrkateSlotScope.ALL_SWITCH_AND_NATIVE,
    val writeOutcome: BinWriteOutcome? = null,
    val ds1WriteOutcome: BinWriteOutcome? = null
) {
    val gdiMapConfigured: Boolean get() = gdiMap != null
    val ds1TargetCount: Int
        get() = when (ds1Scope) {
            Ds1KrkateSlotScope.ALL_GASOLINE -> ds1Slots.gasolineSlots.size
            Ds1KrkateSlotScope.ALL_ETHANOL -> ds1Slots.ethanolSlots.size
            Ds1KrkateSlotScope.ALL_SWITCH_AND_NATIVE -> ds1Slots.totalCount + if (gdiMap != null) 1 else 0
        }
}

data class SplitCalculatorTabState(
    val portKrkte: String = "",
    val diKrkte: String = "",
    val targetLoad: String = "150.0",
    val targetRpm: String = "5000.0",
    val pfiShareSource: PfiShareSource = PfiShareSource.DEFAULT_CURVE,
    val manualPfiShare: String = "30.0",
    val pressureAlreadyCompensated: Boolean = false,
    val referencePfiPressure: String = "4.0",
    val operatingPfiRailPressure: String = "4.0",
    val operatingManifoldPressure: String = "0.0",
    val referenceGdiPressure: String = "240.0",
    val operatingGdiPressure: String = "240.0",
    val useAbsolutePfiPressures: Boolean = false,
    val targetLambdaText: String = "1.0",
    val portDeadTimeText: String = "0.0",
    val diWindowCrankDegText: String = "",
    val useExtendedLoadBins: Boolean = false,
    val pfiResult: PfiShareResult = PfiShareCalculator.calculateRpmDependentShare(),
    val pfi2dResult: PfiShare2dResult? = null,
    val hasLogDiTime: Boolean = false,
    val railDiagnostics: FuelRailDiagnosticResult? = null,
    val show2dView: Boolean = false,
    val errorMessage: String? = null,
    val logStatus: String? = null,
    val showProgress: Boolean = false,
    val binKrkateContext: BinKrkateContext? = null,
    val pfiSplitCatalog: PfiShareCalculator.Ds1PfiShareCatalog = PfiShareCalculator.Ds1PfiShareCatalog(
        nativeWarm = null,
        warmGasoline = emptyList(),
        warmEthanol = emptyList(),
        avgTempGasoline = emptyList(),
        avgTempEthanol = emptyList()
    ),
    val pfiSplitWarmMap: Pair<TableDefinition, Map3d>? = null,
    val pfiWriteScope: PfiShareCalculator.PfiWriteScope = PfiShareCalculator.PfiWriteScope.NATIVE_ONLY,
    val includeNativePfiWithDs1: Boolean = false,
    val resolvedPfiTargets: List<Pair<TableDefinition, Map3d>> = emptyList(),
    val splitWriteOutcome: BinWriteOutcome? = null,
    val sweepLoad: String = "100.0",
    val sweepRows: List<RpmSweepRow> = emptyList(),
    val showReverseCalc: Boolean = false,
    val reverseTargetDi: String = "5.0",
    val reverseCalcMode: ReverseCalcMode = ReverseCalcMode.ANALYTICAL,
    val reverseResult: ReversePfiResult? = null,
    val logDrivenResult: LogDrivenPfiTuneResult? = null
) {
    val hasMeasured2dSurface: Boolean
        get() = pfi2dResult?.provenance?.any { row -> row.any { it == GridValueProvenance.MEASURED } } == true

    val activeDiWindowCrankDeg: Double?
        get() = diWindowCrankDegText.trim().parseDecimalOrNull()?.takeIf { it > 0.0 }
}

/**
 * Immutable UI state rendered by [DualInjectionScreen].
 *
 * Mapped cleanly from [CarSession] domain ports so the Composable never accesses
 * `BinParser`, `BinWriter`, `BinFilePreferences`, `DualInjectionPreferences`,
 * `KrktePfiPreferences`, `KrkteGdiPreferences`, `TvubPfiPreferences`, `ProfileManager`,
 * or `Med17LogParser`.
 */
data class DualInjectionUiState(
    val binLoaded: Boolean = false,
    val binFileName: String? = null,
    val port: PortInjectorTabState = PortInjectorTabState(),
    val direct: DirectInjectorTabState = DirectInjectorTabState(),
    val split: SplitCalculatorTabState = SplitCalculatorTabState(),
    val pendingWrite: DualInjectionPendingWrite? = null
) {
    val canWritePortKrkte: Boolean
        get() = binLoaded && port.pfiMapConfigured && port.scalingResult != null && port.currentKrktePfi != null
    val canWriteDirectKrkte: Boolean
        get() = binLoaded && direct.gdiMapConfigured && direct.scalingResult != null && direct.currentKrkteGdi != null
}

/**
 * Pure parsing & math helpers for [DualInjectionViewModel].
 */
object DualInjectionUiMapper {

    fun effectiveDiLimitMs(rpm: Double, diWindowDeg: Double?, diMaxMs: Double = 6.0): Double =
        if (diWindowDeg != null && rpm > 0.0) minOf(diMaxMs, (diWindowDeg / (6.0 * rpm)) * 1000.0) else diMaxMs

    fun parseTvubPairs(input: String): Map<Double, Double> {
        if (input.isBlank()) return emptyMap()
        val result = linkedMapOf<Double, Double>()
        for (rawPair in splitTvubEntries(input)) {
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

    private fun splitTvubEntries(input: String): List<String> {
        if (';' in input || '\n' in input) return input.split(';', '\n')
        if (input.count { it == ':' } <= 1) return listOf(input)
        val nextPairPattern = Regex("""^\s*[+-]?\d+(?:[.,]\d+)?\s*:""")
        val out = mutableListOf<String>()
        var start = 0
        var seenColon = false
        for (i in input.indices) {
            when (input[i]) {
                ':' -> seenColon = true
                ',' -> if (seenColon && nextPairPattern.containsMatchIn(input.substring(i + 1))) {
                    out += input.substring(start, i)
                    start = i + 1
                    seenColon = false
                }
            }
        }
        out += input.substring(start)
        return out
    }

    fun parseRequiredFiniteDouble(raw: String, label: String): Double {
        val trimmed = raw.trim()
        require(trimmed.isNotEmpty()) { "$label is required" }
        val parsed = trimmed.parseDecimalOrNull()
            ?: throw IllegalArgumentException("$label must be a finite number")
        require(parsed.isFinite()) { "$label must be a finite number" }
        return parsed
    }

    fun parseRequiredPositiveDouble(raw: String, label: String): Double {
        val parsed = parseRequiredFiniteDouble(raw, label)
        require(parsed > 0.0) { "$label must be positive" }
        return parsed
    }

    fun parseOptionalNonNegativeDouble(raw: String, label: String): Double {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return 0.0
        val parsed = trimmed.parseDecimalOrNull()
            ?: throw IllegalArgumentException("$label must be a finite non-negative number")
        require(parsed.isFinite() && parsed >= 0.0) {
            "$label must be a finite non-negative number"
        }
        return parsed
    }
}

/**
 * Presentation ViewModel for MED17 Dual Injection (PFI scaling, GDI scaling, and RPM/Load PFI
 * split calculator with log refinement & reverse auto-tune) — scoped to [CarSession].
 */
class DualInjectionViewModel(
    private val session: CarSession
) : Closeable {
    private val viewModelScope = CoroutineScope(
        SupervisorJob(session.scope.coroutineContext[Job]) + session.dispatchers.default
    )

    private val pfiLogGeneration = AtomicLong(0L)
    private var pfiLogJob: Job? = null
    private var loadedLogData: Map<Med17LogFileContract.Header, List<Double>>? = null
    private var lastProfileVersion: Int = session.settings.profileVersion.value
    private var lastHasDs1SplitSlots: Boolean? = null

    private val _uiState: MutableStateFlow<DualInjectionUiState>
    val uiState: StateFlow<DualInjectionUiState>

    init {
        val prefs = session.settings.loadDualInjectionSettings()
        val seeded = projectCalibration(applyPrefs(DualInjectionUiState(), prefs))
        _uiState = MutableStateFlow(seeded)
        uiState = _uiState.asStateFlow()

        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.calibration.state.collect {
                _uiState.update { current -> projectCalibration(current) }
            }
        }
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.settings.profileVersion.collect { ver ->
                if (ver != lastProfileVersion) {
                    lastProfileVersion = ver
                    val reloaded = session.settings.loadDualInjectionSettings()
                    _uiState.update { current -> projectCalibration(applyPrefs(current, reloaded)) }
                }
            }
        }
    }

    // ── Seed Initial Split KRKATE (screenshot harness / deep link) ────────

    fun seedInitialSplitKrkate(initialKrktePfi: String?, initialKrkteGdi: String?) {
        if (initialKrktePfi == null && initialKrkteGdi == null) return
        _uiState.update { current ->
            val split = current.split.copy(
                portKrkte = initialKrktePfi ?: current.split.portKrkte,
                diKrkte = initialKrkteGdi ?: current.split.diKrkte
            )
            current.copy(split = split)
        }
        if (initialKrktePfi != null && initialKrkteGdi != null && _uiState.value.split.sweepRows.isEmpty()) {
            runCatching { calculateRpmSweep() }
        }
    }

    // ── Port Injector Tab Actions ─────────────────────────────────────────

    fun updatePortOldFlowRate(v: String) = updatePort { it.copy(oldFlowRate = v) }
    fun updatePortOldPressure(v: String) = updatePort { it.copy(oldPressure = v) }
    fun updatePortOldDeadTime(v: String) = updatePort { it.copy(oldDeadTime = v) }
    fun updatePortNewFlowRate(v: String) = updatePort { it.copy(newFlowRate = v) }
    fun updatePortNewPressure(v: String) = updatePort { it.copy(newPressure = v) }
    fun updatePortNewDeadTime(v: String) = updatePort { it.copy(newDeadTime = v) }
    fun updatePortNewTvubPairs(v: String) = updatePort { it.copy(newTvubPairs = v) }
    fun setPortDs1Scope(scope: Ds1KrkateSlotScope) = updatePort { it.copy(ds1Scope = scope) }

    fun applyPortPreset(flowCcMin: Double, pressureBar: Double) = updatePort {
        it.copy(oldFlowRate = flowCcMin.toString(), oldPressure = pressureBar.toString())
    }

    fun calculatePortScaling() {
        val port = _uiState.value.port
        try {
            val oldSpec = InjectorSpec(
                flowRateCcPerMin = DualInjectionUiMapper.parseRequiredPositiveDouble(port.oldFlowRate, "Stock port flow rate"),
                fuelPressureBar = DualInjectionUiMapper.parseRequiredPositiveDouble(port.oldPressure, "Stock port fuel pressure"),
                deadTimeMs = DualInjectionUiMapper.parseOptionalNonNegativeDouble(port.oldDeadTime, "Old dead time")
            )
            val parsedPairs = DualInjectionUiMapper.parseTvubPairs(port.newTvubPairs)
            val newSpec = InjectorSpec(
                flowRateCcPerMin = DualInjectionUiMapper.parseRequiredPositiveDouble(port.newFlowRate, "New port flow rate"),
                fuelPressureBar = DualInjectionUiMapper.parseRequiredPositiveDouble(port.newPressure, "New port fuel pressure"),
                deadTimeMs = DualInjectionUiMapper.parseOptionalNonNegativeDouble(port.newDeadTime, "New dead time"),
                deadTimeVoltageTable = parsedPairs
            )
            val scaling = InjectorScalingSolver.computeKrkteScaling(oldSpec, newSpec)
            val tvub = if (parsedPairs.isNotEmpty() || newSpec.deadTimeMs > 0.0) {
                InjectorScalingSolver.computeTvub(newSpec)
            } else null

            saveDualPrefs {
                it.copy(
                    portInjectorFlowRateCcMin = oldSpec.flowRateCcPerMin,
                    portInjectorFuelPressureBar = oldSpec.fuelPressureBar,
                    portInjectorDeadTimeMs = oldSpec.deadTimeMs
                )
            }
            updatePort { it.copy(scalingResult = scaling, tvubResult = tvub, errorMessage = null) }
        } catch (e: Exception) {
            updatePort { it.copy(scalingResult = null, tvubResult = null, errorMessage = e.message ?: "Calculation error") }
        }
    }

    fun requestPortKrkteWrite(writeTarget: WriteTarget = session.binWriter.resolveWriteTarget()) {
        val port = _uiState.value.port
        val scaling = port.scalingResult ?: return
        val current = port.currentKrktePfi ?: return
        val def = port.pfiMap?.first ?: return
        val newValue = current * scaling.scaleFactor
        _uiState.update {
            it.copy(
                pendingWrite = DualInjectionPendingWrite.PortKrkte(
                    title = writeTarget.writeQuestion("KRKATE_PFI"),
                    message = "Write %.6f to KRKATE_PFI? (was %.6f)".format(Locale.ROOT, newValue, current),
                    definition = def,
                    newValue = newValue
                )
            )
        }
    }

    fun requestPortTvubWrite(writeTarget: WriteTarget = session.binWriter.resolveWriteTarget()) {
        val port = _uiState.value.port
        val tvub = port.tvubResult ?: return
        val (def, binMap) = port.tvubPfiMap ?: return
        val zOnly = InjectorScalingSolver.resampleTvubForMap(tvub, binMap)
        _uiState.update {
            it.copy(
                pendingWrite = DualInjectionPendingWrite.PortTvub(
                    title = writeTarget.writeQuestion("TVUB_PFI"),
                    message = "Write resampled TVUB_PFI dead times to ${def.tableName} on its native voltage axis?",
                    definition = def,
                    resampledMap = zOnly
                )
            )
        }
    }

    fun requestPortDs1Write(writeTarget: WriteTarget = session.binWriter.resolveWriteTarget()) {
        val port = _uiState.value.port
        val factor = port.scalingResult?.scaleFactor ?: return
        val targetDefs = resolveDs1TargetDefs(port.ds1Scope, port.ds1Slots, port.pfiMap?.first)
        val writes = buildScaledDs1Writes(targetDefs, factor)
        if (targetDefs.isEmpty()) return
        _uiState.update {
            it.copy(
                pendingWrite = DualInjectionPendingWrite.PortDs1Batch(
                    title = writeTarget.writeQuestion("DS1 KRKATE_PFI (${targetDefs.size} slots)"),
                    message = "Scale ${targetDefs.size} KRKATE_PFI scalar(s) atomically by ×${"%.6f".format(Locale.ROOT, factor)} " +
                        "(each slot scaled from its own current BIN value)?",
                    writes = writes
                )
            )
        }
    }

    // ── Direct Injector Tab Actions ───────────────────────────────────────

    fun updateDirectOldFlowRate(v: String) = updateDirect { it.copy(oldFlowRate = v) }
    fun updateDirectOldPressure(v: String) = updateDirect { it.copy(oldPressure = v) }
    fun updateDirectNewFlowRate(v: String) = updateDirect { it.copy(newFlowRate = v) }
    fun updateDirectNewPressure(v: String) = updateDirect { it.copy(newPressure = v) }
    fun setDirectDs1Scope(scope: Ds1KrkateSlotScope) = updateDirect { it.copy(ds1Scope = scope) }

    fun applyDirectPreset(flowCcMin: Double, pressureBar: Double) = updateDirect {
        it.copy(oldFlowRate = flowCcMin.toString(), oldPressure = pressureBar.toString())
    }

    fun calculateDirectScaling() {
        val direct = _uiState.value.direct
        try {
            val oldSpec = InjectorSpec(
                flowRateCcPerMin = DualInjectionUiMapper.parseRequiredPositiveDouble(direct.oldFlowRate, "Stock DI flow rate"),
                fuelPressureBar = DualInjectionUiMapper.parseRequiredPositiveDouble(direct.oldPressure, "Stock DI fuel pressure")
            )
            val newSpec = InjectorSpec(
                flowRateCcPerMin = DualInjectionUiMapper.parseRequiredPositiveDouble(direct.newFlowRate, "New DI flow rate"),
                fuelPressureBar = DualInjectionUiMapper.parseRequiredPositiveDouble(direct.newPressure, "New DI fuel pressure")
            )
            val scaling = InjectorScalingSolver.computeKrkteScaling(oldSpec, newSpec)
            saveDualPrefs {
                it.copy(
                    directInjectorFlowRateCcMin = oldSpec.flowRateCcPerMin,
                    directInjectorFuelPressureBar = oldSpec.fuelPressureBar
                )
            }
            updateDirect { it.copy(scalingResult = scaling, errorMessage = null) }
        } catch (e: Exception) {
            updateDirect { it.copy(scalingResult = null, errorMessage = e.message ?: "Calculation error") }
        }
    }

    fun requestDirectKrkteWrite(writeTarget: WriteTarget = session.binWriter.resolveWriteTarget()) {
        val direct = _uiState.value.direct
        val scaling = direct.scalingResult ?: return
        val current = direct.currentKrkteGdi ?: return
        val def = direct.gdiMap?.first ?: return
        val newValue = current * scaling.scaleFactor
        _uiState.update {
            it.copy(
                pendingWrite = DualInjectionPendingWrite.DirectKrkte(
                    title = writeTarget.writeQuestion("KRKATE_GDI"),
                    message = "Write %.6f to KRKATE_GDI? (was %.6f)".format(Locale.ROOT, newValue, current),
                    definition = def,
                    newValue = newValue
                )
            )
        }
    }

    fun requestDirectDs1Write(writeTarget: WriteTarget = session.binWriter.resolveWriteTarget()) {
        val direct = _uiState.value.direct
        val factor = direct.scalingResult?.scaleFactor ?: return
        val targetDefs = resolveDs1TargetDefs(direct.ds1Scope, direct.ds1Slots, direct.gdiMap?.first)
        val writes = buildScaledDs1Writes(targetDefs, factor)
        if (targetDefs.isEmpty()) return
        _uiState.update {
            it.copy(
                pendingWrite = DualInjectionPendingWrite.DirectDs1Batch(
                    title = writeTarget.writeQuestion("DS1 KRKATE_GDI (${targetDefs.size} slots)"),
                    message = "Scale ${targetDefs.size} KRKATE_GDI scalar(s) atomically by ×${"%.6f".format(Locale.ROOT, factor)} " +
                        "(each slot scaled from its own current BIN value)?",
                    writes = writes
                )
            )
        }
    }

    // ── Split Calculator Tab Actions ──────────────────────────────────────

    fun updateSplitPortKrkte(v: String) = updateSplit { it.copy(portKrkte = v) }
    fun updateSplitDiKrkte(v: String) = updateSplit { it.copy(diKrkte = v) }
    fun updateSplitTargetLoad(v: String) = updateSplit { it.copy(targetLoad = v) }
    fun updateSplitTargetRpm(v: String) = updateSplit { it.copy(targetRpm = v) }
    fun updateSplitTargetLambda(v: String) = updateSplit { it.copy(targetLambdaText = v) }
    fun updateSplitPortDeadTime(v: String) = updateSplit { it.copy(portDeadTimeText = v) }
    fun updateSplitDiWindowCrankDeg(v: String) = updateSplit { it.copy(diWindowCrankDegText = v) }
    fun setSplitPfiShareSource(source: PfiShareSource) = updateSplit { it.copy(pfiShareSource = source) }
    fun updateSplitManualPfiShare(v: String) = updateSplit { it.copy(manualPfiShare = v) }
    fun updateSplitReferencePfiPressure(v: String) = updateSplit { it.copy(referencePfiPressure = v) }
    fun updateSplitOperatingPfiRailPressure(v: String) = updateSplit { it.copy(operatingPfiRailPressure = v) }
    fun updateSplitOperatingManifoldPressure(v: String) = updateSplit { it.copy(operatingManifoldPressure = v) }
    fun updateSplitReferenceGdiPressure(v: String) = updateSplit { it.copy(referenceGdiPressure = v) }
    fun updateSplitOperatingGdiPressure(v: String) = updateSplit { it.copy(operatingGdiPressure = v) }
    fun setSplitShow2dView(show2d: Boolean) = updateSplit { it.copy(show2dView = show2d) }
    fun updateSplitSweepLoad(v: String) = updateSplit { it.copy(sweepLoad = v) }
    fun toggleReverseCalc() = updateSplit { it.copy(showReverseCalc = !it.showReverseCalc) }
    fun updateReverseTargetDi(v: String) = updateSplit { it.copy(reverseTargetDi = v) }
    fun setReverseCalcMode(mode: ReverseCalcMode) = updateSplit { it.copy(reverseCalcMode = mode) }
    fun setUseExtendedLoadBins(extended: Boolean) = updateSplit { it.copy(useExtendedLoadBins = extended) }

    fun setPfiWriteScope(scope: PfiShareCalculator.PfiWriteScope) {
        _uiState.update { current ->
            projectCalibration(current.copy(split = current.split.copy(pfiWriteScope = scope)))
        }
    }

    fun setIncludeNativePfiWithDs1(include: Boolean) {
        _uiState.update { current ->
            projectCalibration(current.copy(split = current.split.copy(includeNativePfiWithDs1 = include)))
        }
    }

    fun loadBinKrkateIntoSplit() {
        val ctx = _uiState.value.split.binKrkateContext ?: return
        updateSplit { split ->
            split.copy(
                portKrkte = ctx.blendedPfiKrkate?.let { "%.6f".format(Locale.ROOT, it) } ?: split.portKrkte,
                diKrkte = ctx.blendedGdiKrkate?.let { "%.6f".format(Locale.ROOT, it) } ?: split.diKrkte
            )
        }
    }

    fun setPressureAlreadyCompensated(compensated: Boolean) {
        saveDualPrefs { it.copy(krkateAlreadyPressureCompensated = compensated) }
        updateSplit { it.copy(pressureAlreadyCompensated = compensated) }
    }

    fun setUseAbsolutePfiPressures(useAbs: Boolean) {
        updateSplit { split ->
            if (split.useAbsolutePfiPressures == useAbs) return@updateSplit split
            val delta = if (useAbs) STD_BARO_BAR else -STD_BARO_BAR
            val nextRail = split.operatingPfiRailPressure.parseDecimalOrNull()
                ?.let { "%.2f".format(Locale.ROOT, it + delta) }
                ?: split.operatingPfiRailPressure
            val nextManifold = split.operatingManifoldPressure.parseDecimalOrNull()
                ?.let { "%.2f".format(Locale.ROOT, it + delta) }
                ?: split.operatingManifoldPressure
            split.copy(
                operatingPfiRailPressure = nextRail,
                operatingManifoldPressure = nextManifold,
                useAbsolutePfiPressures = useAbs
            )
        }
    }

    fun resetSplitToDefault(silent: Boolean = false) {
        pfiLogGeneration.incrementAndGet()
        pfiLogJob?.cancel()
        pfiLogJob = null
        loadedLogData = null
        _uiState.update { current ->
            projectCalibration(
                current.copy(
                    split = current.split.copy(
                        pfiResult = PfiShareCalculator.calculateRpmDependentShare(),
                        pfi2dResult = null,
                        hasLogDiTime = false,
                        railDiagnostics = null,
                        pfiShareSource = PfiShareSource.DEFAULT_CURVE,
                        show2dView = false,
                        sweepRows = emptyList(),
                        reverseResult = null,
                        logDrivenResult = null,
                        logStatus = if (silent) null else "Reset to default curve",
                        errorMessage = null,
                        showProgress = false
                    )
                )
            )
        }
    }

    fun loadPfiLog(logFile: File) {
        val runId = pfiLogGeneration.incrementAndGet()
        pfiLogJob?.cancel()
        loadedLogData = null
        _uiState.update { current ->
            projectCalibration(
                current.copy(
                    split = current.split.copy(
                        showProgress = true,
                        logStatus = "Loading...",
                        pfiResult = PfiShareCalculator.calculateRpmDependentShare(),
                        pfi2dResult = null,
                        hasLogDiTime = false,
                        railDiagnostics = null,
                        pfiShareSource = PfiShareSource.DEFAULT_CURVE,
                        show2dView = false,
                        sweepRows = emptyList(),
                        reverseResult = null,
                        logDrivenResult = null,
                        errorMessage = null
                    )
                )
            )
        }

        pfiLogJob = viewModelScope.launch {
            try {
                val logData = session.logs.parsePfiSplitFile(logFile)
                if (runId != pfiLogGeneration.get()) return@launch

                val loadBins = PfiShareCalculator.selectLoadBinsForLog(logData)
                val refined = PfiShareCalculator.refineFromLog(logData)
                val refined2d = PfiShareCalculator.refineFromLog2d(logData, loadBins = loadBins)
                val railDiag = FuelRailDiagnostics.analyze(logData)
                val usedExtendedBins = loadBins.contentEquals(PfiShareCalculator.EXTENDED_2D_LOAD_BINS)

                if (runId != pfiLogGeneration.get()) return@launch
                loadedLogData = logData

                val hasLogDiTime = logData[Med17LogFileContract.Header.FUEL_INJECTOR_ON_TIME_HEADER]
                    ?.any { it.isFinite() && it > 0.05 } == true
                val measuredCells = refined2d.provenance.sumOf { row ->
                    row.count { it == GridValueProvenance.MEASURED }
                }
                val hasMeasuredSurface = measuredCells > 0
                val nextSource = when {
                    hasMeasuredSurface -> PfiShareSource.LOGGED_SURFACE
                    refined.loggedRpmAxis != null -> PfiShareSource.LOGGED_CURVE
                    else -> PfiShareSource.DEFAULT_CURVE
                }
                val ethLabel = PfiShareCalculator.extractLoggedEthanolPercent(logData)?.let {
                    String.format(Locale.ROOT, " · E%.1f%%", it)
                } ?: ""
                val msLabel = PfiShareCalculator.extractLoggedMapSwitch(logData)?.let {
                    " · Map $it"
                } ?: ""
                val nextStatus = if (refined.loggedRpmAxis != null) {
                    "✓ Loaded ${refined.loggedRpmAxis!!.size} RPM points from ${logFile.name}$ethLabel$msLabel" +
                        if (hasMeasuredSurface) {
                            " ($measuredCells measured 2D cells; remaining cells are interpolated/default)"
                        } else {
                            " (RPM-only PFI split signal)"
                        }
                } else {
                    "⚠ No PFI split data found in log"
                }

                _uiState.update { current ->
                    projectCalibration(
                        current.copy(
                            split = current.split.copy(
                                pfiResult = refined,
                                pfi2dResult = refined2d,
                                hasLogDiTime = hasLogDiTime,
                                railDiagnostics = railDiag.takeIf { it.hasAnyData },
                                useExtendedLoadBins = if (usedExtendedBins) true else current.split.useExtendedLoadBins,
                                reverseCalcMode = if (hasLogDiTime) ReverseCalcMode.LOG_DRIVEN else current.split.reverseCalcMode,
                                pfiShareSource = nextSource,
                                logStatus = nextStatus,
                                showProgress = false
                            )
                        )
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (runId == pfiLogGeneration.get()) {
                    updateSplit { it.copy(logStatus = "Error: ${e.message}", showProgress = false) }
                }
            } finally {
                if (runId == pfiLogGeneration.get()) {
                    updateSplit { it.copy(showProgress = false) }
                }
            }
        }
    }

    fun calculateAtRpm() {
        val split = _uiState.value.split
        val clearedStatus = if (split.logStatus?.contains("on-time:") == true) null else split.logStatus
        try {
            val pKrkte = DualInjectionUiMapper.parseRequiredPositiveDouble(split.portKrkte, "KRKATE_PFI")
            val dKrkte = DualInjectionUiMapper.parseRequiredPositiveDouble(split.diKrkte, "KRKATE_GDI")
            val load = DualInjectionUiMapper.parseRequiredPositiveDouble(split.targetLoad, "Target load")
            val rpm = DualInjectionUiMapper.parseRequiredPositiveDouble(split.targetRpm, "RPM")

            val sharePercent = selectedPfiShare(split, load, rpm)
            val context = buildAndPersistPressureContext(split)
            val lambda = DualInjectionUiMapper.parseRequiredPositiveDouble(split.targetLambdaText, "Target Lambda")
            val deadTime = DualInjectionUiMapper.parseOptionalNonNegativeDouble(split.portDeadTimeText, "PFI Dead Time (TVUB)")
            val diWindowDeg = split.diWindowCrankDegText.trim().takeIf { it.isNotEmpty() }?.let {
                DualInjectionUiMapper.parseRequiredPositiveDouble(it, "DI Crank-Angle Window (° CA)")
            }
            val diLimitMs = DualInjectionUiMapper.effectiveDiLimitMs(rpm, diWindowDeg)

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
            val pfiDutyPct = if (calculation.availableWindowMs > 0.0) {
                (calculation.portOnTimeMs / calculation.availableWindowMs) * 100.0
            } else 0.0
            val diUsagePct = if (diLimitMs > 0.0) {
                (calculation.directOnTimeMs / diLimitMs) * 100.0
            } else 0.0

            val resultText = buildString {
                appendLine(
                    "RPM: %.0f  |  PFI Share: %.1f%% (%s)  |  Available window: %.2f ms"
                        .format(Locale.ROOT, rpm, calculation.pfiSharePercent, split.pfiShareSource.name, calculation.availableWindowMs)
                )
                appendLine(
                    "Effective KRKATE: PFI %.5f, GDI %.5f"
                        .format(Locale.ROOT, calculation.effectivePortKrkte, calculation.effectiveDirectKrkte)
                )
                appendLine("Port (PFI) on-time:   %.4f ms".format(Locale.ROOT, calculation.portOnTimeMs))
                appendLine("Direct (GDI) on-time: %.4f ms".format(Locale.ROOT, calculation.directOnTimeMs))
                appendLine(
                    "Total on-time:        %.4f ms"
                        .format(Locale.ROOT, calculation.portOnTimeMs + calculation.directOnTimeMs)
                )
                appendLine(
                    "PFI duty:             %.1f%% of %.2f ms cycle window  |  GDI limit usage: %.1f%% of %.2f ms"
                        .format(Locale.ROOT, pfiDutyPct, calculation.availableWindowMs, diUsagePct, diLimitMs)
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
            saveDualPrefs { it.copy(portSharePercentDefault = sharePercent) }
            updateSplit { it.copy(logStatus = resultText, errorMessage = null) }
        } catch (e: Exception) {
            updateSplit {
                it.copy(
                    logStatus = clearedStatus,
                    errorMessage = e.message ?: "Calculation error"
                )
            }
        }
    }

    fun calculateRpmSweep() {
        val split = _uiState.value.split
        try {
            val pKrkte = DualInjectionUiMapper.parseRequiredPositiveDouble(split.portKrkte, "KRKATE_PFI")
            val dKrkte = DualInjectionUiMapper.parseRequiredPositiveDouble(split.diKrkte, "KRKATE_GDI")
            val load = DualInjectionUiMapper.parseRequiredPositiveDouble(split.sweepLoad, "Sweep load")
            val lambda = DualInjectionUiMapper.parseRequiredPositiveDouble(split.targetLambdaText, "Target Lambda")
            val deadTime = DualInjectionUiMapper.parseOptionalNonNegativeDouble(split.portDeadTimeText, "PFI Dead Time (TVUB)")
            val diWindowDeg = split.diWindowCrankDegText.trim().takeIf { it.isNotEmpty() }?.let {
                DualInjectionUiMapper.parseRequiredPositiveDouble(it, "DI Crank-Angle Window (° CA)")
            }

            val rows = PfiShareCalculator.calculateRpmSweep(
                loadPercent = load,
                pfiShareCurve = selectedSweepCurve(split, load),
                portKrkte = pKrkte,
                directKrkte = dKrkte,
                pressureContext = buildAndPersistPressureContext(split),
                targetLambda = lambda,
                portDeadTimeMs = deadTime,
                diWindowCrankDeg = diWindowDeg
            )
            updateSplit { it.copy(sweepRows = rows, errorMessage = null) }
        } catch (e: Exception) {
            updateSplit { it.copy(sweepRows = emptyList(), errorMessage = e.message ?: "Sweep calculation error") }
        }
    }

    fun calculateReversePfi() {
        val split = _uiState.value.split
        try {
            val pKrkte = DualInjectionUiMapper.parseRequiredPositiveDouble(split.portKrkte, "KRKATE_PFI")
            val dKrkte = DualInjectionUiMapper.parseRequiredPositiveDouble(split.diKrkte, "KRKATE_GDI")
            val targetDi = DualInjectionUiMapper.parseRequiredPositiveDouble(split.reverseTargetDi, "Target DI on-time")
            val loadBins = if (split.useExtendedLoadBins) {
                PfiShareCalculator.EXTENDED_2D_LOAD_BINS
            } else {
                PfiShareCalculator.DEFAULT_2D_LOAD_BINS
            }
            val pressureCtx = buildAndPersistPressureContext(split)
            val lambda = DualInjectionUiMapper.parseRequiredPositiveDouble(split.targetLambdaText, "Target Lambda")
            val deadTime = DualInjectionUiMapper.parseOptionalNonNegativeDouble(split.portDeadTimeText, "PFI Dead Time (TVUB)")
            val diWindowDeg = split.diWindowCrankDegText.trim().takeIf { it.isNotEmpty() }?.let {
                DualInjectionUiMapper.parseRequiredPositiveDouble(it, "DI Crank-Angle Window (° CA)")
            }

            val logRaw = loadedLogData
            val (nextLogDriven, nextReverse) = if (split.reverseCalcMode == ReverseCalcMode.LOG_DRIVEN && logRaw != null && split.hasLogDiTime) {
                val tuned = PfiShareCalculator.autoTunePfiFromLog(
                    logData = logRaw,
                    targetDiOnTimeMs = targetDi,
                    rpmBins = PfiShareCalculator.DEFAULT_2D_RPM_BINS,
                    loadBins = loadBins,
                    portKrkte = pKrkte,
                    directKrkte = dKrkte,
                    diMaxOnTimeMs = targetDi,
                    pressureContext = pressureCtx,
                    targetLambda = lambda,
                    portDeadTimeMs = deadTime,
                    diWindowCrankDeg = diWindowDeg
                )
                tuned to tuned.reverseResult
            } else {
                null to PfiShareCalculator.reverseCalculate(
                    targetDiOnTimeMs = targetDi,
                    rpmBins = PfiShareCalculator.DEFAULT_2D_RPM_BINS,
                    loadBins = loadBins,
                    portKrkte = pKrkte,
                    directKrkte = dKrkte,
                    pressureContext = pressureCtx,
                    targetLambda = lambda,
                    portDeadTimeMs = deadTime,
                    diWindowCrankDeg = diWindowDeg
                )
            }

            _uiState.update { current ->
                projectCalibration(
                    current.copy(
                        split = current.split.copy(
                            logDrivenResult = nextLogDriven,
                            reverseResult = nextReverse,
                            errorMessage = null
                        )
                    )
                )
            }
        } catch (e: Exception) {
            updateSplit {
                it.copy(
                    reverseResult = null,
                    logDrivenResult = null,
                    errorMessage = e.message ?: "Reverse calculation error"
                )
            }
        }
    }

    fun requestSplitWrite(writeTarget: WriteTarget = session.binWriter.resolveWriteTarget()) {
        val split = _uiState.value.split
        val reverse = split.reverseResult ?: return
        val targets = split.resolvedPfiTargets
        if (targets.isEmpty()) return

        val firstDef = targets.first().first
        val firstMap = targets.first().second
        val dialogSubject = if (targets.size == 1) firstDef.tableName else "${targets.size} PFI Share maps"
        val previewNames = targets.take(5).joinToString("\n") { "• ${it.first.tableName}" } +
            if (targets.size > 5) "\n• … and ${targets.size - 5} more" else ""
        val batch = targets.map { (def, binMap) ->
            def to PfiShareCalculator.resampleForPfiSplitMap(reverse, binMap, zOnly = true)
        }
        _uiState.update {
            it.copy(
                pendingWrite = DualInjectionPendingWrite.SplitShareBatch(
                    title = writeTarget.writeQuestion(dialogSubject),
                    message = "Resample and write Z-only PFI share values (${firstMap.yAxis.size}×${firstMap.xAxis.size}) atomically to:\n" +
                        "$previewNames\n\nShared load/RPM axes remain untouched.",
                    writes = batch
                )
            )
        }
    }

    // ── Write Confirmation & Auto-Clear ───────────────────────────────────

    fun dismissWrite() {
        _uiState.update { it.copy(pendingWrite = null) }
    }

    fun confirmWrite(): BinWriteOutcome? {
        val pending = _uiState.value.pendingWrite ?: return null
        _uiState.update { it.copy(pendingWrite = null) }

        return when (pending) {
            is DualInjectionPendingWrite.PortKrkte -> {
                val map = Map3d().apply { zAxis = arrayOf(arrayOf(pending.newValue)) }
                val out = session.binWriter.writeToDraft(pending.definition, map)
                updatePort {
                    it.copy(
                        writeOutcome = out,
                        scalingResult = if (out is BinWriteOutcome.Success) null else it.scalingResult
                    )
                }
                out
            }
            is DualInjectionPendingWrite.PortTvub -> {
                val out = session.binWriter.writeToDraft(pending.definition, pending.resampledMap)
                updatePort { it.copy(tvubWriteOutcome = out) }
                out
            }
            is DualInjectionPendingWrite.PortDs1Batch -> {
                if (pending.writes.isEmpty()) return null
                val out = session.binWriter.writeBatchToDraft(pending.writes)
                updatePort {
                    it.copy(
                        ds1WriteOutcome = out,
                        scalingResult = if (out is BinWriteOutcome.Success) null else it.scalingResult
                    )
                }
                out
            }
            is DualInjectionPendingWrite.DirectKrkte -> {
                val map = Map3d().apply { zAxis = arrayOf(arrayOf(pending.newValue)) }
                val out = session.binWriter.writeToDraft(pending.definition, map)
                updateDirect {
                    it.copy(
                        writeOutcome = out,
                        scalingResult = if (out is BinWriteOutcome.Success) null else it.scalingResult
                    )
                }
                out
            }
            is DualInjectionPendingWrite.DirectDs1Batch -> {
                if (pending.writes.isEmpty()) return null
                val out = session.binWriter.writeBatchToDraft(pending.writes)
                updateDirect {
                    it.copy(
                        ds1WriteOutcome = out,
                        scalingResult = if (out is BinWriteOutcome.Success) null else it.scalingResult
                    )
                }
                out
            }
            is DualInjectionPendingWrite.SplitShareBatch -> {
                val out = session.binWriter.writeBatchToDraft(pending.writes)
                updateSplit { it.copy(splitWriteOutcome = out) }
                out
            }
        }
    }

    fun clearPortWriteSuccess() = updatePort { if (it.writeOutcome is BinWriteOutcome.Success) it.copy(writeOutcome = null) else it }
    fun clearPortDs1WriteSuccess() = updatePort { if (it.ds1WriteOutcome is BinWriteOutcome.Success) it.copy(ds1WriteOutcome = null) else it }
    fun clearPortTvubWriteSuccess() = updatePort { if (it.tvubWriteOutcome is BinWriteOutcome.Success) it.copy(tvubWriteOutcome = null) else it }
    fun clearDirectWriteSuccess() = updateDirect { if (it.writeOutcome is BinWriteOutcome.Success) it.copy(writeOutcome = null) else it }
    fun clearDirectDs1WriteSuccess() = updateDirect { if (it.ds1WriteOutcome is BinWriteOutcome.Success) it.copy(ds1WriteOutcome = null) else it }
    fun clearSplitWriteSuccess() = updateSplit { if (it.splitWriteOutcome is BinWriteOutcome.Success) it.copy(splitWriteOutcome = null) else it }

    override fun close() {
        pfiLogGeneration.incrementAndGet()
        viewModelScope.cancel()
    }

    // ── Internal Helpers ──────────────────────────────────────────────────

    private fun updatePort(transform: (PortInjectorTabState) -> PortInjectorTabState) {
        _uiState.update { it.copy(port = transform(it.port)) }
    }

    private fun updateDirect(transform: (DirectInjectorTabState) -> DirectInjectorTabState) {
        _uiState.update { it.copy(direct = transform(it.direct)) }
    }

    private fun updateSplit(transform: (SplitCalculatorTabState) -> SplitCalculatorTabState) {
        _uiState.update { it.copy(split = transform(it.split)) }
    }

    private fun saveDualPrefs(transform: (DualInjectionSettings) -> DualInjectionSettings) {
        val next = transform(session.settings.dualInjectionSettings.value)
        session.settings.saveDualInjectionSettings(next)
    }

    private fun applyPrefs(state: DualInjectionUiState, prefs: DualInjectionSettings): DualInjectionUiState =
        state.copy(
            port = state.port.copy(
                oldFlowRate = prefs.portInjectorFlowRateCcMin.let { if (it > 0) it.toString() else "" },
                oldPressure = prefs.portInjectorFuelPressureBar.toString(),
                oldDeadTime = prefs.portInjectorDeadTimeMs.let { if (it > 0) it.toString() else "" }
            ),
            direct = state.direct.copy(
                oldFlowRate = prefs.directInjectorFlowRateCcMin.let { if (it > 0) it.toString() else "" },
                oldPressure = prefs.directInjectorFuelPressureBar.toString()
            ),
            split = state.split.copy(
                manualPfiShare = prefs.portSharePercentDefault.toString(),
                pressureAlreadyCompensated = prefs.krkateAlreadyPressureCompensated,
                referencePfiPressure = prefs.referencePortDifferentialPressureBar.toString(),
                operatingPfiRailPressure = prefs.portInjectorFuelPressureBar.toString(),
                operatingManifoldPressure = prefs.operatingManifoldPressureBarGauge.toString(),
                referenceGdiPressure = prefs.referenceDirectPressureBarAbsolute.toString(),
                operatingGdiPressure = prefs.directInjectorFuelPressureBar.toString()
            )
        )

    private fun projectCalibration(state: DualInjectionUiState): DualInjectionUiState {
        val cal = session.calibration.state.value
        val tables = cal.tables

        // Port & Direct maps
        val pfiMap = session.calibration.findMap(CalibrationMapSlot.KRKTE_PFI)
        val tvubPfiMap = session.calibration.findMap(CalibrationMapSlot.TVUB_PFI) ?: tables.firstOrNull { (d, m) ->
            (d.tableName.contains("TVUB", ignoreCase = true) || d.tableDescription.contains("TVUBAT", ignoreCase = true)) &&
                m.zAxis.isNotEmpty()
        }
        val gdiMap = session.calibration.findMap(CalibrationMapSlot.KRKTE_GDI)
        val ds1PfiSlots = KrkteCalculator.enumerateDs1Slots(tables, isGdi = false)
        val ds1GdiSlots = KrkteCalculator.enumerateDs1Slots(tables, isGdi = true)

        // Split maps & BIN KRKATE context
        val binKrkateContext = PfiShareCalculator.resolveBinKrkateContext(tables, loadedLogData)
        val pfiSplitCatalog = PfiShareCalculator.enumerateDs1PfiShareTables(tables)
        val pfiSplitWarmMap = pfiSplitCatalog.nativeWarm ?: tables.firstOrNull { (d, m) ->
            (d.tableDescription.contains("InjSys_facPrtnPfiGdiHomNrmWrm_GM", ignoreCase = true) ||
                d.tableName.equals("PFI share normal op HOM warm", ignoreCase = true)) &&
                m.zAxis.size >= 2 && (m.zAxis.firstOrNull()?.size ?: 0) >= 2
        }

        val writeScope = if (lastHasDs1SplitSlots != pfiSplitCatalog.hasDs1Slots) {
            lastHasDs1SplitSlots = pfiSplitCatalog.hasDs1Slots
            if (pfiSplitCatalog.hasDs1Slots) PfiShareCalculator.PfiWriteScope.ACTIVE_SWITCH
            else PfiShareCalculator.PfiWriteScope.NATIVE_ONLY
        } else state.split.pfiWriteScope

        val nextPortKrkte = if (state.split.portKrkte.isBlank() && binKrkateContext?.blendedPfiKrkate != null) {
            "%.6f".format(Locale.ROOT, binKrkateContext.blendedPfiKrkate)
        } else state.split.portKrkte
        val nextDiKrkte = if (state.split.diKrkte.isBlank() && binKrkateContext?.blendedGdiKrkate != null) {
            "%.6f".format(Locale.ROOT, binKrkateContext.blendedGdiKrkate)
        } else state.split.diKrkte

        val resolvedTargets = PfiShareCalculator.resolvePfiWriteTargets(
            catalog = pfiSplitCatalog,
            scope = writeScope,
            mapSwitch = state.split.logDrivenResult?.mapSwitch ?: binKrkateContext?.mapSwitchIndex,
            ethanolPercent = state.split.logDrivenResult?.ethanolPercent ?: binKrkateContext?.ethanolPercent,
            includeNative = state.split.includeNativePfiWithDs1,
            fallbackNative = pfiSplitWarmMap
        )

        return state.copy(
            binLoaded = cal.binLoaded,
            binFileName = if (cal.binLoaded) cal.binFile?.name else null,
            port = state.port.copy(
                pfiMap = pfiMap,
                tvubPfiMap = tvubPfiMap,
                currentKrktePfi = pfiMap?.second?.zAxis?.firstOrNull()?.firstOrNull(),
                ds1Slots = ds1PfiSlots
            ),
            direct = state.direct.copy(
                gdiMap = gdiMap,
                currentKrkteGdi = gdiMap?.second?.zAxis?.firstOrNull()?.firstOrNull(),
                ds1Slots = ds1GdiSlots
            ),
            split = state.split.copy(
                portKrkte = nextPortKrkte,
                diKrkte = nextDiKrkte,
                binKrkateContext = binKrkateContext,
                pfiSplitCatalog = pfiSplitCatalog,
                pfiSplitWarmMap = pfiSplitWarmMap,
                pfiWriteScope = writeScope,
                resolvedPfiTargets = resolvedTargets
            )
        )
    }

    private fun resolveDs1TargetDefs(
        scope: Ds1KrkateSlotScope,
        slots: KrkteCalculator.Ds1KrkteSlots,
        nativeDef: TableDefinition?
    ): List<TableDefinition> = buildList {
        when (scope) {
            Ds1KrkateSlotScope.ALL_GASOLINE -> addAll(slots.gasolineSlots)
            Ds1KrkateSlotScope.ALL_ETHANOL -> addAll(slots.ethanolSlots)
            Ds1KrkateSlotScope.ALL_SWITCH_AND_NATIVE -> {
                addAll(slots.gasolineSlots)
                addAll(slots.ethanolSlots)
                nativeDef?.let { native ->
                    if (none { it.zAxis.address == native.zAxis.address }) add(native)
                }
            }
        }
    }

    private fun buildScaledDs1Writes(
        targetDefs: List<TableDefinition>,
        factor: Double
    ): List<Pair<TableDefinition, Map3d>> {
        val byAddr = session.calibration.state.value.tables.associateBy { it.first.zAxis.address }
        return targetDefs.mapNotNull { def ->
            val cur = byAddr[def.zAxis.address]?.second?.zAxis?.firstOrNull()?.firstOrNull()
                ?: return@mapNotNull null
            if (!cur.isFinite() || cur <= 0.0) return@mapNotNull null
            def to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(cur * factor)))
        }
    }

    private fun buildAndPersistPressureContext(split: SplitCalculatorTabState): InjectionPressureContext {
        if (split.pressureAlreadyCompensated) {
            saveDualPrefs { it.copy(krkateAlreadyPressureCompensated = true) }
            return InjectionPressureContext(mode = PressureCompensationMode.ALREADY_COMPENSATED)
        }
        val rawPfiRail = DualInjectionUiMapper.parseRequiredFiniteDouble(split.operatingPfiRailPressure, "PFI operating rail pressure")
        val rawManifold = DualInjectionUiMapper.parseRequiredFiniteDouble(split.operatingManifoldPressure, "Operating manifold pressure")
        val pfiRailGauge = if (split.useAbsolutePfiPressures) rawPfiRail - STD_BARO_BAR else rawPfiRail
        val manifoldGauge = if (split.useAbsolutePfiPressures) rawManifold - STD_BARO_BAR else rawManifold
        val context = InjectionPressureContext(
            mode = PressureCompensationMode.REFERENCE_TO_OPERATING,
            referencePfiDifferentialBar = DualInjectionUiMapper.parseRequiredFiniteDouble(
                split.referencePfiPressure,
                "PFI reference differential pressure"
            ),
            operatingPfiRailGaugeBar = pfiRailGauge,
            operatingManifoldGaugeBar = manifoldGauge,
            referenceGdiRailBarAbsolute = DualInjectionUiMapper.parseRequiredFiniteDouble(
                split.referenceGdiPressure,
                "GDI reference rail pressure"
            ),
            operatingGdiRailBarAbsolute = DualInjectionUiMapper.parseRequiredFiniteDouble(
                split.operatingGdiPressure,
                "GDI operating rail pressure"
            )
        )
        context.validate()
        saveDualPrefs {
            it.copy(
                krkateAlreadyPressureCompensated = false,
                referencePortDifferentialPressureBar = context.referencePfiDifferentialBar,
                portInjectorFuelPressureBar = context.operatingPfiRailGaugeBar,
                operatingManifoldPressureBarGauge = context.operatingManifoldGaugeBar,
                referenceDirectPressureBarAbsolute = context.referenceGdiRailBarAbsolute,
                directInjectorFuelPressureBar = context.operatingGdiRailBarAbsolute
            )
        }
        return context
    }

    private fun selectedPfiShare(split: SplitCalculatorTabState, load: Double, rpm: Double): Double =
        when (split.pfiShareSource) {
            PfiShareSource.MANUAL -> DualInjectionUiMapper.parseRequiredFiniteDouble(split.manualPfiShare, "Manual PFI share").also {
                require(it in 0.0..100.0) { "Manual PFI share must be between 0 and 100%" }
            }
            PfiShareSource.DEFAULT_CURVE -> PfiShareCalculator.interpolateClamped(
                rpm,
                PfiShareCalculator.DEFAULT_RPM_AXIS,
                PfiShareCalculator.DEFAULT_PFI_SHARE
            )
            PfiShareSource.LOGGED_CURVE -> {
                val rpmAxis = split.pfiResult.loggedRpmAxis
                val pfiPct = split.pfiResult.loggedPfiPercent
                if (rpmAxis != null && pfiPct != null) {
                    PfiShareCalculator.interpolateClamped(rpm, rpmAxis, pfiPct)
                } else {
                    throw IllegalArgumentException("Load a log containing a PFI split signal first")
                }
            }
            PfiShareSource.LOGGED_SURFACE -> {
                val result = split.pfi2dResult
                    ?: throw IllegalArgumentException("Load a log containing RPM and load PFI data first")
                Map3d(
                    result.loadAxis.toTypedArray(),
                    result.rpmAxis.toTypedArray(),
                    result.pfiSharePercent2d.map { row -> row.toTypedArray() }.toTypedArray()
                ).lookup(load, rpm)
            }
        }

    private fun selectedSweepCurve(split: SplitCalculatorTabState, load: Double): PfiShareResult =
        when (split.pfiShareSource) {
            PfiShareSource.MANUAL -> PfiShareResult(
                rpmAxis = doubleArrayOf(1000.0, 9000.0),
                pfiSharePercent = DualInjectionUiMapper.parseRequiredFiniteDouble(split.manualPfiShare, "Manual PFI share").also {
                    require(it in 0.0..100.0) { "Manual PFI share must be between 0 and 100%" }
                }.let { doubleArrayOf(it, it) }
            )
            PfiShareSource.LOGGED_CURVE -> {
                val rpmAxis = split.pfiResult.loggedRpmAxis
                val pfiPct = split.pfiResult.loggedPfiPercent
                if (rpmAxis != null && pfiPct != null) {
                    PfiShareResult(rpmAxis, pfiPct)
                } else {
                    throw IllegalArgumentException("Load a log containing a PFI split signal first")
                }
            }
            PfiShareSource.LOGGED_SURFACE -> {
                val result = split.pfi2dResult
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
}
