package data.project

import data.model.EcuPlatform
import data.repository.AppProjectController
import data.repository.StoreCalibrationRepository
import data.repository.StoreCarSettingsRepository
import data.repository.createStoreBinWriteGateway
import domain.port.DispatcherProvider
import domain.port.KfmiopSettings
import kotlinx.coroutines.Dispatchers
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * #262: Store-backed observers belong to the open car and their owning repository lifecycle.
 * Once the car is closed, settings/definition mutations are no-ops and do not modify the closed car;
 * once repositories/controller are closed (`close()`), their collectors stop reacting to store changes;
 * reopening a car records settings and definition file changes synchronously again.
 */
class CaptureObserverLifecycleTest {

    private lateinit var root: File
    private lateinit var store: ProjectStore
    private lateinit var controller: AppProjectController
    private lateinit var settings: StoreCarSettingsRepository
    private lateinit var calibration: StoreCalibrationRepository
    private lateinit var carId: String
    private lateinit var xdf: File
    private lateinit var otherXdf: File
    private var boostBefore = 0.0

    private val xdfFixture = File("example/me7/xdf/8D0907551M-20190711.xdf")
    private val otherXdfFixture = File("example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf")

    private val unconfinedDispatchers = object : DispatcherProvider {
        override val main = Dispatchers.Unconfined
        override val io = Dispatchers.Unconfined
        override val default = Dispatchers.Unconfined
    }

    @BeforeEach
    fun openCar() {
        assertTrue(xdfFixture.isFile, "ME7 2019 XDF fixture missing: ${xdfFixture.absolutePath}")
        assertTrue(otherXdfFixture.isFile, "ME7 2017 XDF fixture missing: ${otherXdfFixture.absolutePath}")
        root = Files.createTempDirectory("capture_observers_").toFile()
        xdf = File(root, "first.xdf").also { xdfFixture.copyTo(it, overwrite = true) }
        otherXdf = File(root, "second.xdf").also { otherXdfFixture.copyTo(it, overwrite = true) }
        store = ProjectStore(File(root, "store"))
        controller = AppProjectController(store)
        settings = StoreCarSettingsRepository(controller)
        calibration = StoreCalibrationRepository(
            controller = controller,
            binWriteGateway = createStoreBinWriteGateway(controller.draftService),
            dispatchers = unconfinedDispatchers,
        )
        val customer = store.addCustomer("You")
        val stock = File(root, "stock.bin").apply { writeBytes(ByteArray(64) { it.toByte() }) }
        carId = store.createCar(
            customer.id, "Car", EcuPlatform.ME7, stock, CarDefinitions(xdf = xdf.absolutePath),
            profileName = null, partNumber = null,
        ).id
        controller.openCar(carId)
        boostBefore = settings.loadKfmiopSettings().maxBoostPressure
    }

    @AfterEach
    fun close() {
        calibration.close()
        settings.close()
        controller.close()
        root.walkBottomUp().forEach { it.setWritable(true); it.delete() }
    }

    @Test
    fun `closing the car detaches settings and definitions so mutations do not touch the closed car`() {
        val beforeCar = store.cars.value.single { it.id == carId }
        assertTrue(calibration.state.value.tableDefinitions.isNotEmpty(), "definitions loaded while car is open")

        controller.closeCar()
        assertNull(controller.openCar.value)
        assertTrue(calibration.state.value.tableDefinitions.isEmpty(), "closing car clears loaded definitions")

        settings.saveKfmiopSettings(KfmiopSettings(maxMapPressure = 3000.0, maxBoostPressure = boostBefore + 99.0))
        controller.switchDefinitionFile(xdf = otherXdf)

        val afterCar = store.cars.value.single { it.id == carId }
        assertEquals(beforeCar.setup.settings, afterCar.setup.settings, "closed car settings are untouched")
        assertEquals(xdf.absolutePath, afterCar.definitions.xdf, "closed car definitions are untouched")
        assertEquals(
            xdf.absolutePath,
            ProjectStore(File(root, "store")).cars.value.single { it.id == carId }.definitions.xdf,
            "car.json on disk is untouched"
        )
    }

    @Test
    fun `closing repositories and controller tears down observers so later store updates do not propagate`() {
        val observedBoostBeforeClose = settings.kfmiopSettings.value.maxBoostPressure
        val observedDefsCountBeforeClose = calibration.state.value.tableDefinitions.size
        assertTrue(observedDefsCountBeforeClose > 0)

        calibration.close()
        settings.close()
        controller.close()

        val updatedBoost = observedBoostBeforeClose + 42.0
        store.updateCar(carId) { car ->
            val base = car.setup.settings ?: data.profile.ConfigurationProfile()
            car.copy(
                definitions = CarDefinitions(xdf = otherXdf.absolutePath),
                setup = car.setup.copy(
                    settings = base.copy(kfmiop = base.kfmiop.copy(maxBoostPressure = updatedBoost))
                )
            )
        }

        assertEquals(
            observedBoostBeforeClose,
            settings.kfmiopSettings.value.maxBoostPressure,
            "closed settings repository stops observing store updates"
        )
        assertEquals(
            xdf.absolutePath,
            controller.openCar.value?.definitions?.xdf,
            "closed controller stops observing store updates"
        )
        assertNotEquals(
            otherXdf.absolutePath,
            controller.openCar.value?.definitions?.xdf,
            "closed controller must not pick up post-close store mutations"
        )
    }

    @Test
    fun `a reopened car records settings and file changes synchronously again`() {
        controller.closeCar()
        controller.openCar(carId)

        val typed = boostBefore + 7.0
        settings.saveKfmiopSettings(settings.loadKfmiopSettings().copy(maxBoostPressure = typed))
        controller.switchDefinitionFile(xdf = otherXdf)

        val record = store.cars.value.single { it.id == carId }
        assertEquals(typed, record.setup.settings?.kfmiop?.maxBoostPressure, "the typed max boost is recorded")
        assertEquals(otherXdf.absolutePath, record.definitions.xdf, "the new XDF is recorded")
        assertEquals(typed, settings.kfmiopSettings.value.maxBoostPressure, "settings flow reflects the new boost")
        assertTrue(calibration.state.value.tableDefinitions.isNotEmpty(), "calibration repo re-parsed the new XDF")

        val reloaded = ProjectStore(File(root, "store")).cars.value.single { it.id == carId }
        assertEquals(typed, reloaded.setup.settings?.kfmiop?.maxBoostPressure, "car.json has the typed boost")
        assertEquals(otherXdf.absolutePath, reloaded.definitions.xdf, "car.json has the new XDF")
    }
}
