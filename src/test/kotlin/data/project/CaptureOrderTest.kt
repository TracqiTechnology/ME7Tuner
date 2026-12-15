package data.project

import data.model.EcuPlatform
import data.repository.AppProjectController
import data.repository.StoreCarSettingsRepository
import domain.port.KfmiopSettings
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * #249: Setup mutations persist synchronously into [ProjectStore] in call order with zero
 * asynchronous preference-capture race. A newer Setup change cannot be overwritten by an older
 * one, sequential changes keep the latest state on disk, and switching cars immediately after
 * editing preserves each car's exact definitions and settings.
 */
class CaptureOrderTest {

    private lateinit var root: File
    private lateinit var store: ProjectStore
    private lateinit var controller: AppProjectController
    private lateinit var settings: StoreCarSettingsRepository
    private lateinit var carId: String
    private lateinit var secondCarId: String
    private lateinit var oldXdf: File
    private lateinit var newXdf: File

    private val oldXdfFixture = File("example/me7/xdf/8D0907551M-20190711.xdf")
    private val newXdfFixture = File("example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf")

    @BeforeEach
    fun openCar() {
        assertTrue(oldXdfFixture.isFile, "ME7 2019 XDF fixture missing: ${oldXdfFixture.absolutePath}")
        assertTrue(newXdfFixture.isFile, "ME7 2017 XDF fixture missing: ${newXdfFixture.absolutePath}")
        root = Files.createTempDirectory("capture_order_").toFile()
        oldXdf = File(root, "old.xdf").also { oldXdfFixture.copyTo(it, overwrite = true) }
        newXdf = File(root, "new.xdf").also { newXdfFixture.copyTo(it, overwrite = true) }
        store = ProjectStore(File(root, "store"))
        controller = AppProjectController(store)
        settings = StoreCarSettingsRepository(controller)
        val customer = store.addCustomer("You")
        val stock = File(root, "stock.bin").apply { writeBytes(ByteArray(64) { it.toByte() }) }
        carId = store.createCar(
            customer.id, "Car A", EcuPlatform.ME7, stock, CarDefinitions(xdf = oldXdf.absolutePath),
            profileName = null, partNumber = null,
        ).id
        secondCarId = store.createCar(
            customer.id, "Car B", EcuPlatform.ME7, stock, CarDefinitions(xdf = oldXdf.absolutePath),
            profileName = null, partNumber = null,
        ).id
        controller.openCar(carId)
    }

    @AfterEach
    fun close() {
        settings.close()
        controller.close()
        root.walkBottomUp().forEach { it.setWritable(true); it.delete() }
    }

    private fun recordedXdf(id: String = carId) = store.cars.value.single { it.id == id }.definitions.xdf
    private fun onDiskXdf(id: String = carId) = ProjectStore(File(root, "store")).cars.value.single { it.id == id }.definitions.xdf

    @Test
    fun `a concurrent Setup change waiting on the store lock is not overwritten by the earlier store read`() {
        val enteredStoreLock = CountDownLatch(1)
        val workerFailure = AtomicReference<Throwable?>()
        val workerDone = CountDownLatch(1)

        var worker: Thread? = null
        store.updateCar(carId) { held ->
            worker = Thread({
                try {
                    enteredStoreLock.countDown()
                    controller.switchDefinitionFile(xdf = newXdf)
                } catch (t: Throwable) {
                    workerFailure.set(t)
                } finally {
                    workerDone.countDown()
                }
            }, "concurrent-setup-change").apply { isDaemon = true; start() }

            assertTrue(enteredStoreLock.await(10, TimeUnit.SECONDS), "worker started")
            // Give the worker thread a moment to block on the store lock before committing a concurrent change.
            val deadline = System.currentTimeMillis() + 10_000
            while (worker!!.state != Thread.State.BLOCKED && System.currentTimeMillis() < deadline) {
                Thread.sleep(5)
            }
            held.copy(vin = "WBSCONCURRENT0001")
        }

        assertTrue(workerDone.await(10, TimeUnit.SECONDS), "concurrent Setup change completed")
        assertNull(workerFailure.get(), "concurrent Setup change failed: ${workerFailure.get()}")
        assertEquals(newXdf.absolutePath, recordedXdf(), "the car record keeps the newer XDF")
        assertEquals(newXdf.absolutePath, controller.openCar.value?.definitions?.xdf, "openCar keeps the newer XDF")
        assertEquals(newXdf.absolutePath, onDiskXdf(), "car.json keeps the newer XDF")
        assertEquals(
            "WBSCONCURRENT0001",
            store.cars.value.single { it.id == carId }.vin,
            "switchDefinitionFile must build on the post-lock car record instead of clobbering concurrent VIN changes"
        )
        assertEquals(
            "WBSCONCURRENT0001",
            ProjectStore(File(root, "store")).cars.value.single { it.id == carId }.vin,
            "car.json must retain the concurrent VIN change committed before switchDefinitionFile acquired the store lock"
        )
    }

    @Test
    fun `sequential Setup changes record the latest one synchronously`() {
        controller.switchDefinitionFile(xdf = newXdf)
        assertEquals(newXdf.absolutePath, recordedXdf())
        assertEquals(newXdf.absolutePath, onDiskXdf())

        controller.switchDefinitionFile(xdf = oldXdf)
        assertEquals(oldXdf.absolutePath, recordedXdf(), "the newest change wins")
        assertEquals(oldXdf.absolutePath, onDiskXdf(), "car.json has the newest XDF")
    }

    @Test
    fun `switching cars immediately after editing preserves order and isolates each car`() {
        controller.switchDefinitionFile(xdf = newXdf)
        settings.saveKfmiopSettings(KfmiopSettings(maxMapPressure = 2800.0, maxBoostPressure = 2400.0))

        // Immediately switch to Car B with zero wait/flush and edit Car B differently.
        controller.openCar(secondCarId)
        assertEquals(oldXdf.absolutePath, controller.openCar.value?.definitions?.xdf)
        assertEquals(2100.0, settings.loadKfmiopSettings().maxBoostPressure)
        settings.saveKfmiopSettings(KfmiopSettings(maxMapPressure = 2500.0, maxBoostPressure = 1950.0))

        // Switch back to Car A: neither car's updates leaked or reordered.
        controller.openCar(carId)
        assertEquals(newXdf.absolutePath, recordedXdf(carId))
        assertEquals(oldXdf.absolutePath, recordedXdf(secondCarId))
        assertEquals(2400.0, settings.loadKfmiopSettings().maxBoostPressure)

        val reloaded = ProjectStore(File(root, "store"))
        assertEquals(2400.0, reloaded.cars.value.single { it.id == carId }.setup.settings?.kfmiop?.maxBoostPressure)
        assertEquals(1950.0, reloaded.cars.value.single { it.id == secondCarId }.setup.settings?.kfmiop?.maxBoostPressure)
        assertEquals(newXdf.absolutePath, reloaded.cars.value.single { it.id == carId }.definitions.xdf)
        assertEquals(oldXdf.absolutePath, reloaded.cars.value.single { it.id == secondCarId }.definitions.xdf)
    }
}
