package ui.screens.kfzwop

import data.model.EcuPlatform
import data.parser.xdf.AxisDefinition
import data.parser.xdf.SharedAxisQuery
import data.parser.xdf.TableDefinition
import data.project.draft.WriteTarget
import domain.math.AxisRescaler
import domain.math.RescaleAxis
import domain.math.SharedAxisResample
import domain.math.map.Map3d
import domain.math.map.snappedTo
import domain.model.sharedaxis.SharedAxisWritePlan
import domain.model.sharedaxis.SharedAxisWritePlanner
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
import domain.session.CarSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ui.components.writeQuestion
import ui.screens.kfmiop.KfmiopAxisConvention
import java.io.Closeable
import kotlin.math.abs

/** Prepared write dialog payload for KFZWOP (+ any shared-axis siblings & KFMIOP-first guard). */
data class KfzwopPendingWrite(
    val title: String,
    val baseText: String,
    val plan: SharedAxisWritePlan,
    val kfmiopFirstRefused: Boolean
)

/**
 * Immutable UI state rendered by [KfzwopScreen].
 *
 * Mapped cleanly from [CarSession] domain ports so the Composable never touches
 * `BinParser`, `BinWriter`, `KfzwopPreferences`, `KfmiopPreferences`,
 * `SharedAxisPreferences`, `BinFilePreferences`, or `EcuPlatformPreference`.
 */
data class KfzwopUiState(
    val hasDualInjectionVariants: Boolean = false,
    val binLoaded: Boolean = false,
    val binFileName: String? = null,
    val tableDefinitions: List<TableDefinition> = emptyList(),
    val kfzwopPair: Pair<TableDefinition, Map3d>? = null,
    val kfmiopPair: Pair<TableDefinition, Map3d>? = null,
    val med17Variants: List<Pair<String, TableDefinition?>> = emptyList(),
    val editedXAxis: Array<Array<Double>> = arrayOf(emptyArray()),
    val editedYAxis: Array<Array<Double>> = arrayOf(emptyArray()),
    val editedInputMap: Map3d? = null,
    val sourceAxesUnusable: Boolean = false,
    val rescaleResult: AxisRescaler.RescaleResult? = null,
    val outputKfzwop: Map3d? = null,
    val kfmiopSyncYAxis: Array<Double>? = null,
    val kfmiopSyncXAxis: Array<Double>? = null,
    val syncRefusal: String? = null,
    val canWrite: Boolean = false,
    val pendingWrite: KfzwopPendingWrite? = null,
    val showKfmiopFirstRefusal: Boolean = false,
    val writeOutcome: BinWriteOutcome? = null
) {
    val kfzwopMapConfigured: Boolean get() = kfzwopPair != null
    val kfzwopMapName: String? get() = kfzwopPair?.first?.tableName
    val originalKfzwop: Map3d? get() = kfzwopPair?.second
    val extrapolatedCount: Int get() = rescaleResult?.extrapolatedCount ?: 0
    val totalCells: Int get() = rescaleResult?.totalCells ?: 0
    val stretchLoadAxis: Boolean get() = !hasDualInjectionVariants
}

/**
 * Pure domain-to-UI math, variant discovery, and shared-axis ordering helpers for [KfzwopViewModel].
 */
object KfzwopUiMapper {

    /** The map's own breakpoints, as [SharedAxisResample] needs them: both axes strictly rising when it has rows. */
    fun canResampleFrom(map: Map3d): Boolean {
        fun rises(axis: Array<Double>) =
            axis.all { it.isFinite() } && (1 until axis.size).all { axis[it] > axis[it - 1] }
        return map.yAxis.isEmpty() || (rises(map.xAxis) && rises(map.yAxis))
    }

