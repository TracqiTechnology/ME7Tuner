package di

import data.contract.Me7LogFileContract
import data.contract.Med17LogFileContract
import data.model.EcuPlatform
import data.parser.afrlog.AfrLogParser
import data.parser.me7log.LogLoadProgress
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.profile.ConfigurationProfile
import data.profile.MapDefinitionRef
import data.project.CarContext
import data.project.draft.WriteTarget
import data.writer.BinWriter
import domain.math.map.Map3d
import domain.model.fkkvs.FkkvsAnalysisResult
import domain.model.fkkvs.FkkvsAnalyzer
import domain.model.fueltrim.FuelTrimSettings
import domain.model.kfmiop.Kfmiop
import domain.model.kfzw.KfzwKnockOverlayResult
import domain.model.simulator.plant.BinComparisonResult
import domain.model.simulator.plant.ClosedLoopEngineSimulator
import domain.model.simulator.plant.EcuCalibrationSnapshot
import domain.model.simulator.plant.EnginePlantCalibrator
import domain.port.AfrLogOutcome
import domain.port.BinWriteGateway
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.port.CalibrationRepository
import domain.port.CalibrationState
import domain.port.CarSettingsRepository
import domain.port.ClosedLoopFilterSettings
import domain.port.ClosedLoopLogOutcome
import domain.port.DispatcherProvider
import domain.port.DualInjectionSettings
import domain.port.FuelTrimLogOutcome
import domain.port.KfmiopSettings
import domain.port.KfvpdksdLogOutcome
import domain.port.LogSessionRepository
import domain.port.OpenLoopFilterSettings
import domain.port.OpenLoopLogOutcome
import domain.port.OptimizerSettings
import domain.port.ParsedWdkugdnLogs
import domain.port.PlsolModelSettings
import domain.port.PlsolSettings
import domain.port.PrimaryFuelingSettings
import domain.port.ProjectWorkspaceRepository
import domain.port.ProjectWorkspaceState
import domain.port.SetupMapSlotDescriptor
import domain.port.SharedAxisWorkspace
import domain.port.SharedWorkspaceValue
import domain.port.SimulationGateway
import domain.port.SimulationRunRequest
import domain.port.WdkugdnLogHeaders
import domain.session.CarSession
import ecu.api.EcuLogAdapter
import ecu.api.EcuModule
import ecu.registry.EcuModules
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.koin.core.module.Module
import org.koin.core.parameter.parametersOf
import org.koin.dsl.module
import ui.screens.closedloop.ClosedLoopViewModel
import ui.screens.configuration.ConfigurationViewModel
import ui.screens.dualinjection.DualInjectionViewModel
import ui.screens.fueling.FuelingViewModel
import ui.screens.fueltrim.FuelTrimViewModel
import ui.screens.kfmiop.KfmiopViewModel
import ui.screens.kfmirl.KfmirlViewModel
import ui.screens.kfvpdksd.KfvpdksdViewModel
import ui.screens.kfzw.KfzwViewModel
import ui.screens.kfzwop.KfzwopViewModel
import ui.screens.krkte.KrkteViewModel
import ui.screens.ldrpid.LdrpidViewModel
import ui.screens.me7maps.Me7ProtectionViewModel
import ui.screens.mlhfm.MlhfmViewModel
import ui.screens.openloop.OpenLoopViewModel
import ui.screens.optimizer.OptimizerViewModel
import ui.screens.plsol.PlsolViewModel
import ui.screens.simulator.SimulatorViewModel
import ui.screens.wdkugdn.WdkugdnViewModel
import java.io.File

/** Deterministic [DispatcherProvider] backed by a single test dispatcher. */
class TestDispatcherProvider(private val dispatcher: CoroutineDispatcher) : DispatcherProvider {
    override val main: CoroutineDispatcher get() = dispatcher
    override val io: CoroutineDispatcher get() = dispatcher
    override val default: CoroutineDispatcher get() = dispatcher
}

