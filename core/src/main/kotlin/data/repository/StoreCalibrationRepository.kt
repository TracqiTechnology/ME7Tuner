package data.repository

import data.parser.a2l.A2lParser
import data.parser.bin.BinParser
import data.parser.csv.WinOlsCsvMapDefinition
import data.parser.csv.WinOlsCsvParser
import data.parser.kp.KpHintParser
import data.parser.kp.KpMapDefinition
import data.parser.kp.KpMapHint
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import data.profile.MapDefinitionRef
import data.project.Car
import data.project.MapAssignment
import domain.math.map.Map3d
import domain.model.calibration.MapSlotResolver
import domain.port.BinWriteGateway
import domain.port.CalibrationMapSlot
import domain.port.CalibrationRepository
import domain.port.CalibrationState
import domain.port.DispatcherProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.util.concurrent.atomic.AtomicInteger

/**
 * Pure store-backed [CalibrationRepository] scoped to one open car (or tracking the active car
 * from [AppProjectController]).
 *
 * Parses XDF, WinOLS CSV, WinOLS KP, A2L, and BIN files strictly through stateless parser methods
 * on a cancellable scope (zero background `XdfParser.init()` / `BinParser.init()` collectors),
 * caches definition parses across BIN edits, and persists map selections + KFZW switch slots
 * synchronously into `Car.setup` in [ProjectStore].
 */
