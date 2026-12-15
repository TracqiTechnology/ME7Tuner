package domain.port

import data.logger.LogSession
import data.logger.LoggerManager
import data.logger.LoggerStatus
import data.logs.ImportResult
import data.logs.RevisionLogStore
import data.project.Car
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.Closeable
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.IdentityHashMap
import java.util.Locale

/** What happened to the last recording: nothing yet, saved into a revision, or not saved. */
sealed interface RecordingSaveStatus {
    data object None : RecordingSaveStatus
    data class Saved(val revision: Int, val fileName: String) : RecordingSaveStatus
    data class Failed(val revision: Int?, val reason: String) : RecordingSaveStatus
}

/**
 * App-scoped coordinator that owns:
 * 1. Per-car persistent [LoggerManager] instances (so leaving the Logger screen does not drop
 *    an active connection or recording).
 * 2. Background recording watches that freeze the destination revision when logging starts and
 *    persist the completed recording through [CarLogLibraryRepository] even after the user
 *    navigates away from Logger.
 * 3. The recording guard preventing app quit or car/customer switching while a recording is active.
 *
 * Replaces the global `LoggerHolder`, `LoggerRecorder`, and `RecordingGuard` singletons.
 */
class RecordingCoordinator(
    private val projects: AppProjectRepository,
    private val logs: CarLogLibraryRepository,
    private val dispatchers: DispatcherProvider,
) : Closeable {

    enum class Phase { IDLE, RECORDING, SAVING }

    enum class Reason { QUIT, SWITCH }

    /** Where a recording goes: the car as it was and the revision on it when the recording started. */
    data class Target(val car: Car, val revision: Int)

    class Pending(val reason: Reason, val action: () -> Unit)

    inner class Watch internal constructor(
        val logger: LoggerManager,
        @Volatile var car: Car,
    ) {
        private val _phase = MutableStateFlow(Phase.IDLE)
        val phase: StateFlow<Phase> = _phase.asStateFlow()

        private val _save = MutableStateFlow<RecordingSaveStatus>(RecordingSaveStatus.None)
        val save: StateFlow<RecordingSaveStatus> = _save.asStateFlow()

        private val _target = MutableStateFlow<Target?>(null)
        val target: StateFlow<Target?> = _target.asStateFlow()

        @Volatile private var pendingTarget: Target? = null
        @Volatile private var lastRecording: LogSession? = null
        internal var job: Job? = null

        /** Freezes the destination at Start: the revision on the car right now. */
        fun begin(car: Car) {
            this.car = car
            pendingTarget = freeze(car)
        }

        /** Saves the last recording again after a failed save, into the same revision. */
        fun retry() {
            val recording = lastRecording ?: return
            if (_phase.value != Phase.IDLE) return
            scope.launch { persist(recording) }
        }

        internal suspend fun onStatus(status: LoggerStatus) {
            if (status == LoggerStatus.LOGGING) {
                if (_phase.value == Phase.IDLE) {
                    _save.value = RecordingSaveStatus.None
                    _target.value = pendingTarget ?: freeze(car)
                    pendingTarget = null
                    _phase.value = Phase.RECORDING
                }
            } else if (_phase.value == Phase.RECORDING) {
                val recording = logger.session.value
                if (recording != null && recording.sampleCount > 0) {
                    lastRecording = recording
                    persist(recording)
                } else {
                    _phase.value = Phase.IDLE
                }
            }
        }

        private suspend fun persist(recording: LogSession) {
            val saving = _target.value
            _phase.value = Phase.SAVING
            _save.value = if (saving == null) {
                RecordingSaveStatus.Failed(null, "no revision was on the car when the recording started")
            } else {
                val name = "mxt_log_" + Instant.ofEpochMilli(recording.startTime)
                    .atZone(ZoneId.systemDefault())
                    .format(DateTimeFormatter.ofPattern("yyyyMMdd_HHmmss", Locale.ROOT)) + ".csv"
                val result = withContext(dispatchers.io) {
                    logs.saveRecording(saving.car, saving.revision, recording, name)
                }
                when (result) {
                    is ImportResult.Imported -> RecordingSaveStatus.Saved(saving.revision, result.log.name)
                    is ImportResult.AlreadyIn -> RecordingSaveStatus.Saved(result.revision, result.log.name)
                    is ImportResult.Refused -> RecordingSaveStatus.Failed(saving.revision, result.reason)
                    is ImportResult.Failed -> RecordingSaveStatus.Failed(saving.revision, result.reason)
                }
            }
            _phase.value = Phase.IDLE
        }

        /** True while the logger records or the recording is being written. */
        val busy: Boolean get() = _phase.value != Phase.IDLE || logger.status.value == LoggerStatus.LOGGING
    }

    private val scope = CoroutineScope(SupervisorJob() + dispatchers.default)
    private val managers = mutableMapOf<String, LoggerManager>()
    private val watches = IdentityHashMap<LoggerManager, Watch>()

    private val _pending = MutableStateFlow<Pending?>(null)
    val pending: StateFlow<Pending?> = _pending.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    @Synchronized
    fun getOrCreateLogger(key: String, create: () -> LoggerManager): LoggerManager =
        managers.getOrPut(key, create)

    @Synchronized
    fun allLoggers(): List<LoggerManager> = managers.values.toList()

    @Synchronized
    fun clearLoggers() {
        managers.clear()
    }

    private fun freeze(car: Car): Target? {
        val current = projects.openCar.value?.takeIf { it.id == car.id } ?: car
        if (current.revisions.isEmpty()) return Target(current, RevisionLogStore.UNASSIGNED_REVISION)
        return logs.onTheCar(current)?.let { Target(current, it.number) }
    }

    /** The watch of [logger] for [car]; started on first use and kept after the screen that asked is gone. */
    @Synchronized
    fun watch(logger: LoggerManager, car: Car): Watch {
        val existing = watches[logger]
        if (existing != null) {
            existing.car = car
            return existing
        }
        val watch = Watch(logger, car)
        watches[logger] = watch
        watch.job = scope.launch { logger.status.collect { watch.onStatus(it) } }
        return watch
    }

    /** The loggers that record or are saving a recording now. */
    @Synchronized
    fun active(): List<Watch> = watches.values.filter { it.busy }

    /**
     * Stops every recording and waits until each is written. Null when everything is saved, else the
     * reason one is not (the recording stays in memory, its Retry is on the Logger screen).
     */
    suspend fun stopAndSaveAll(): String? {
        for (watch in active()) {
            if (watch.logger.status.value == LoggerStatus.LOGGING) {
                if (watch.phase.value == Phase.IDLE) {
                    watch.onStatus(LoggerStatus.LOGGING)
                }
                watch.logger.stopLogging()
            }
            val settled = withTimeoutOrNull(30_000) { watch.phase.first { it == Phase.IDLE } }
            if (settled == null) return "the recording did not finish writing"
            (watch.save.value as? RecordingSaveStatus.Failed)?.let { return it.reason }
        }
        return null
    }

    /** Disconnects every logger this coordinator started so native ports / ME7Logger.exe do not outlive it. */
    suspend fun disconnectAll() {
        val loggers = synchronized(this) { watches.keys.toList() + managers.values.toList() }
        for (logger in loggers.distinct()) {
            runCatching { withTimeoutOrNull(5_000) { logger.disconnect() } }
        }
    }

    /** Runs [action] now when nothing records, else opens the guard dialog first. */
    fun request(reason: Reason, action: () -> Unit) {
        if (active().isEmpty()) {
            if (reason == Reason.QUIT) runBlocking { disconnectAll() }
            action()
        } else {
            _error.value = null
            _pending.value = Pending(reason, action)
        }
    }

    suspend fun stopAndSave(pending: Pending) {
        val failure = stopAndSaveAll()
        if (failure != null) {
            _error.value = failure
            return
        }
        leave(pending)
    }

    suspend fun leave(pending: Pending) {
        disconnectAll()
        _pending.value = null
        _error.value = null
        pending.action()
    }

    fun keepRecording() {
        _pending.value = null
        _error.value = null
    }

    /** Forgets every watch and cached logger; tests start each session clean. */
    @Synchronized
    fun reset() {
        watches.values.forEach { it.job?.cancel() }
        watches.clear()
        managers.clear()
        _pending.value = null
        _error.value = null
    }

    override fun close() {
        reset()
        scope.cancel()
    }
}