/** Pure in-memory [CalibrationRepository] fake (zero disk, zero `BinParser`, zero prefs). */
class FakeCalibrationRepository(
    initialState: CalibrationState = CalibrationState()
) : CalibrationRepository {

    private val _state = MutableStateFlow(initialState)
    override val state: StateFlow<CalibrationState> = _state.asStateFlow()

    val slotMaps = mutableMapOf<CalibrationMapSlot, Pair<TableDefinition, Map3d>>()
    val switchMapSlots = mutableListOf<TableDefinition>()
    val binTables = mutableMapOf<File, List<Pair<TableDefinition, Map3d>>>()
    val revisionBins = mutableMapOf<Pair<String, Int>, File>()

    fun updateState(transform: (CalibrationState) -> CalibrationState) {
        _state.update(transform)
    }

    fun assignSlot(slot: CalibrationMapSlot, pair: Pair<TableDefinition, Map3d>?) {
        if (pair == null) slotMaps.remove(slot) else slotMaps[slot] = pair
        _state.update { it.copy(mapSelectionVersion = it.mapSelectionVersion + 1) }
    }

    override fun findMap(slot: CalibrationMapSlot): Pair<TableDefinition, Map3d>? = slotMaps[slot]

    override fun selectMap(slot: CalibrationMapSlot, definition: TableDefinition) {
        val found = _state.value.tables.firstOrNull {
            it.first.tableName == definition.tableName &&
                it.first.tableDescription == definition.tableDescription
        }
        if (found != null) {
            slotMaps[slot] = found
        }
        _state.update { it.copy(mapSelectionVersion = it.mapSelectionVersion + 1) }
    }

    override fun kfzwSwitchMapCount(): Int = switchMapSlots.size

    override fun kfzwSwitchMaps(): List<Pair<Int, Pair<TableDefinition, Map3d>?>> {
        val tables = _state.value.tables
        return switchMapSlots.mapIndexed { idx, def ->
            val resolved = tables.firstOrNull {
                it.first.tableName == def.tableName &&
                    it.first.tableDescription == def.tableDescription &&
                    it.first.zAxis.unit == def.zAxis.unit
            }
            idx to resolved
        }
    }

    override fun addKfzwSwitchMap(definition: TableDefinition) {
        switchMapSlots += definition
        _state.update { it.copy(switchMapsVersion = it.switchMapsVersion + 1) }
    }

    override fun removeKfzwSwitchMap(index: Int) {
        if (index in switchMapSlots.indices) {
            switchMapSlots.removeAt(index)
            _state.update { it.copy(switchMapsVersion = it.switchMapsVersion + 1) }
        }
    }

    override fun replaceAllKfzwSwitchMaps(definitions: List<TableDefinition>) {
        switchMapSlots.clear()
        switchMapSlots.addAll(definitions)
        _state.update { it.copy(switchMapsVersion = it.switchMapsVersion + 1) }
    }

    override fun readTablesFromBin(
        binFile: File,
        definitions: List<TableDefinition>
    ): Result<List<Pair<TableDefinition, Map3d>>> = runCatching {
        val available = binTables[binFile] ?: error("No fake BIN tables registered for ${binFile.name}")
        definitions.map { def ->
            available.firstOrNull { it.first.tableName == def.tableName }
                ?: (def to Map3d())
        }
    }

    override fun findRevisionBin(carId: String, revisionNumber: Int): File? =
        revisionBins[carId to revisionNumber]
}

/** Pure in-memory [BinWriteGateway] fake recording every write & supporting failure injection. */
class FakeBinWriteGateway(
    var writeTarget: WriteTarget = WriteTarget.Refused("No draft open")
) : BinWriteGateway {

    private val _commitCount = MutableStateFlow(0L)
    override val commitCount: StateFlow<Long> = _commitCount.asStateFlow()

    val writtenSingles = mutableListOf<Pair<TableDefinition, Map3d>>()
    val writtenBatches = mutableListOf<Pair<File?, List<Pair<TableDefinition, Map3d>>>>()

    var nextSingleOutcome: BinWriteOutcome? = null
    var failBatchWith: Exception? = null
    val failingTableNames = mutableSetOf<String>()
    var changedCellOverride: Int? = null
    var encodableRangeResolver: (AxisDefinition) -> ClosedFloatingPointRange<Double>? = { axis ->
        when (axis.unit) {
            "%" -> 0.0..99.99847412109375
            "Nm" -> 0.0..2550.0
            else -> 0.0..65535.0
        }
    }
    var decodeRawResolver: (AxisDefinition, Long) -> Double = { axis, raw ->
        BinWriter.decodeRaw(axis, raw)
    }
    var storedValueResolver: (AxisDefinition, Double) -> Double = { _, value -> value }

    override fun resolveWriteTarget(): WriteTarget = writeTarget

    override fun writeToDraft(definition: TableDefinition, values: Map3d): BinWriteOutcome {
        nextSingleOutcome?.let { return it }
        if (writeTarget is WriteTarget.Refused) return BinWriteOutcome.Error((writeTarget as WriteTarget.Refused).reason)
        writtenSingles += definition to values
        _commitCount.update { it + 1 }
        return BinWriteOutcome.Success
    }

    override fun writeBatchToDraft(writes: List<Pair<TableDefinition, Map3d>>): BinWriteOutcome {
        if (writeTarget is WriteTarget.Refused) return BinWriteOutcome.Error((writeTarget as WriteTarget.Refused).reason)
        failBatchWith?.let { return BinWriteOutcome.Error(it.message ?: it.javaClass.simpleName) }
        val bad = writes.firstOrNull { it.first.tableName in failingTableNames }
        if (bad != null) return BinWriteOutcome.Error("Out of range on ${bad.first.tableName}")
        writtenBatches += null to writes
        _commitCount.update { it + 1 }
        return BinWriteOutcome.Success
    }

    override fun writeBatchToFile(file: File, writes: List<Pair<TableDefinition, Map3d>>) {
        failBatchWith?.let { throw it }
        val bad = writes.firstOrNull { it.first.tableName in failingTableNames }
        if (bad != null) throw IllegalArgumentException("Out of range on ${bad.first.tableName}")
        writtenBatches += file to writes
        _commitCount.update { it + 1 }
    }

    override fun checkBatch(file: File, writes: List<Pair<TableDefinition, Map3d>>) {
        val bad = writes.firstOrNull { it.first.tableName in failingTableNames }
        if (bad != null) throw IllegalArgumentException("Out of range on ${bad.first.tableName}")
    }

    override fun changedCellCount(file: File, definition: TableDefinition, values: Map3d): Result<Int> =
        Result.success(changedCellOverride ?: values.zAxis.sumOf { it.size })

    override fun encodableRange(axis: AxisDefinition): ClosedFloatingPointRange<Double>? =
        encodableRangeResolver(axis)

    override fun decodeRaw(axis: AxisDefinition, raw: Long): Double =
        decodeRawResolver(axis, raw)

    override fun storedValue(axis: AxisDefinition, value: Double): Double =
        storedValueResolver(axis, value)
}

