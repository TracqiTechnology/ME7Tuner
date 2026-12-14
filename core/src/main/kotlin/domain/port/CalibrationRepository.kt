package domain.port

import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import kotlinx.coroutines.flow.StateFlow
import java.io.File

/**
 * Logical calibration map slots resolved through [CalibrationRepository] rather than
 * touching global `*Preferences` singletons directly from presentation or domain code.
 */
enum class CalibrationMapSlot {
    MLHFM,
    RKW,
    KFMIOP,
    KFMIRL,
    KFZWOP
}

/**
 * Immutable snapshot of the open car's loaded calibration tables, definitions, BIN file, and
 * parse/write commit counters.
 */
data class CalibrationState(
    val tables: List<Pair<TableDefinition, Map3d>> = emptyList(),
    val tableDefinitions: List<TableDefinition> = emptyList(),
    val binFile: File? = null,
    val mapSource: File? = null,
    val readCommit: Long = 0L,
    val writeCommit: Long = 0L,
    val mapSelectionVersion: Int = 0
) {
    val binLoaded: Boolean get() = binFile != null && binFile.exists() && binFile.isFile
    val isReading: Boolean get() = binLoaded && mapSource != binFile
    val isRereadPending: Boolean get() = readCommit < writeCommit
}

/**
 * Domain port for reading parsed calibration tables, map-slot assignments, and historical
 * revision BIN slices. Implementations live in `data/adapter/` (or in-memory fakes in tests).
 */
interface CalibrationRepository {
    val state: StateFlow<CalibrationState>

    /** Resolve the currently assigned `(TableDefinition, Map3d)` for [slot], or `null` if unassigned/absent. */
    fun findMap(slot: CalibrationMapSlot): Pair<TableDefinition, Map3d>?

    /** Persist a new map [definition] assignment for [slot]. */
    fun selectMap(slot: CalibrationMapSlot, definition: TableDefinition)

    /** Read one or more [definitions] directly from [binFile] without mutating active session state. */
    fun readTablesFromBin(
        binFile: File,
        definitions: List<TableDefinition>
    ): Result<List<Pair<TableDefinition, Map3d>>>

    /** Locate the stored BIN file for [carId]'s [revisionNumber], or `null` if unavailable. */
    fun findRevisionBin(carId: String, revisionNumber: Int): File?
}
