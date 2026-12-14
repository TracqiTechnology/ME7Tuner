package di

import data.contract.Me7LogFileContract
import data.contract.Med17LogFileContract
import data.parser.me7log.LogLoadProgress
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.project.CarContext
import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.model.fueltrim.FuelTrimSettings
import domain.port.BinWriteGateway
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.port.CalibrationRepository
import domain.port.CalibrationState
import domain.port.CarSettingsRepository
import domain.port.ClosedLoopFilterSettings
import domain.port.ClosedLoopLogOutcome
import domain.port.DispatcherProvider
import domain.port.FuelTrimLogOutcome
import domain.port.LogSessionRepository
import domain.session.CarSession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import org.koin.core.module.Module
import org.koin.core.parameter.parametersOf
import org.koin.dsl.module
import ui.screens.closedloop.ClosedLoopViewModel
import ui.screens.fueltrim.FuelTrimViewModel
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
}

/** Pure in-memory [CarSettingsRepository] fake (zero `java.util.prefs`). */
class FakeCarSettingsRepository(
    initialClosedLoop: ClosedLoopFilterSettings = ClosedLoopFilterSettings(),
    initialFuelTrim: FuelTrimSettings = FuelTrimSettings()
) : CarSettingsRepository {

    private val _profileVersion = MutableStateFlow(0)
    override val profileVersion: StateFlow<Int> = _profileVersion.asStateFlow()

    private val _closedLoopSettings = MutableStateFlow(initialClosedLoop)
    override val closedLoopSettings: StateFlow<ClosedLoopFilterSettings> = _closedLoopSettings.asStateFlow()

    private val _fuelTrimSettings = MutableStateFlow(initialFuelTrim)
    override val fuelTrimSettings: StateFlow<FuelTrimSettings> = _fuelTrimSettings.asStateFlow()

    override fun loadClosedLoopSettings(): ClosedLoopFilterSettings = _closedLoopSettings.value
    override fun saveClosedLoopSettings(settings: ClosedLoopFilterSettings) {
        _closedLoopSettings.value = settings
    }

    override fun loadFuelTrimSettings(): FuelTrimSettings = _fuelTrimSettings.value
    override fun saveFuelTrimSettings(settings: FuelTrimSettings) {
        _fuelTrimSettings.value = settings
    }

    fun bumpProfileVersion() {
        _profileVersion.update { it + 1 }
    }
}

/** Pure in-memory [LogSessionRepository] fake with optional suspend gate for race/cancellation tests. */
class FakeLogSessionRepository : LogSessionRepository {

    private val _closedLoopLogs = MutableStateFlow<Map<Me7LogFileContract.Header, List<Double>>>(emptyMap())
    override val closedLoopLogs: StateFlow<Map<Me7LogFileContract.Header, List<Double>>> = _closedLoopLogs.asStateFlow()

    private val _closedLoopProgress = MutableStateFlow<LogLoadProgress?>(null)
    override val closedLoopProgress: StateFlow<LogLoadProgress?> = _closedLoopProgress.asStateFlow()

    var nextClosedLoopOutcome: ClosedLoopLogOutcome = ClosedLoopLogOutcome.Empty("No logs")
    var nextFuelTrimOutcome: FuelTrimLogOutcome = FuelTrimLogOutcome.Failed("No logs")
    var suspendGate: CompletableDeferred<Unit>? = null
    var closedLoopLoadCalls = 0
    var closedLoopClearCalls = 0
    var fuelTrimLoadCalls = 0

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

    override suspend fun loadFuelTrimFiles(files: List<File>): FuelTrimLogOutcome {
        fuelTrimLoadCalls++
        suspendGate?.await()
        return nextFuelTrimOutcome
    }
}

/** Builds an isolated Koin module wiring pure in-memory fakes for fast, zero-IO ViewModel tests. */
fun fakeMxTModule(
    dispatchers: DispatcherProvider,
    calibration: FakeCalibrationRepository = FakeCalibrationRepository(),
    binWriter: FakeBinWriteGateway = FakeBinWriteGateway(),
    settings: FakeCarSettingsRepository = FakeCarSettingsRepository(),
    logsFactory: () -> FakeLogSessionRepository = { FakeLogSessionRepository() }
): Module = module {
    single<DispatcherProvider> { dispatchers }
    single<CalibrationRepository> { calibration }
    single<BinWriteGateway> { binWriter }
    single<CarSettingsRepository> { settings }

    scope<CarScopeOwner> {
        scoped<LogSessionRepository> { logsFactory() }
        scoped { (carContext: CarContext) ->
            CarSession(
                context = carContext,
                calibration = get(),
                binWriter = get(),
                settings = get(),
                logs = get(),
                dispatchers = get()
            )
        }
        factory { (carContext: CarContext) ->
            ClosedLoopViewModel(session = get { parametersOf(carContext) })
        }
        factory { (carContext: CarContext) ->
            FuelTrimViewModel(session = get { parametersOf(carContext) })
        }
    }
}

internal fun fakeTableDef(
    name: String,
    description: String = name,
    unit: String = "kg/h",
    rows: Int = 4,
    cols: Int = 1
): TableDefinition {
    fun axis(id: String, count: Int) = AxisDefinition(
        id = id,
        type = 0,
        address = 0,
        indexCount = count,
        sizeBits = 16,
        rowCount = if (id == "z") rows else 1,
        columnCount = if (id == "z") cols else count,
        unit = unit,
        equation = "X",
        varId = "X",
        axisValues = emptyList()
    )
    return TableDefinition(
        tableName = name,
        tableDescription = description,
        xAxis = axis("x", cols),
        yAxis = axis("y", rows),
        zAxis = axis("z", rows * cols)
    )
}