/** Pure in-memory [CarSettingsRepository] fake (zero `java.util.prefs`). */
class FakeCarSettingsRepository(
    initialClosedLoop: ClosedLoopFilterSettings = ClosedLoopFilterSettings(),
    initialOpenLoop: OpenLoopFilterSettings = OpenLoopFilterSettings(),
    initialFuelTrim: FuelTrimSettings = FuelTrimSettings(),
    initialKfmiop: KfmiopSettings = KfmiopSettings(),
    initialPlsol: PlsolModelSettings = PlsolModelSettings(),
    initialPlsolFull: PlsolSettings = PlsolSettings(kfurl = initialPlsol.kfurl, pbrints = initialPlsol.pbrints),
    initialPrimaryFueling: PrimaryFuelingSettings = PrimaryFuelingSettings(),
    initialDualInjection: DualInjectionSettings = DualInjectionSettings(),
    initialOptimizer: OptimizerSettings = OptimizerSettings(),
    initialHack5120: Boolean = false,
    initialWdkugdnHeaders: WdkugdnLogHeaders = WdkugdnLogHeaders()
) : CarSettingsRepository {

    private val _profileVersion = MutableStateFlow(0)
    override val profileVersion: StateFlow<Int> = _profileVersion.asStateFlow()

    private val _hack5120 = MutableStateFlow(initialHack5120)
    override val hack5120: StateFlow<Boolean> = _hack5120.asStateFlow()

    private val _wdkugdnLogHeaders = MutableStateFlow(initialWdkugdnHeaders)
    override val wdkugdnLogHeaders: StateFlow<WdkugdnLogHeaders> = _wdkugdnLogHeaders.asStateFlow()

    private val _closedLoopSettings = MutableStateFlow(initialClosedLoop)
    override val closedLoopSettings: StateFlow<ClosedLoopFilterSettings> = _closedLoopSettings.asStateFlow()

    private val _openLoopSettings = MutableStateFlow(initialOpenLoop)
    override val openLoopSettings: StateFlow<OpenLoopFilterSettings> = _openLoopSettings.asStateFlow()

    private val _fuelTrimSettings = MutableStateFlow(initialFuelTrim)
    override val fuelTrimSettings: StateFlow<FuelTrimSettings> = _fuelTrimSettings.asStateFlow()

    private val _kfmiopSettings = MutableStateFlow(initialKfmiop)
    override val kfmiopSettings: StateFlow<KfmiopSettings> = _kfmiopSettings.asStateFlow()

    private val _plsolModelSettings = MutableStateFlow(initialPlsol)
    override val plsolModelSettings: StateFlow<PlsolModelSettings> = _plsolModelSettings.asStateFlow()

    private val _plsolSettings = MutableStateFlow(initialPlsolFull)
    override val plsolSettings: StateFlow<PlsolSettings> = _plsolSettings.asStateFlow()

    private val _primaryFuelingSettings = MutableStateFlow(initialPrimaryFueling)
    override val primaryFuelingSettings: StateFlow<PrimaryFuelingSettings> = _primaryFuelingSettings.asStateFlow()

    private val _dualInjectionSettings = MutableStateFlow(initialDualInjection)
    override val dualInjectionSettings: StateFlow<DualInjectionSettings> = _dualInjectionSettings.asStateFlow()

    private val _optimizerSettings = MutableStateFlow(initialOptimizer)
    override val optimizerSettings: StateFlow<OptimizerSettings> = _optimizerSettings.asStateFlow()

    override fun loadClosedLoopSettings(): ClosedLoopFilterSettings = _closedLoopSettings.value
    override fun saveClosedLoopSettings(settings: ClosedLoopFilterSettings) {
        _closedLoopSettings.value = settings
    }

    override fun loadOpenLoopSettings(): OpenLoopFilterSettings = _openLoopSettings.value
    override fun saveOpenLoopSettings(settings: OpenLoopFilterSettings) {
        _openLoopSettings.value = settings
    }

    override fun loadFuelTrimSettings(): FuelTrimSettings = _fuelTrimSettings.value
    override fun saveFuelTrimSettings(settings: FuelTrimSettings) {
        _fuelTrimSettings.value = settings
    }

    override fun loadKfmiopSettings(): KfmiopSettings = _kfmiopSettings.value
    override fun saveKfmiopSettings(settings: KfmiopSettings) {
        _kfmiopSettings.value = settings
    }

    override fun loadPlsolModelSettings(): PlsolModelSettings = _plsolModelSettings.value
    override fun savePlsolModelSettings(settings: PlsolModelSettings) {
        _plsolModelSettings.value = settings
        _plsolSettings.value = _plsolSettings.value.copy(kfurl = settings.kfurl, pbrints = settings.pbrints)
    }

    override fun loadPlsolSettings(): PlsolSettings = _plsolSettings.value
    override fun savePlsolSettings(settings: PlsolSettings) {
        _plsolSettings.value = settings
        _plsolModelSettings.value = PlsolModelSettings(kfurl = settings.kfurl, pbrints = settings.pbrints)
    }

    override fun loadPrimaryFuelingSettings(): PrimaryFuelingSettings = _primaryFuelingSettings.value
    override fun savePrimaryFuelingSettings(settings: PrimaryFuelingSettings) {
        _primaryFuelingSettings.value = settings
    }

    override fun loadDualInjectionSettings(): DualInjectionSettings = _dualInjectionSettings.value
    override fun saveDualInjectionSettings(settings: DualInjectionSettings) {
        _dualInjectionSettings.value = settings
    }

    override fun loadOptimizerSettings(): OptimizerSettings = _optimizerSettings.value
    override fun saveOptimizerSettings(settings: OptimizerSettings) {
        _optimizerSettings.value = settings
    }

    override fun setHack5120(enabled: Boolean) {
        _hack5120.value = enabled
    }

    override fun loadWdkugdnLogHeaders(): WdkugdnLogHeaders = _wdkugdnLogHeaders.value

    fun setWdkugdnLogHeaders(headers: WdkugdnLogHeaders) {
        _wdkugdnLogHeaders.value = headers
    }

    fun bumpProfileVersion() {
        _profileVersion.update { it + 1 }
    }
}

