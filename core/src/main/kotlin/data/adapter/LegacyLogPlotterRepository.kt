package data.adapter

import data.logs.ProjectAccess
import data.logs.StoredLog
import data.project.Car
import data.project.CurrentProject
import domain.model.logplotter.AggregateSetAnalyzer
import domain.model.logplotter.LogTable
import domain.model.logplotter.UniversalLogLoader
import domain.port.LogPlotterRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import java.io.Closeable
import java.io.File
import java.util.concurrent.atomic.AtomicLong

/**
 * Production [LogPlotterRepository] bridging [CurrentProject.store], [ProjectAccess.logs],
 * [UniversalLogLoader], and [AggregateSetAnalyzer] with synchronous `Dispatchers.Unconfined`
 * change notifications.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LegacyLogPlotterRepository : LogPlotterRepository, Closeable {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val tick = AtomicLong(0L)
    private val _changes = MutableStateFlow(0L)
    override val changes: StateFlow<Long> = _changes.asStateFlow()

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            merge(
                CurrentProject.store.flatMapLatest { it.cars },
                CurrentProject.store.flatMapLatest { ProjectAccess.logs().changes }
            ).collect {
                _changes.value = tick.incrementAndGet()
            }
        }
    }

    override fun allCars(): List<Car> = CurrentProject.store.value.cars.value

    override fun listCarLogs(car: Car): Map<Int, List<StoredLog>> =
        ProjectAccess.logs().listCar(car)

    override fun listRevisionLogs(carId: String, revision: Int): List<StoredLog> =
        ProjectAccess.logs().list(carId, revision)

    override fun loadLogTable(
        file: File,
        id: String,
        label: String,
        revision: Int?,
        hack5120: Boolean
    ): LogTable? = runCatching {
        UniversalLogLoader.load(file, id, label, revision, hack5120)
    }.getOrNull()?.takeIf { it.rowCount > 0 }

    override fun scanLogFilesInFolder(folder: File): List<File> =
        AggregateSetAnalyzer.scanLogFilesInFolder(folder)

    override fun close() {
        scope.cancel()
    }
}