    /** Resolve MED17's 4 mode-specific optimal ignition variants (Native, GDI, PFI, GDI+PFI). */
    fun resolveMed17Variants(
        tables: List<Pair<TableDefinition, Map3d>>,
        hasDualInjection: Boolean
    ): List<Pair<String, TableDefinition?>> {
        if (!hasDualInjection) return emptyList()
        fun resolveVariant(descToken: String, nameHint: String): TableDefinition? =
            tables.firstOrNull { (def, _) ->
                def.tableDescription.contains(descToken, ignoreCase = true)
            }?.first ?: tables.firstOrNull { (def, _) ->
                def.tableName.equals(nameHint, ignoreCase = true)
            }?.first
        return listOf(
            "Native" to resolveVariant("TrqMod_agOpt_GM", "Opt model ref ignition"),
            "GDI" to resolveVariant("TrqMod_agOptGDI_GM", "Opt model ref ignition BDE op"),
            "PFI" to resolveVariant("TrqMod_agOptPFI_GM", "Opt model ref ignition SRE op"),
            "GDI+PFI" to resolveVariant("TrqMod_agOptGDIPFI_GM", "Opt model ref ignition BDE must be able to SRE")
        )
    }

    /**
     * True when the KFMIOP screen holds a recalculated load or RPM axis that the BIN
     * does not have yet (differs by at least one raw encode step).
     */
    fun kfmiopAxisChangePending(
        kfmiop: Pair<TableDefinition, Map3d>,
        platform: EcuPlatform,
        calculatedLoadAxis: Array<Double>?,
        calculatedRpmAxis: Array<Double>?,
        encodableRange: (AxisDefinition) -> ClosedFloatingPointRange<Double>?
    ): Boolean {
        val (def, parsed) = kfmiop
        val rpmOnX = KfmiopAxisConvention.storedRpmOnX(def, platform)
        fun encodeStep(axis: AxisDefinition): Double {
            val range = encodableRange(axis) ?: return 0.0
            val counts = if (axis.sizeBits >= 32) 4_294_967_295.0 else ((1L shl axis.sizeBits) - 1).toDouble()
            return (range.endInclusive - range.start) / counts
        }
        fun differs(axisDef: AxisDefinition?, calculated: Array<Double>?, current: Array<Double>): Boolean {
            if (calculated == null || calculated.isEmpty()) return false
            if (calculated.size != current.size) return true
            val step = axisDef?.let { encodeStep(it) } ?: 0.0
            return calculated.indices.any { abs(calculated[it] - current[it]) >= maxOf(step, 1e-9) }
        }
        return differs(if (rpmOnX) def.yAxis else def.xAxis, calculatedLoadAxis, if (rpmOnX) parsed.yAxis else parsed.xAxis) ||
            differs(if (rpmOnX) def.xAxis else def.yAxis, calculatedRpmAxis, if (rpmOnX) parsed.xAxis else parsed.yAxis)
    }
}

/**
 * Presentation ViewModel for KFZWOP optimal ignition rescaling, MED17 4-mode variant switching,
 * shared-axis sibling resampling, and KFMIOP-first ordering guard — scoped to [CarSession].
 */