/** Pure in-memory [SharedAxisWorkspace] fake supporting cross-screen sync and Dropped injection. */
class FakeSharedAxisWorkspace : SharedAxisWorkspace {
    private val _kfmiopEditedYAxis = MutableStateFlow<Array<Double>?>(null)
    override val kfmiopEditedYAxis: Flow<Array<Double>?> = _kfmiopEditedYAxis.asStateFlow()

    private val _kfmirlEditedYAxis = MutableStateFlow<Array<Double>?>(null)
    override val kfmirlEditedYAxis: Flow<Array<Double>?> = _kfmirlEditedYAxis.asStateFlow()

    private val _kfmiopEditedXAxis = MutableStateFlow<Array<Double>?>(null)
    override val kfmiopEditedXAxis: Flow<Array<Double>?> = _kfmiopEditedXAxis.asStateFlow()

    private val _kfmiopCalculatedMap = MutableStateFlow<SharedWorkspaceValue<Map3d>>(SharedWorkspaceValue.Empty)
    override val kfmiopCalculatedMap: Flow<SharedWorkspaceValue<Map3d>> = _kfmiopCalculatedMap.asStateFlow()

    val currentKfmiopYAxis: Array<Double>? get() = _kfmiopEditedYAxis.value
    val currentKfmirlYAxis: Array<Double>? get() = _kfmirlEditedYAxis.value
    val currentKfmiopXAxis: Array<Double>? get() = _kfmiopEditedXAxis.value
    val currentKfmiopCalculated: SharedWorkspaceValue<Map3d> get() = _kfmiopCalculatedMap.value

    override fun setKfmiopEditedYAxis(axis: Array<Double>?) {
        _kfmiopEditedYAxis.value = axis?.copyOf()
    }

    override fun setKfmirlEditedYAxis(axis: Array<Double>?) {
        _kfmirlEditedYAxis.value = axis?.copyOf()
    }

    override fun setKfmiopEditedXAxis(axis: Array<Double>?) {
        _kfmiopEditedXAxis.value = axis?.copyOf()
    }

    override fun setKfmiopCalculatedMap(map: Map3d?) {
        _kfmiopCalculatedMap.value = if (map == null) SharedWorkspaceValue.Empty else SharedWorkspaceValue.Available(Map3d(map))
    }

    fun dropKfmiopCalculated(reason: String) {
        _kfmiopCalculatedMap.value = SharedWorkspaceValue.Dropped(reason)
    }
}

/** Pure in-memory [LogSessionRepository] fake with optional suspend gate for race/cancellation tests. */
class FakeLogSessionRepository : LogSessionRepository {

    private val _closedLoopLogs = MutableStateFlow<Map<Me7LogFileContract.Header, List<Double>>>(emptyMap())
    override val closedLoopLogs: StateFlow<Map<Me7LogFileContract.Header, List<Double>>> = _closedLoopLogs.asStateFlow()

    private val _closedLoopProgress = MutableStateFlow<LogLoadProgress?>(null)
    override val closedLoopProgress: StateFlow<LogLoadProgress?> = _closedLoopProgress.asStateFlow()

    private val _openLoopLogs = MutableStateFlow<Map<Me7LogFileContract.Header, List<Double>>>(emptyMap())
    override val openLoopLogs: StateFlow<Map<Me7LogFileContract.Header, List<Double>>> = _openLoopLogs.asStateFlow()

    private val _externalAfrLogs = MutableStateFlow<Map<String, List<Double>>>(emptyMap())
    override val externalAfrLogs: StateFlow<Map<String, List<Double>>> = _externalAfrLogs.asStateFlow()

