package data.repository

import data.logger.LogSession
import data.logs.ImportResult
import data.logs.RevisionLogStore
import data.logs.StoredLog
import data.project.Car
import data.project.Revision
import domain.port.CarLogLibraryRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.Closeable
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Pure store-backed [CarLogLibraryRepository] wrapping [RevisionLogStore] and
 * instance-scoped tool log selections (replaces global `ProjectAccess` and `LogChoices`).
 */
class StoreCarLogLibraryRepository(
    private val controller: AppProjectController,
) : CarLogLibraryRepository, Closeable {

    private val logStore: RevisionLogStore get() = controller.logStore
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    private val choices = ConcurrentHashMap<String, CarLogLibraryRepository.ToolLogChoice>()
    private val reloads = ConcurrentHashMap<String, Int>()
    private val choiceTick = AtomicLong(0L)
    private val _changes = MutableStateFlow(logStore.changes.value)

    override val changes: StateFlow<Long> = _changes.asStateFlow()

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            logStore.changes.collect { storeTick ->
                _changes.value = storeTick + choiceTick.get()
            }
        }
    }

    private fun key(carId: String, toolKey: String) = "$carId/$toolKey"

    private fun bump() {
        _changes.value = logStore.changes.value + choiceTick.incrementAndGet()
    }

    override fun listCar(car: Car): Map<Int, List<StoredLog>> = logStore.listCar(car)
    override fun list(carId: String, revision: Int): List<StoredLog> = logStore.list(carId, revision)
    override fun count(carId: String, revision: Int): Int = logStore.count(carId, revision)
    override fun find(carId: String, logId: String): StoredLog? = logStore.find(carId, logId)

    override fun import(car: Car, revision: Int, files: List<File>): List<ImportResult> =
        logStore.import(car, revision, files).also { bump() }

    override fun saveRecording(car: Car, revision: Int, session: LogSession, fileName: String): ImportResult =
        logStore.saveRecording(car, revision, session, fileName).also { bump() }

    override fun onTheCar(car: Car): Revision? =
        car.revisions.firstOrNull { it.onTheCar }

    override fun defaultRevision(car: Car): Revision? =
        car.resolvedActiveRevision()

    override fun getChoice(carId: String, toolKey: String): CarLogLibraryRepository.ToolLogChoice? =
        choices[key(carId, toolKey)]

    override fun setChoice(carId: String, toolKey: String, choice: CarLogLibraryRepository.ToolLogChoice) {
        choices[key(carId, toolKey)] = choice
        bump()
    }

    override fun resetChoice(carId: String, toolKey: String) {
        choices.remove(key(carId, toolKey))
        bump()
    }

    override fun reloadCount(carId: String, toolKey: String): Int =
        reloads[key(carId, toolKey)] ?: 0

    override fun bumpReload(carId: String, toolKey: String) {
        val k = key(carId, toolKey)
        reloads.merge(k, 1, Int::plus)
        bump()
    }

    override fun clearChoices() {
        choices.clear()
        reloads.clear()
        bump()
    }

    override fun close() {
        scope.cancel()
    }
}
