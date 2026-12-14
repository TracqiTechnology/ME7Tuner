package data.adapter

import data.parser.bin.BinParser
import data.parser.xdf.TableDefinition
import data.preferences.MapPreference
import data.preferences.MapPreferenceManager
import data.preferences.bin.BinFilePreferences
import data.preferences.mlhfm.MlhfmPreferences
import data.preferences.rkw.RkwPreferences
import data.project.CurrentProject
import data.writer.BinWriter
import domain.math.map.Map3d
import domain.port.CalibrationMapSlot
import domain.port.CalibrationRepository
import domain.port.CalibrationState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * Strangler-fig data adapter bridging the legacy global parser/preference singletons
 * ([BinParser], [BinFilePreferences], [MapPreferenceManager], [BinWriter], [CurrentProject])
 * to the pure [CalibrationRepository] domain port.
 *
 * Uses [Dispatchers.Unconfined] for state aggregation so updates are immediately observable
 * without an extra thread hop, preserving synchronous test determinism.
 */
class LegacyCalibrationRepository : CalibrationRepository, Closeable {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val selectionTick = AtomicInteger(0)
    private val _selectionVersion = MutableStateFlow(0)
    private val _state = MutableStateFlow(snapshotNow())

    override val state: StateFlow<CalibrationState> = _state.asStateFlow()

    init {
        // Observe map-slot preference changes (including direct MlhfmPreferences/RkwPreferences edits)
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            merge(
                MapPreferenceManager.changeVersion,
                MlhfmPreferences.mapChanged,
                RkwPreferences.mapChanged
            ).collect {
                _selectionVersion.value = selectionTick.incrementAndGet()
            }
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            combine(
                BinParser.mapList,
                BinFilePreferences.file,
                BinParser.mapSource,
                BinParser.readCommit,
                BinWriter.commitCount
            ) { tables, binFile, mapSource, readCommit, writeCommit ->
                CalibrationState(
                    tables = tables,
                    binFile = binFile,
                    mapSource = mapSource,
                    readCommit = readCommit,
                    writeCommit = writeCommit,
                    mapSelectionVersion = _selectionVersion.value
                )
            }.combine(_selectionVersion) { base, selVer ->
                base.copy(mapSelectionVersion = selVer)
            }.collect { next ->
                _state.value = next
            }
        }
    }

    override fun findMap(slot: CalibrationMapSlot): Pair<TableDefinition, Map3d>? {
        val pref: MapPreference = when (slot) {
            CalibrationMapSlot.MLHFM -> MlhfmPreferences
            CalibrationMapSlot.RKW -> RkwPreferences
        }
        val selected = pref.getSelectedMap() ?: return null
        val tables = _state.value.tables
        return tables.find {
            it.first.tableName == selected.first.tableName &&
                it.first.tableDescription == selected.first.tableDescription &&
                it.first.zAxis.unit == selected.first.zAxis.unit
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
        CurrentProject.store.value.revisionBin(carId, revisionNumber)

    override fun close() {
        scope.cancel()
    }

    private fun snapshotNow(): CalibrationState = CalibrationState(
        tables = BinParser.mapList.value,
        binFile = BinFilePreferences.file.value,
        mapSource = BinParser.mapSource.value,
        readCommit = BinParser.readCommit.value,
        writeCommit = BinWriter.commitCount.value,
        mapSelectionVersion = _selectionVersion.value
    )
}