    private val _kfvpdksdLogs = MutableStateFlow<Map<Me7LogFileContract.Header, List<Double>>?>(null)
    override val kfvpdksdLogs: StateFlow<Map<Me7LogFileContract.Header, List<Double>>?> = _kfvpdksdLogs.asStateFlow()

    var nextClosedLoopOutcome: ClosedLoopLogOutcome = ClosedLoopLogOutcome.Empty("No logs")
    var nextOpenLoopOutcome: OpenLoopLogOutcome = OpenLoopLogOutcome.Empty("No ME7 logs")
    var nextAfrOutcome: AfrLogOutcome = AfrLogOutcome.Empty("No AFR logs")
    var nextFuelTrimOutcome: FuelTrimLogOutcome = FuelTrimLogOutcome.Failed("No logs")
    var nextKfmiopEnvelope: Kfmiop.LoggedEnvelopeSummary? = null
    var nextPlsolLogs: EcuLogAdapter.ParsedPlsolLogs = EcuLogAdapter.ParsedPlsolLogs(
        loadValues = emptyList(),
        pressureValues = emptyList(),
        baroValues = emptyList(),
        throttleValues = emptyList()
    )
    var nextKfvpdksdOutcome: KfvpdksdLogOutcome = KfvpdksdLogOutcome.Empty("No KFVPDKSD logs")
    var nextKfzwKnockOverlay: KfzwKnockOverlayResult? = null
    var nextFkkvsResult: FkkvsAnalysisResult? = null
    var nextPfiSplitLogData: Map<Med17LogFileContract.Header, List<Double>> = emptyMap()
    var nextWdkugdnLogs: ParsedWdkugdnLogs = ParsedWdkugdnLogs()
    var nextAlphaNLogs: Map<Me7LogFileContract.Header, List<Double>> = emptyMap()
    var nextLdrpidLogs: EcuLogAdapter.ParsedLdrpidLogs = EcuLogAdapter.ParsedLdrpidLogs(
        me7FormatValues = emptyMap()
    )
    var nextOptimizerLogs: EcuLogAdapter.ParsedOptimizerLogs = EcuLogAdapter.ParsedOptimizerLogs(
        me7FormatValues = emptyMap()
    )

    var suspendGate: CompletableDeferred<Unit>? = null
    var closedLoopLoadCalls = 0
    var closedLoopClearCalls = 0
    var openLoopLoadCalls = 0
    var openLoopClearCalls = 0
    var afrLoadCalls = 0
    var afrClearCalls = 0
    var fuelTrimLoadCalls = 0
    var envelopeCalls = 0
    var plsolLoadCalls = 0
    var kfvpdksdLoadCalls = 0
    var kfvpdksdClearCalls = 0
    var kfzwKnockCalls = 0
    var fkkvsAnalyzeCalls = 0
    var pfiSplitParseCalls = 0
    var wdkugdnParseCalls = 0
    var alphaNParseCalls = 0
    var ldrpidParseCalls = 0
    var optimizerParseCalls = 0

    override suspend fun loadClosedLoopFiles(
        files: List<File>,
        label: String,
        holder: String
    ): ClosedLoopLogOutcome {
        closedLoopLoadCalls++
        _closedLoopProgress.value = LogLoadProgress(0, files.size)
        try {
            suspendGate?.await()
            val out = nextClosedLoopOutcome
            _closedLoopLogs.value = (out as? ClosedLoopLogOutcome.Loaded)?.data ?: emptyMap()
            return out
        } finally {
            _closedLoopProgress.value = null
        }
    }

    override fun clearClosedLoopLogs() {
        closedLoopClearCalls++
        _closedLoopLogs.value = emptyMap()
        _closedLoopProgress.value = null
    }

    override suspend fun loadOpenLoopFile(file: File): OpenLoopLogOutcome {
        openLoopLoadCalls++
        suspendGate?.await()
        val out = nextOpenLoopOutcome
        _openLoopLogs.value = (out as? OpenLoopLogOutcome.Loaded)?.data ?: emptyMap()
        return out
    }

    override fun clearOpenLoopLogs() {
        openLoopClearCalls++
        _openLoopLogs.value = emptyMap()
    }

    override suspend fun loadAfrFile(file: File): AfrLogOutcome {
        afrLoadCalls++
        suspendGate?.await()
        val out = nextAfrOutcome
        _externalAfrLogs.value = (out as? AfrLogOutcome.Loaded)?.data ?: emptyMap()
        return out
    }

    override fun clearAfrLogs() {
        afrClearCalls++
        _externalAfrLogs.value = emptyMap()
    }

    override fun extractEmbeddedAfr(
        me7Log: Map<Me7LogFileContract.Header, List<Double>>,
        stoichAfr: Double
    ): Map<String, List<Double>> = AfrLogParser.parseMe7Log(me7Log, stoichAfr)

    override suspend fun loadFuelTrimFiles(files: List<File>): FuelTrimLogOutcome {
        fuelTrimLoadCalls++
        suspendGate?.await()
        return nextFuelTrimOutcome
    }