class KfzwopViewModel(
    private val session: CarSession
) : Closeable {
    private val viewModelScope = CoroutineScope(
        SupervisorJob(session.scope.coroutineContext[Job]) + session.dispatchers.default
    )

    private val platform = session.context.family
    private val hasDualInjectionVariants = session.ecuModule.workflow.capabilities.hasDualInjection

    private val _uiState = MutableStateFlow(
        KfzwopUiState(hasDualInjectionVariants = hasDualInjectionVariants)
    )
    val uiState: StateFlow<KfzwopUiState> = _uiState.asStateFlow()

    private var lastInputKfzwop: Map3d? = null
    private var kfmiopSyncYAxis: Array<Double>? = null
    private var kfmiopSyncXAxis: Array<Double>? = null

    init {
        rebuildState()
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.calibration.state.collect {
                rebuildState()
            }
        }
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.sharedAxes.kfmiopEditedYAxis.collect { axis ->
                kfmiopSyncYAxis = axis
                rebuildState()
            }
        }
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.sharedAxes.kfmiopEditedXAxis.collect { axis ->
                kfmiopSyncXAxis = axis
                rebuildState()
            }
        }
    }

    fun selectKfzwopMap(definition: TableDefinition) {
        session.calibration.selectMap(CalibrationMapSlot.KFZWOP, definition)
    }

    fun updateXAxis(newData: Array<Array<Double>>) {
        rebuildState { it.copy(editedXAxis = newData) }
    }

    fun updateYAxis(newData: Array<Array<Double>>) {
        rebuildState { it.copy(editedYAxis = newData) }
    }

    fun updateInputMap(newMap: Map3d) {
        rebuildState { it.copy(editedInputMap = newMap) }
    }

    fun applySyncYAxis(syncAxis: Array<Double>) {
        rebuildState { it.copy(editedYAxis = arrayOf(syncAxis.copyOf())) }
    }

    fun applySyncXAxis(syncAxis: Array<Double>) {
        val native = _uiState.value.originalKfzwop?.xAxis
        val nextAxis: Array<Double>? = when {
            native == null || syncAxis.size == native.size -> syncAxis.copyOf()
            !hasDualInjectionVariants && syncAxis.isNotEmpty() && native.size >= 2 &&
                native.last() > native.first() && syncAxis.last().isFinite() && syncAxis.last() > native.first() ->
                RescaleAxis.rescaleAxis(native, syncAxis.last())
            else -> null
        }
        if (nextAxis != null) {
            rebuildState { it.copy(editedXAxis = arrayOf(nextAxis)) }
        }
    }

    /** Paste an external map onto KFZWOP, snapping breakpoints to the BIN's table dimensions. */
    fun pasteMap(pasted: Map3d): String? {
        val base = _uiState.value.originalKfzwop
        return when {
            base == null -> "No KFZWOP map is loaded"
            pasted.yAxis.size != base.yAxis.size || pasted.xAxis.size != base.xAxis.size ->
                "Pasted map is ${pasted.yAxis.size}×${pasted.xAxis.size} (rows × columns) but the KFZWOP in the BIN is " +
                    "${base.yAxis.size}×${base.xAxis.size}; rescale it to the same number of breakpoints first"
            else -> {
                val snapped = pasted.snappedTo(base)
                rebuildState {
                    it.copy(
                        editedInputMap = snapped,
                        editedXAxis = arrayOf(snapped.xAxis.copyOf()),
                        editedYAxis = arrayOf(snapped.yAxis.copyOf())
                    )
                }
                null
            }
        }
    }

    fun requestWrite(writeTarget: WriteTarget = session.binWriter.resolveWriteTarget()) {
        val state = _uiState.value
        val tableDef = state.kfzwopPair?.first ?: return
        val output = state.outputKfzwop ?: return

        val cal = session.calibration.state.value
        val impacts = SharedAxisQuery.affectedTables(cal.tableDefinitions, tableDef, output, state.kfzwopPair.second)
        val kfmiop = session.calibration.findMap(CalibrationMapSlot.KFMIOP)
        val kfmiopFirstRefused = kfmiop != null &&
            impacts.any { kfmiop.first.tableName in it.affectedTables } &&
            KfzwopUiMapper.kfmiopAxisChangePending(
                kfmiop = kfmiop,
                platform = platform,
                calculatedLoadAxis = kfmiopSyncXAxis,
                calculatedRpmAxis = kfmiopSyncYAxis,
                encodableRange = { axis -> session.binWriter.encodableRange(axis) }
            )

        val plan = SharedAxisWritePlanner.planSingleWithSiblings(
            tableDefinitions = cal.tableDefinitions,
            tables = cal.tables,
            binFile = cal.binFile,
            primary = tableDef to output,
            currentPrimary = state.kfzwopPair.second,
            refuseResampleClaim = kfmiopFirstRefused,
            checkBatch = { file, batch -> session.binWriter.checkBatch(file, batch) }
        )

        _uiState.update {
            it.copy(
                pendingWrite = KfzwopPendingWrite(
                    title = writeTarget.writeQuestion("KFZWOP"),
                    baseText = "Are you sure you want to write KFZWOP to the binary?",
                    plan = plan,
                    kfmiopFirstRefused = kfmiopFirstRefused
                )
            )
        }
    }

    fun dismissWrite() {
        _uiState.update { it.copy(pendingWrite = null) }
    }

    fun dismissKfmiopFirstRefusal() {
        _uiState.update { it.copy(showKfmiopFirstRefusal = false) }
    }

    fun clearSuccessWriteOutcome() {
        _uiState.update { if (it.writeOutcome is BinWriteOutcome.Success) it.copy(writeOutcome = null) else it }
    }

    fun confirmWrite(): BinWriteOutcome? {
        val pending = _uiState.value.pendingWrite ?: return null
        _uiState.update { it.copy(pendingWrite = null) }

        if (pending.kfmiopFirstRefused) {
            _uiState.update { it.copy(showKfmiopFirstRefusal = true) }
            return null
        }

        val outcome = try {
            val batch = pending.plan.buildBatch()
            session.binWriter.writeBatchToDraft(batch)
        } catch (e: Exception) {
            BinWriteOutcome.Error(e.message ?: e.javaClass.simpleName)
        }

        _uiState.update { it.copy(writeOutcome = outcome) }
        return outcome
    }

    @Synchronized
    private fun rebuildState(mutate: (KfzwopUiState) -> KfzwopUiState = { it }) {
        val cal: CalibrationState = session.calibration.state.value
        val kfzwopPair = session.calibration.findMap(CalibrationMapSlot.KFZWOP)
        val kfmiopPair = session.calibration.findMap(CalibrationMapSlot.KFMIOP)
        val inputKfzwop = kfzwopPair?.second
        val med17Variants = KfzwopUiMapper.resolveMed17Variants(cal.tables, hasDualInjectionVariants)
        val inputChanged = inputKfzwop != lastInputKfzwop
        lastInputKfzwop = inputKfzwop

        val sourceAxesUnusable = inputKfzwop != null && !KfzwopUiMapper.canResampleFrom(inputKfzwop)
        val syncRefusal = if (kfmiopPair?.first?.kpAddressNote == true) {
            "Not applied: MxT reads this KP's KFMIOP only by guessing its layout (the KP stores no counted record for it), so its axes can't be trusted"
        } else null

        _uiState.update { prev ->
            val state = mutate(prev)

            val editedXAxis = if (inputChanged) {
                if (inputKfzwop != null) arrayOf(inputKfzwop.xAxis.copyOf()) else arrayOf(emptyArray())
            } else state.editedXAxis

            val editedYAxis = if (inputChanged) {
                if (inputKfzwop != null && inputKfzwop.yAxis.isNotEmpty()) arrayOf(inputKfzwop.yAxis.copyOf())
                else arrayOf(emptyArray())
            } else state.editedYAxis

            val editedInputMap = if (inputChanged) {
                inputKfzwop?.let { Map3d(it) }
            } else state.editedInputMap

            val rescaleResult = if (
                editedInputMap != null && !sourceAxesUnusable &&
                editedXAxis.isNotEmpty() && editedXAxis[0].isNotEmpty()
            ) {
                val newXAxis = editedXAxis[0]
                val newYAxis = if (editedYAxis.isNotEmpty() && editedYAxis[0].isNotEmpty()) editedYAxis[0] else null
                runCatching { SharedAxisResample.resample(editedInputMap, newXAxis, newYAxis) }.getOrNull()
            } else null

            val outputKfzwop = rescaleResult?.rescaledMap
            val canWrite = cal.binLoaded && kfzwopPair != null && outputKfzwop != null

            state.copy(
                binLoaded = cal.binLoaded,
                binFileName = if (cal.binLoaded) cal.binFile?.name else null,
                tableDefinitions = cal.tableDefinitions,
                kfzwopPair = kfzwopPair,
                kfmiopPair = kfmiopPair,
                med17Variants = med17Variants,
                editedXAxis = editedXAxis,
                editedYAxis = editedYAxis,
                editedInputMap = editedInputMap,
                sourceAxesUnusable = sourceAxesUnusable,
                rescaleResult = rescaleResult,
                outputKfzwop = outputKfzwop,
                kfmiopSyncYAxis = kfmiopSyncYAxis,
                kfmiopSyncXAxis = kfmiopSyncXAxis,
                syncRefusal = syncRefusal,
                canWrite = canWrite
            )
        }
    }

    override fun close() {
        viewModelScope.cancel()
    }
}