class StoreCalibrationRepository(
    private val controller: AppProjectController,
    private val binWriteGateway: BinWriteGateway,
    private val dispatchers: DispatcherProvider,
    private val pinnedCarId: String? = null,
) : CalibrationRepository, Closeable {

    private data class DefKey(
        val xdfPath: String?,
        val xdfMod: Long,
        val csvPath: String?,
        val csvMod: Long,
        val kpPath: String?,
        val kpMod: Long,
        val a2lPath: String?,
        val a2lMod: Long,
    )

    private data class ParsedDefs(
        val xdfDefs: List<TableDefinition> = emptyList(),
        val xdfError: String? = null,
        val csvDefs: List<WinOlsCsvMapDefinition> = emptyList(),
        val kpHints: List<KpMapHint> = emptyList(),
        val kpDefs: List<KpMapDefinition> = emptyList(),
        val a2lDefs: List<TableDefinition> = emptyList(),
        val a2lCharCount: Int = 0,
        val a2lSourceFile: File? = null,
        val a2lError: String? = null,
        val merged: List<TableDefinition> = emptyList(),
    )

    private val scope = CoroutineScope(SupervisorJob() + dispatchers.io)
    private val observeScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val selectionTick = AtomicInteger(0)
    private val switchTick = AtomicInteger(0)

    private val _state = MutableStateFlow(CalibrationState())
    override val state: StateFlow<CalibrationState> = _state.asStateFlow()

    @Volatile
    private var closed: Boolean = false
    private val parseLock = Any()
    private val parseMutex = Mutex()
    private val parseGeneration = AtomicInteger(0)
    private var lastDefKey: DefKey? = null
    private var cachedDefs: ParsedDefs = ParsedDefs()
    private var lastBinKey: Triple<String?, Long, Long>? = null
    private var cachedTables: List<Pair<TableDefinition, Map3d>> = emptyList()
    private var cachedMapSource: File? = null
    private var cachedReadCommit: Long = 0L
    private var parseJob: Job? = null

    private var lastMapsSnapshot: Map<String, MapAssignment>? = null
    private var lastSwitchSnapshot: List<MapDefinitionRef>? = null

    init {
        observeScope.launch(start = CoroutineStart.UNDISPATCHED) {
            combine(controller.openCar, controller.cars, binWriteGateway.commitCount) { openCar, allCars, writeCommit ->
                val targetCar = if (pinnedCarId != null) {
                    allCars.firstOrNull { it.id == pinnedCarId }
                } else {
                    openCar
                }
                targetCar to writeCommit
            }.collect { (car, writeCommit) ->
                onCarOrCommitChanged(car, writeCommit)
            }
        }
    }

    private fun currentCar(): Car? = if (pinnedCarId != null) {
        controller.cars.value.firstOrNull { it.id == pinnedCarId }
    } else {
        controller.openCar.value
    }

    private fun onCarOrCommitChanged(car: Car?, writeCommit: Long) {
        if (closed) return
        if (car == null) {
            parseGeneration.incrementAndGet()
            synchronized(parseLock) {
                parseJob?.cancel()
                parseJob = null
                lastDefKey = null
                cachedDefs = ParsedDefs()
                lastBinKey = null
                cachedTables = emptyList()
                cachedMapSource = null
                cachedReadCommit = writeCommit
                lastMapsSnapshot = null
                lastSwitchSnapshot = null
            }
            if (!closed) {
                _state.value = CalibrationState(writeCommit = writeCommit, readCommit = writeCommit)
            }
            return
        }

        val mapsChanged = car.setup.maps != lastMapsSnapshot
        val switchChanged = car.setup.kfzwSwitchMaps != lastSwitchSnapshot
        if (mapsChanged) {
            lastMapsSnapshot = car.setup.maps
            selectionTick.incrementAndGet()
        }
        if (switchChanged) {
            lastSwitchSnapshot = car.setup.kfzwSwitchMaps
            switchTick.incrementAndGet()
        }

        val xdfFile = car.definitions.xdf?.takeIf { it.isNotEmpty() }?.let(::File)?.takeIf { it.isFile }
        val csvFile = car.definitions.winOlsCsv?.takeIf { it.isNotEmpty() }?.let(::File)?.takeIf { it.isFile }
        val kpFile = car.definitions.kp?.takeIf { it.isNotEmpty() }?.let(::File)?.takeIf { it.isFile }
        val a2lFile = car.definitions.a2l?.takeIf { it.isNotEmpty() }?.let(::File)?.takeIf { it.isFile }
        val binFile = car.workingBin?.takeIf { it.isNotEmpty() }?.let(::File)

        val defKey = DefKey(
            xdfPath = xdfFile?.absolutePath,
            xdfMod = xdfFile?.lastModified() ?: 0L,
            csvPath = csvFile?.absolutePath,
            csvMod = csvFile?.lastModified() ?: 0L,
            kpPath = kpFile?.absolutePath,
            kpMod = kpFile?.lastModified() ?: 0L,
            a2lPath = a2lFile?.absolutePath,
            a2lMod = a2lFile?.lastModified() ?: 0L,
        )
        val binKey = Triple(
            binFile?.takeIf { it.isFile }?.absolutePath,
            binFile?.takeIf { it.isFile }?.lastModified() ?: 0L,
            writeCommit,
        )

        val needsReparse = synchronized(parseLock) {
            defKey != lastDefKey || binKey != lastBinKey
        }

        if (!needsReparse) {
            publishState(binFile, a2lFile, writeCommit)
            return
        }

        // Publish immediate transition state (so `isReading` / `isRereadPending` accurately reflect in-flight IO)
        publishState(binFile, a2lFile, writeCommit)

        val generation = parseGeneration.incrementAndGet()
        val runParse: () -> Unit = {
            if (!closed && generation == parseGeneration.get()) {
                val defs = synchronized(parseLock) {
                    if (defKey == lastDefKey) cachedDefs else null
                } ?: parseDefinitions(xdfFile, csvFile, kpFile, a2lFile)

                val parsedTables = if (!closed && generation == parseGeneration.get() && binFile != null && binFile.isFile && defs.merged.isNotEmpty()) {
                    runCatching {
                        BinParser.parseToList(ByteArrayInputStream(binFile.readBytes()), defs.merged)
                    }.getOrDefault(emptyList())
                } else {
                    emptyList()
                }

                val snapshot = synchronized(parseLock) {
                    if (closed || generation != parseGeneration.get()) {
                        null
                    } else {
                        lastDefKey = defKey
                        cachedDefs = defs
                        lastBinKey = binKey
                        cachedTables = parsedTables
                        cachedMapSource = if (binFile != null && binFile.isFile) binFile else null
                        cachedReadCommit = writeCommit
                        buildSnapshotLocked(binFile, a2lFile, writeCommit)
                    }
                }
                if (snapshot != null && !closed && generation == parseGeneration.get()) {
                    _state.value = snapshot
                }
            }
        }

        if (dispatchers.io === Dispatchers.Unconfined) {
            runParse()
        } else {
            val prevJob: Job?
            val launched = scope.launch {
                parseMutex.withLock { runParse() }
            }
            prevJob = synchronized(parseLock) {
                if (closed) {
                    launched.cancel()
                    null
                } else {
                    val prev = parseJob
                    parseJob = launched
                    prev
                }
            }
            prevJob?.cancel()
        }
    }

    private fun parseDefinitions(
        xdfFile: File?,
        csvFile: File?,
        kpFile: File?,
        a2lFile: File?,
    ): ParsedDefs {
        var xdfDefs: List<TableDefinition> = emptyList()
        var xdfErr: String? = null
        if (xdfFile != null) {
            runCatching { FileInputStream(xdfFile).use { XdfParser.parseToList(it).second } }
                .onSuccess { xdfDefs = it }
                .onFailure { xdfErr = it.message ?: it.javaClass.simpleName }
        }

        val csvDefs = if (csvFile != null) {
            runCatching { WinOlsCsvParser.parseFile(csvFile) }.getOrDefault(emptyList())
        } else emptyList()

        val (kpHints, kpDefs) = if (kpFile != null) {
            runCatching { KpHintParser.parseFileFull(kpFile) }.getOrDefault(emptyList<KpMapHint>() to emptyList())
        } else emptyList<KpMapHint>() to emptyList()

        var a2lDefs: List<TableDefinition> = emptyList()
        var a2lCount = 0
        var a2lErr: String? = null
        var a2lSrc: File? = null
        if (a2lFile != null) {
            runCatching { A2lParser.parse(a2lFile) }
                .onSuccess { parsed ->
                    a2lDefs = parsed.toTableDefinitions()
                    a2lCount = parsed.characteristics.size
                    a2lSrc = a2lFile
                }
                .onFailure { a2lErr = it.message ?: it.javaClass.simpleName }
        }

        val merged = BinParser.mergeDefinitions(xdfDefs, csvDefs, kpDefs, a2lDefs)
        return ParsedDefs(
            xdfDefs = xdfDefs,
            xdfError = xdfErr,
            csvDefs = csvDefs,
            kpHints = kpHints,
            kpDefs = kpDefs,
            a2lDefs = a2lDefs,
            a2lCharCount = a2lCount,
            a2lSourceFile = a2lSrc,
            a2lError = a2lErr,
            merged = merged,
        )
    }

    private fun buildSnapshotLocked(binFile: File?, a2lFile: File?, writeCommit: Long): CalibrationState =
        CalibrationState(
            tables = cachedTables,
            tableDefinitions = cachedDefs.merged,
            binFile = binFile,
            mapSource = cachedMapSource,
            readCommit = cachedReadCommit,
            writeCommit = writeCommit,
            mapSelectionVersion = selectionTick.get(),
            switchMapsVersion = switchTick.get(),
            kpHints = cachedDefs.kpHints,
            kpDefinitions = cachedDefs.kpDefs,
            csvDefinitions = cachedDefs.csvDefs,
            a2lDefinitions = cachedDefs.a2lDefs,
            a2lCharacteristicCount = cachedDefs.a2lCharCount,
            a2lFile = a2lFile,
            a2lDefinitionsSourceFile = cachedDefs.a2lSourceFile,
            a2lParseError = cachedDefs.a2lError,
            xdfDefinitions = cachedDefs.xdfDefs,
            xdfParseError = cachedDefs.xdfError,
        )

    private fun publishState(binFile: File?, a2lFile: File?, writeCommit: Long) {
        if (closed) return
        val snapshot = synchronized(parseLock) {
            if (closed) return
            buildSnapshotLocked(binFile, a2lFile, writeCommit)
        }
        if (!closed) {
            _state.value = snapshot
        }
    }

    override fun findMap(slot: CalibrationMapSlot): Pair<TableDefinition, Map3d>? =
        findMapByStorageKey(slot.storageKey)

    fun findMapByStorageKey(storageKey: String, tables: List<Pair<TableDefinition, Map3d>> = _state.value.tables): Pair<TableDefinition, Map3d>? {
        val car = currentCar() ?: return null
        return MapSlotResolver.resolve(car.setup.maps[storageKey], tables)
    }

    override fun selectMap(slot: CalibrationMapSlot, definition: TableDefinition) {
        selectMapByStorageKey(slot.storageKey, definition)
    }

    fun selectMapByStorageKey(storageKey: String, definition: TableDefinition) {
        val car = currentCar() ?: return
        val assignment = MapAssignment(
            title = definition.tableName,
            description = definition.tableDescription,
            unit = definition.zAxis.unit,
        )
        controller.updateCarSetup(car.id) { setup ->
            setup.copy(maps = setup.maps + (storageKey to assignment))
        }
    }

    override fun selectedMapAssignments(): Map<String, MapAssignment> =
        currentCar()?.setup?.maps.orEmpty()

    override fun kfzwSwitchMapCount(): Int =
        currentCar()?.setup?.kfzwSwitchMaps?.size ?: 0

    override fun kfzwSwitchMaps(): List<Pair<Int, Pair<TableDefinition, Map3d>?>> {
        val car = currentCar() ?: return emptyList()
        val tables = _state.value.tables
        return car.setup.kfzwSwitchMaps.mapIndexed { idx, ref ->
            idx to MapSlotResolver.resolve(MapAssignment(ref.tableName, ref.tableDescription, ref.unit), tables)
        }
    }

    override fun addKfzwSwitchMap(definition: TableDefinition) {
        val car = currentCar() ?: return
        val ref = MapDefinitionRef(definition.tableName, definition.tableDescription, definition.zAxis.unit)
        controller.updateCarSetup(car.id) { setup ->
            setup.copy(kfzwSwitchMaps = setup.kfzwSwitchMaps + ref)
        }
    }

    override fun removeKfzwSwitchMap(index: Int) {
        val car = currentCar() ?: return
        controller.updateCarSetup(car.id) { setup ->
            if (index !in setup.kfzwSwitchMaps.indices) setup
            else setup.copy(kfzwSwitchMaps = setup.kfzwSwitchMaps.filterIndexed { i, _ -> i != index })
        }
    }

    override fun replaceAllKfzwSwitchMaps(definitions: List<TableDefinition>) {
        val car = currentCar() ?: return
        val refs = definitions.map { MapDefinitionRef(it.tableName, it.tableDescription, it.zAxis.unit) }
        controller.updateCarSetup(car.id) { setup ->
            setup.copy(kfzwSwitchMaps = refs)
        }
    }

    override fun readTablesFromBin(
        binFile: File,
        definitions: List<TableDefinition>
    ): Result<List<Pair<TableDefinition, Map3d>>> = runCatching {
        if (!binFile.isFile) error("BIN file not found: ${binFile.path}")
        BinParser.parseToList(ByteArrayInputStream(binFile.readBytes()), definitions)
    }

    override fun findRevisionBin(carId: String, revisionNumber: Int): File? =
        controller.revisionBin(carId, revisionNumber)

    override fun close() {
        closed = true
        parseGeneration.incrementAndGet()
        synchronized(parseLock) { parseJob = null }
        val jobsToJoin = scope.coroutineContext[Job]?.children?.toList().orEmpty()
        observeScope.cancel()
        scope.cancel()
        if (jobsToJoin.isNotEmpty()) {
            runBlocking { jobsToJoin.forEach { runCatching { it.cancelAndJoin() } } }
        }
    }
}