    override suspend fun summarizeKfmiopEnvelope(
        ecuModule: EcuModule,
        files: List<File>,
        normalizedKfmiop: Map3d?
    ): Kfmiop.LoggedEnvelopeSummary? {
        envelopeCalls++
        suspendGate?.await()
        return nextKfmiopEnvelope
    }

    override suspend fun parsePlsolLogs(
        ecuModule: EcuModule,
        files: List<File>,
        label: String,
        carIs5120: Boolean,
        onProgress: (Int, Int) -> Unit
    ): EcuLogAdapter.ParsedPlsolLogs {
        plsolLoadCalls++
        onProgress(0, files.size.coerceAtLeast(1))
        suspendGate?.await()
        onProgress(files.size.coerceAtLeast(1), files.size.coerceAtLeast(1))
        return nextPlsolLogs
    }

    override suspend fun loadKfvpdksdFiles(
        files: List<File>,
        label: String,
        holder: String,
        onProgress: (Int, Int) -> Unit
    ): KfvpdksdLogOutcome {
        kfvpdksdLoadCalls++
        onProgress(0, files.size.coerceAtLeast(1))
        suspendGate?.await()
        onProgress(files.size.coerceAtLeast(1), files.size.coerceAtLeast(1))
        val out = nextKfvpdksdOutcome
        _kfvpdksdLogs.value = (out as? KfvpdksdLogOutcome.Loaded)?.data
        return out
    }

    override fun clearKfvpdksdLogs() {
        kfvpdksdClearCalls++
        _kfvpdksdLogs.value = null
    }

    override suspend fun analyzeKfzwKnockFiles(
        files: List<File>,
        platform: EcuPlatform,
        target: Map3d,
        safetyMarginFactor: Double
    ): KfzwKnockOverlayResult? {
        kfzwKnockCalls++
        suspendGate?.await()
        return nextKfzwKnockOverlay
    }

    override suspend fun analyzeFkkvsFiles(
        files: List<File>,
        baseFkkvs: Map3d,
        minSamplesPerCell: Int,
        trimThresholdPercent: Double,
        dampingFactor: Double
    ): FkkvsAnalysisResult {
        fkkvsAnalyzeCalls++
        suspendGate?.await()
        return nextFkkvsResult ?: FkkvsAnalyzer.analyze(
            samples = emptyList(),
            baseFkkvs = baseFkkvs,
            minSamplesPerCell = minSamplesPerCell,
            trimThresholdPercent = trimThresholdPercent,
            dampingFactor = dampingFactor
        )
    }

    override suspend fun parsePfiSplitFile(file: File): Map<Med17LogFileContract.Header, List<Double>> {
        pfiSplitParseCalls++
        suspendGate?.await()
        return nextPfiSplitLogData
    }

    override suspend fun parseWdkugdnLogs(files: List<File>, camColumn: String): ParsedWdkugdnLogs {
        wdkugdnParseCalls++
        suspendGate?.await()
        return nextWdkugdnLogs
    }

    override suspend fun parseAlphaNLogs(files: List<File>): Map<Me7LogFileContract.Header, List<Double>> {
        alphaNParseCalls++
        suspendGate?.await()
        return nextAlphaNLogs
    }

    override suspend fun parseLdrpidLogs(
        ecuModule: EcuModule,
        files: List<File>,
        label: String,
        emptyMessage: String?,
        kfldimxXSlope: Double?,
        carIs5120: Boolean,
        onProgress: (Int, Int) -> Unit
    ): EcuLogAdapter.ParsedLdrpidLogs {
        ldrpidParseCalls++
        onProgress(0, files.size.coerceAtLeast(1))
        suspendGate?.await()
        onProgress(files.size.coerceAtLeast(1), files.size.coerceAtLeast(1))
        return nextLdrpidLogs
    }

    override suspend fun parseOptimizerLogs(
        ecuModule: EcuModule,
        files: List<File>,
        label: String,
        minThrottleAngle: Double
    ): EcuLogAdapter.ParsedOptimizerLogs {
        optimizerParseCalls++
        suspendGate?.await()
        return nextOptimizerLogs
    }
}

