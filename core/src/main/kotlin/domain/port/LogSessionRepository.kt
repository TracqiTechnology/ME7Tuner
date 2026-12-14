package domain.port

import data.contract.Me7LogFileContract
import data.contract.Med17LogFileContract
import data.parser.me7log.LogLoadProgress
import kotlinx.coroutines.flow.StateFlow
import java.io.File

/**
 * Domain outcome of loading ME7/Motronic closed-loop log files.
 */
sealed interface ClosedLoopLogOutcome {
    data class Loaded(val data: Map<Me7LogFileContract.Header, List<Double>>) : ClosedLoopLogOutcome
    data class Empty(val reason: String) : ClosedLoopLogOutcome
}

/**
 * Domain outcome of loading and aligning MED17 DS1 fuel-trim log files.
 */
sealed interface FuelTrimLogOutcome {
    data class Loaded(
        val mergedData: Map<Med17LogFileContract.Header, List<Double>>,
        val loadedCount: Int,
        val skipped: List<Pair<String, String>>
    ) : FuelTrimLogOutcome

    data class Failed(val message: String) : FuelTrimLogOutcome
}

/**
 * Domain port for loading and streaming calibration logs inside a car session, replacing
 * direct access to global `*LogParser` singletons in presentation code.
 */
interface LogSessionRepository {
    val closedLoopLogs: StateFlow<Map<Me7LogFileContract.Header, List<Double>>>
    val closedLoopProgress: StateFlow<LogLoadProgress?>

    suspend fun loadClosedLoopFiles(
        files: List<File>,
        label: String,
        holder: String = "it"
    ): ClosedLoopLogOutcome

    fun clearClosedLoopLogs()

    suspend fun loadFuelTrimFiles(files: List<File>): FuelTrimLogOutcome
}
