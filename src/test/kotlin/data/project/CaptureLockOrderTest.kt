package data.project

import data.model.EcuPlatform
import data.repository.AppProjectController
import data.repository.StoreCarSettingsRepository
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * A numeric setting persists off the UI thread while the UI thread is inside the UI dispatcher
 * (Compose's FlushCoroutineDispatcher runs resumed collectors under a lock): persisting the car
 * publishes to `store.cars` / `controller.openCar`, resuming a collector that needs `uiLock`.
 * Meanwhile the UI thread, holding `uiLock`, also mutates or reads through [AppProjectController].
 * Persisting must not hold a lock the UI thread asks for while publishing to StateFlow collectors
 * that need `uiLock` (AB-BA deadlock).
 */
class CaptureLockOrderTest {

    private lateinit var root: File
    private lateinit var store: ProjectStore
    private lateinit var controller: AppProjectController
    private lateinit var settings: StoreCarSettingsRepository
    private lateinit var carId: String
    private var boostBefore = 0.0

    @BeforeEach
    fun openCar() {
        root = Files.createTempDirectory("capture_lock_order_").toFile()
        store = ProjectStore(File(root, "store"))
        controller = AppProjectController(store)
        settings = StoreCarSettingsRepository(controller)
        val customer = store.addCustomer("You")
        val stock = File(root, "stock.bin").apply { writeBytes(ByteArray(64) { it.toByte() }) }
        carId = store.createCar(
            customer.id, "Car", EcuPlatform.ME7, stock, CarDefinitions(), profileName = null, partNumber = null,
        ).id
        controller.openCar(carId)
        boostBefore = settings.loadKfmiopSettings().maxBoostPressure
    }

    @AfterEach
    fun close() {
        // A deadlocked run may hold a controller/store lock: clean up on a daemon thread with timeout.
        val cleanup = Thread({
            settings.close()
            controller.close()
        }, "test-cleanup").apply { isDaemon = true; start() }
        cleanup.join(5_000)
        root.walkBottomUp().forEach { it.setWritable(true); it.delete() }
    }

    /**
     * Runs resumed collector work under [uiLock], as Compose's FlushCoroutineDispatcher does,
     * on whatever thread resumed the collector. Gives up after [GIVE_UP_SECONDS] so a deadlock
     * unwinds cleanly rather than hanging the test JVM.
     */
    private class UiDispatcher(private val uiLock: ReentrantLock) : CoroutineDispatcher() {
        @Volatile private var workerThread: Thread? = null
        @Volatile private var workerArrival: CountDownLatch? = null

        fun armWorkerArrival(thread: Thread): CountDownLatch {
            workerThread = thread
            return CountDownLatch(1).also { workerArrival = it }
        }

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            if (Thread.currentThread() === workerThread) workerArrival?.countDown()
            check(uiLock.tryLock(GIVE_UP_SECONDS, TimeUnit.SECONDS)) { "the UI dispatcher's lock was never released" }
            try { block.run() } finally { uiLock.unlock() }
        }
    }

    @Test
    fun `a settings save off the UI thread does not deadlock with a UI thread calling AppProjectController inside the UI dispatcher`() {
        val uiLock = ReentrantLock()
        val dispatcher = UiDispatcher(uiLock)
        val scope = CoroutineScope(SupervisorJob() + dispatcher)
        val seen = CountDownLatch(1)
        val collector: Job = scope.launch { store.cars.collect { seen.countDown() } }
        var ui: Thread? = null
        var worker: Thread? = null
        try {
            assertTrue(seen.await(10, TimeUnit.SECONDS), "the UI collector started")

            val typed = boostBefore + 123.0
            val uiHoldingLock = CountDownLatch(1)
            val uiFinished = CountDownLatch(1)
            val workerFinished = CountDownLatch(1)
            val uiFailure = AtomicReference<Throwable?>()
            val workerFailure = AtomicReference<Throwable?>()

            val workerStarted = CountDownLatch(1)
            worker = Thread({
                try {
                    workerStarted.countDown()
                    assertTrue(uiHoldingLock.await(SETUP_SECONDS, TimeUnit.SECONDS), "UI thread acquired uiLock")
                    // Persisting settings updates store.cars, which resumes the UI collector on UiDispatcher.
                    settings.saveKfmiopSettings(settings.loadKfmiopSettings().copy(maxBoostPressure = typed))
                } catch (t: Throwable) {
                    workerFailure.set(t)
                } finally {
                    workerFinished.countDown()
                }
            }, "test-worker").apply { isDaemon = true }

            val reachedDispatcher = dispatcher.armWorkerArrival(worker)
            worker.start()
            assertTrue(workerStarted.await(5, TimeUnit.SECONDS), "worker thread started")

            ui = Thread({
                try {
                    uiLock.lock()
                    try {
                        uiHoldingLock.countDown()
                        val arrived = reachedDispatcher.await(SETUP_SECONDS, TimeUnit.SECONDS)
                        check(arrived) { "the worker save never reached the UI dispatcher within ${SETUP_SECONDS}s" }
                        // The UI work in this dispatcher turn also invokes AppProjectController (e.g., autoApplyProfile / setup update).
                        controller.updateOpenCarSetup { it }
                    } finally {
                        uiLock.unlock()
                    }
                } catch (t: Throwable) {
                    uiFailure.set(t)
                } finally {
                    uiFinished.countDown()
                }
            }, "test-ui").apply { isDaemon = true; start() }

            val completed = uiFinished.await(DEADLOCK_SECONDS, TimeUnit.SECONDS)
            assertTrue(completed, "the UI thread and off-UI settings save deadlocked:\n${threadStates()}")
            uiFailure.get()?.let { fail(it.message ?: it.toString(), it) }
            assertTrue(workerFinished.await(10, TimeUnit.SECONDS), "worker save completed after uiLock released")
            workerFailure.get()?.let { fail(it.message ?: it.toString(), it) }

            assertEquals(
                typed,
                store.cars.value.single { it.id == carId }.setup.settings?.kfmiop?.maxBoostPressure,
                "the car's record has the typed max boost",
            )
            assertEquals(
                typed,
                ProjectStore(File(root, "store")).cars.value.single { it.id == carId }.setup.settings?.kfmiop?.maxBoostPressure,
                "car.json on disk has the typed max boost",
            )
        } finally {
            collector.cancel()
            scope.cancel()
            ui?.join(5_000)
            worker?.join(5_000)
        }
    }

    private companion object {
        const val SETUP_SECONDS = 5L
        const val DEADLOCK_SECONDS = 5L
        const val GIVE_UP_SECONDS = 8L
    }

    private fun threadStates(): String =
        Thread.getAllStackTraces().entries
            .filter { (t, _) -> t.name == "test-ui" || t.name == "test-worker" }
            .joinToString("\n") { (t, s) ->
                "${t.name} ${t.state}: " + s.take(8).joinToString(" <- ") { "${it.className}.${it.methodName}" }
            }
}