class FakeProjectWorkspaceRepository(
    initial: ProjectWorkspaceState = ProjectWorkspaceState()
) : ProjectWorkspaceRepository {
    private val _state = MutableStateFlow(initial)
    override val state: StateFlow<ProjectWorkspaceState> = _state.asStateFlow()

    var lastXdfDir: String = ""
    var lastBinDir: String = ""
    var lastKpDir: String = ""
    val selectedXdfFiles = mutableListOf<File>()
    val selectedBinFiles = mutableListOf<File>()
    val selectedA2lFiles = mutableListOf<File>()
    val selectedKpFiles = mutableListOf<File>()
    val appliedProfiles = mutableListOf<ConfigurationProfile>()
    val autoAppliedProfiles = mutableListOf<ConfigurationProfile>()
    val addedUserProfiles = mutableListOf<ConfigurationProfile>()
    val savedProfiles = mutableListOf<Pair<ConfigurationProfile, File>>()
    var nextApplyRefusal: String? = null
    var nextLoadedProfile: Result<ConfigurationProfile>? = null
    var nextExportedProfile: ConfigurationProfile? = null
    var nextSaveResult: Result<Unit> = Result.success(Unit)
    val customSetupSlots = mutableMapOf<EcuPlatform, List<SetupMapSlotDescriptor>>()
    val assignedSetupMaps = mutableMapOf<String, TableDefinition>()

    fun setState(next: ProjectWorkspaceState) {
        _state.value = next
    }

    fun updateState(transform: (ProjectWorkspaceState) -> ProjectWorkspaceState) {
        _state.value = transform(_state.value)
    }

    override fun lastXdfDirectory(): String = lastXdfDir
    override fun lastBinDirectory(): String = lastBinDir
    override fun lastKpDirectory(): String = lastKpDir

    override fun selectXdfFile(file: File) {
        selectedXdfFiles += file
        lastXdfDir = file.parent.orEmpty()
        updateState { it.copy(xdfFile = file) }
    }

    override fun selectBinFile(file: File) {
        selectedBinFiles += file
        lastBinDir = file.parent.orEmpty()
        updateState { it.copy(binFile = file) }
    }

    override fun selectA2lFile(file: File) {
        selectedA2lFiles += file
        lastXdfDir = file.parent.orEmpty()
        updateState { it.copy(a2lFile = file) }
    }

    override fun selectKpFile(file: File) {
        selectedKpFiles += file
        lastKpDir = file.parent.orEmpty()
        updateState { it.copy(kpFile = file) }
    }

    override fun setVin(vin: String) {
        updateState { it.copy(openCarVin = vin.trim().uppercase()) }
    }

    override fun setHack5120(enabled: Boolean) {
        updateState { it.copy(openCarHack5120 = enabled) }
    }

    override fun setupSlots(platform: EcuPlatform): List<SetupMapSlotDescriptor> =
        customSetupSlots[platform] ?: EcuModules.forPlatform(platform).mapCatalog.setupSlots.map { slot ->
            SetupMapSlotDescriptor(
                slotId = slot.preference.id,
                title = slot.title,
                isKfzwPrimary = slot.title == "KFZW",
                recommendedPredicate = slot.recommendedPredicate
            )
        }

    override fun selectedSetupMap(
        slotId: String,
        tables: List<Pair<TableDefinition, Map3d>>
    ): Pair<TableDefinition, Map3d>? {
        val def = assignedSetupMaps[slotId] ?: return null
        return tables.firstOrNull { it.first.tableName == def.tableName }
    }

    override fun selectSetupMap(slotId: String, definition: TableDefinition) {
        assignedSetupMaps[slotId] = definition
    }

    override fun configuredMapCount(tables: List<Pair<TableDefinition, Map3d>>): Int =
        assignedSetupMaps.keys.count { selectedSetupMap(it, tables) != null }

    override fun resolveMapRef(
        ref: MapDefinitionRef,
        definitions: List<TableDefinition>
    ): TableDefinition? = definitions.firstOrNull { it.tableName == ref.tableName }

    override fun applyProfileToCar(profile: ConfigurationProfile): String? {
        appliedProfiles += profile
        return nextApplyRefusal
    }

    override fun autoApplyProfile(profile: ConfigurationProfile) {
        autoAppliedProfiles += profile
    }

    override fun loadProfileFromFile(file: File): Result<ConfigurationProfile> =
        nextLoadedProfile ?: Result.failure(IllegalStateException("No fake profile configured"))

    override fun addUserProfile(profile: ConfigurationProfile) {
        addedUserProfiles += profile
        updateState { it.copy(userProfiles = it.userProfiles + profile) }
    }

    override fun exportCurrentProfile(name: String): ConfigurationProfile =
        nextExportedProfile ?: ConfigurationProfile(name = name, ecuPlatform = _state.value.openCarFamily?.name ?: "ME7")

    override fun saveProfileToFile(profile: ConfigurationProfile, file: File): Result<Unit> {
        savedProfiles += profile to file
        return nextSaveResult
    }

    override fun setLogHeader(header: Me7LogFileContract.Header, value: String) {
        updateState { it.copy(logHeaders = it.logHeaders + (header to value)) }
    }
}

class FakeSimulationGateway(
    var runner: (SimulationRunRequest) -> BinComparisonResult = { req -> defaultComparison(req) }
) : SimulationGateway {
    val requests = mutableListOf<SimulationRunRequest>()
    var nextFailure: Throwable? = null

    override fun runComparison(request: SimulationRunRequest): BinComparisonResult {
        requests += request
        nextFailure?.let { throw it }
        return runner(request)
    }

    companion object {
        fun defaultComparison(request: SimulationRunRequest): BinComparisonResult {
            val baseSnap = EcuCalibrationSnapshot(
                label = request.baseChoice?.label ?: "Base BIN",
                platform = request.platform
            )
            val candSnap = EcuCalibrationSnapshot(
                label = request.candidateChoice?.label ?: "Candidate BIN",
                platform = request.platform
            )
            val plant = EnginePlantCalibrator.calibrate(emptyList(), baseSnap)
            val cond = ClosedLoopEngineSimulator.defaultConditionsFor(plant).copy(
                gear = request.gear,
                hardwareInjectorFlowRatio = request.injectorFlowRatio,
                baroMbar = request.baroOverrideMbar ?: 1013.0,
                iatC = request.iatOverrideC ?: 25.0,
                targetLoadOverridePct = request.targetLoadOverridePct
            )
            return ClosedLoopEngineSimulator.compareBins(plant, baseSnap, candSnap, cond)
        }
    }
}

