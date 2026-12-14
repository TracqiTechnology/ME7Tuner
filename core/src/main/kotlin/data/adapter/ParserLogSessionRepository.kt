package data.adapter

import data.contract.Me7LogFileContract
import data.contract.Med17LogFileContract
import data.parser.me7log.ClosedLoopLogParser
import data.parser.me7log.LogLoadProgress
import data.parser.me7log.Me7LogParser
import data.parser.med17log.Med17LogParser
import domain.model.fueltrim.FuelTrimAnalyzer
import domain.port.ClosedLoopLogOutcome
import domain.port.DispatcherProvider
import domain.port.FuelTrimLogOutcome
import domain.port.LogSessionRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/**
 * Per-car [LogSessionRepository] implementation wrapping [Me7LogParser] and [Med17LogParser]
 * with structured coroutine cancellation and generation guards.
 *
 * Also mirrors legacy [ClosedLoopLogParser] emissions so existing tests and tools that
 * interact with [ClosedLoopLogParser] directly remain 100% compatible during migration.
 */
class ParserLogSessionRepository(
    private val dispatchers: DispatcherProvider
) : LogSessionRepository, Closeable {

    private val scope = CoroutineScope(SupervisorJob() + dispatchers.default)
    private val closedLoopGeneration = AtomicLong(0L)

    private val _closedLoopLogs = MutableStateFlow<Map<Me7LogFileContract.Header, List<Double>>>(emptyMap())
    override val closedLoopLogs: StateFlow<Map<Me7LogFileContract.Header, List<Double>>> = _closedLoopLogs.asStateFlow()

    private val _closedLoopProgress = MutableStateFlow<LogLoadProgress?>(null)
    override val closedLoopProgress: StateFlow<LogLoadProgress?> = _closedLoopProgress.asStateFlow()

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            ClosedLoopLogParser.logs.collect { emitted ->
                _closedLoopLogs.value = emitted
            }
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            ClosedLoopLogParser.progress.collect { prog ->
                _closedLoopProgress.value = prog
            }
        }
    }

    override suspend fun loadClosedLoopFiles(
        files: List<File>,
        label: String,
        holder: String
    ): ClosedLoopLogOutcome {
        val gen = closedLoopGeneration.incrementAndGet()
        _closedLoopProgress.value = LogLoadProgress(0, 0)
        return try {
            withContext(dispatchers.io) {
                val parser = Me7LogParser()
                val logMap = parser.parseLogFiles(Me7LogParser.LogType.CLOSED_LOOP, files) { loaded, total ->
                    if (gen == closedLoopGeneration.get()) {
                        _closedLoopProgress.value = LogLoadProgress(loaded, total)
                    }
                }
                if (gen != closedLoopGeneration.get()) {
                    throw CancellationException("Superseded closed-loop log load")
                }
                if (logMap[Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER].isNullOrEmpty()) {
                    _closedLoopLogs.value = emptyMap()
                    ClosedLoopLogOutcome.Empty(
                        noClosedLoopDataReason(label, holder, files.isEmpty(), parser.filesWithoutColumns)
                    )
                } else {
                    _closedLoopLogs.value = logMap
                    ClosedLoopLogOutcome.Loaded(logMap)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (gen == closedLoopGeneration.get()) {
                _closedLoopLogs.value = emptyMap()
            }
            ClosedLoopLogOutcome.Empty("No usable log data in $label: ${e.message ?: e.javaClass.simpleName}")
        } finally {
            if (gen == closedLoopGeneration.get()) {
                _closedLoopProgress.value = null
            }
        }
    }

    override fun clearClosedLoopLogs() {
        closedLoopGeneration.incrementAndGet()
        _closedLoopProgress.value = null
        _closedLoopLogs.value = emptyMap()
        ClosedLoopLogParser.clear()
    }

    override suspend fun loadFuelTrimFiles(files: List<File>): FuelTrimLogOutcome =
        withContext(dispatchers.io) {
            try {
                val parser = Med17LogParser()
                val parsedLogs = mutableListOf<Map<Med17LogFileContract.Header, List<Double>>>()
                val skipped = mutableListOf<Pair<String, String>>()
                for (file in files) {
                    try {
                        parsedLogs.add(parser.parseLogFile(Med17LogParser.LogType.FUEL_TRIM, file))
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        skipped.add(file.name to (e.message ?: e::class.simpleName ?: "unreadable"))
                    }
                }
                if (parsedLogs.isEmpty()) {
                    val reason = skipped.joinToString("; ") { "${it.first}: ${it.second}" }
                        .ifEmpty { "No log files to read" }
                    FuelTrimLogOutcome.Failed(reason)
                } else {
                    val merged = FuelTrimAnalyzer.mergeAlignedLogs(parsedLogs)
                    FuelTrimLogOutcome.Loaded(
                        mergedData = merged,
                        loadedCount = parsedLogs.size,
                        skipped = skipped
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                FuelTrimLogOutcome.Failed(e.message ?: e.javaClass.simpleName)
            }
        }

    override fun close() {
        closedLoopGeneration.incrementAndGet()
        scope.cancel()
    }

    private fun noClosedLoopDataReason(
        source: String,
        holder: String,
        noFiles: Boolean,
        lacking: Map<String, List<Me7LogFileContract.Header>>
    ): String {
        if (noFiles) return "No usable log data in $source: $holder holds no files."
        if (lacking.isEmpty()) return "No usable log data in $source: no file there has a data row that can be read."
        val detail = lacking.entries.take(3).joinToString(" ") { (file, missing) ->
            "$file lacks ${missing.joinToString { it.header }}."
        } + if (lacking.size > 3) " ${lacking.size - 3} more files lack columns." else ""
        return "No usable log data in $source. $detail Column names are set in Configuration → Log Headers."
    }
}