/** Builds an isolated Koin module wiring pure in-memory fakes for fast, zero-IO ViewModel tests. */
fun fakeMxTModule(
    dispatchers: DispatcherProvider,
    calibration: FakeCalibrationRepository = FakeCalibrationRepository(),
    binWriter: FakeBinWriteGateway = FakeBinWriteGateway(),
    settings: FakeCarSettingsRepository = FakeCarSettingsRepository(),
    sharedAxes: FakeSharedAxisWorkspace = FakeSharedAxisWorkspace(),
    workspace: FakeProjectWorkspaceRepository = FakeProjectWorkspaceRepository(),
    simulator: FakeSimulationGateway = FakeSimulationGateway(),
    logsFactory: () -> FakeLogSessionRepository = { FakeLogSessionRepository() }
): Module = module {
    single<DispatcherProvider> { dispatchers }
    single<CalibrationRepository> { calibration }
    single<BinWriteGateway> { binWriter }
    single<CarSettingsRepository> { settings }
    single<SharedAxisWorkspace> { sharedAxes }
    single<ProjectWorkspaceRepository> { workspace }
    single<SimulationGateway> { simulator }

    scope<CarScopeOwner> {
        scoped<LogSessionRepository> { logsFactory() }
        scoped { (carContext: CarContext) ->
            CarSession(
                context = carContext,
                calibration = get(),
                binWriter = get(),
                settings = get(),
                logs = get(),
                sharedAxes = get(),
                workspace = get(),
                simulator = get(),
                dispatchers = get()
            )
        }
        factory { (carContext: CarContext) ->
            ClosedLoopViewModel(session = get { parametersOf(carContext) })
        }
        factory { (carContext: CarContext) ->
            OpenLoopViewModel(session = get { parametersOf(carContext) })
        }
        factory { (carContext: CarContext) ->
            FuelTrimViewModel(session = get { parametersOf(carContext) })
        }
        factory { (carContext: CarContext) ->
            KfmiopViewModel(session = get { parametersOf(carContext) })
        }
        factory { (carContext: CarContext) ->
            KfmirlViewModel(session = get { parametersOf(carContext) })
        }
        factory { (carContext: CarContext) ->
            KfzwopViewModel(session = get { parametersOf(carContext) })
        }
        factory { (carContext: CarContext) ->
            MlhfmViewModel(session = get { parametersOf(carContext) })
        }
        factory { (carContext: CarContext) ->
            PlsolViewModel(session = get { parametersOf(carContext) })
        }
        factory { (carContext: CarContext) ->
            KfvpdksdViewModel(session = get { parametersOf(carContext) })
        }
        factory { (carContext: CarContext) ->
            KfzwViewModel(session = get { parametersOf(carContext) })
        }
        factory { (carContext: CarContext) ->
            KrkteViewModel(session = get { parametersOf(carContext) })
        }
        factory { (carContext: CarContext) ->
            FuelingViewModel(session = get { parametersOf(carContext) })
        }
        factory { (carContext: CarContext) ->
            DualInjectionViewModel(session = get { parametersOf(carContext) })
        }
        factory { (carContext: CarContext) ->
            Me7ProtectionViewModel(session = get { parametersOf(carContext) })
        }
        factory { (carContext: CarContext) ->
            WdkugdnViewModel(session = get { parametersOf(carContext) })
        }
        factory { (carContext: CarContext) ->
            LdrpidViewModel(session = get { parametersOf(carContext) })
        }
        factory { (carContext: CarContext) ->
            ConfigurationViewModel(session = get { parametersOf(carContext) })
        }
        factory { (carContext: CarContext) ->
            SimulatorViewModel(session = get { parametersOf(carContext) })
        }
        factory { (carContext: CarContext) ->
            OptimizerViewModel(session = get { parametersOf(carContext) })
        }
    }
}

internal fun fakeTableDef(
    name: String,
    description: String = name,
    unit: String = "kg/h",
    rows: Int = 4,
    cols: Int = 1,
    xAddress: Int = 0,
    yAddress: Int = 0,
    zAddress: Int = 0,
    xUnit: String = unit,
    yUnit: String = "1/min",
    kpAddressNote: Boolean = false
): TableDefinition {
    fun axis(id: String, count: Int, addr: Int, u: String) = AxisDefinition(
        id = id,
        type = 0,
        address = addr,
        indexCount = count,
        sizeBits = 16,
        rowCount = if (id == "z") rows else 1,
        columnCount = if (id == "z") cols else count,
        unit = u,
        equation = "X",
        varId = "X",
        axisValues = emptyList()
    )
    return TableDefinition(
        tableName = name,
        tableDescription = description,
        xAxis = axis("x", cols, xAddress, xUnit),
        yAxis = axis("y", rows, yAddress, yUnit),
        zAxis = axis("z", rows * cols, zAddress, unit),
        kpAddressNote = kpAddressNote
    )
}
