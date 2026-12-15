package data.parser.xdf

import data.model.EcuPlatform
import data.project.CarDefinitions
import data.project.ProjectStore
import data.repository.AppProjectController
import data.repository.StoreCalibrationRepository
import data.repository.createStoreBinWriteGateway
import domain.port.CalibrationState
import domain.port.DispatcherProvider
import kotlinx.coroutines.Dispatchers
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Clearing a car's XDF definition (or switching it to an empty/invalid XDF) must clear
 * [StoreCalibrationRepository.state]'s `xdfDefinitions`, `tableDefinitions`, and `tables`
 * immediately on re-parse: otherwise the previous XDF's tables stay behind in the map list
 * and hide definitions from a WinOLS KP or A2L opened next.
 */
class XdfParserCollectorClearTest {

    private companion object {
        // Public ME7 fixture: this test must run without the private test data.
        val XDF_FILE = File(System.getProperty("user.dir"), "example/me7/xdf/8D0907551M-20190711.xdf")
        val BIN_FILE = File(System.getProperty("user.dir"), "example/me7/bin/8D0907551M-0002.bin")
        const val WAIT_LIMIT_MS = 30_000L
    }

    private lateinit var root: File
    private lateinit var tmpXdf: File
    private lateinit var tmpBin: File
    private lateinit var store: ProjectStore
    private lateinit var controller: AppProjectController
    private lateinit var calibration: StoreCalibrationRepository
    private lateinit var carId: String

    private val asyncDispatchers = object : DispatcherProvider {
        override val main = Dispatchers.Default
        override val io = Dispatchers.IO
        override val default = Dispatchers.Default
    }

    @BeforeTest
    fun setUp() {
        assertTrue(XDF_FILE.exists(), "ME7 XDF fixture missing: ${XDF_FILE.absolutePath}")
        assertTrue(BIN_FILE.exists(), "ME7 BIN fixture missing: ${BIN_FILE.absolutePath}")
        root = Files.createTempDirectory("mxt-xdf-clear-").toFile()
        tmpXdf = File(root, "fixture.xdf").also { XDF_FILE.copyTo(it, overwrite = true) }
        tmpBin = File(root, "fixture.bin").also { BIN_FILE.copyTo(it, overwrite = true) }
        store = ProjectStore(File(root, "store"))
        controller = AppProjectController(store)
        calibration = StoreCalibrationRepository(
            controller = controller,
            binWriteGateway = createStoreBinWriteGateway(controller.draftService),
            dispatchers = asyncDispatchers,
        )
        val customer = store.addCustomer("You")
        carId = store.createCar(
            customerId = customer.id,
            name = "Test ME7",
            family = EcuPlatform.ME7,
            stockBin = tmpBin,
            definitions = CarDefinitions(xdf = tmpXdf.absolutePath),
            profileName = null,
            partNumber = null,
            workingBin = tmpBin,
        ).id
    }

    @AfterTest
    fun tearDown() {
        calibration.close()
        controller.close()
        root.walkBottomUp().forEach { it.setWritable(true); it.delete() }
    }

    @Test
    fun `clearing the workspace XDF publishes no definitions or tables`() {
        controller.openCar(carId)
        // `<title>KFMIRL</title>` is in the fixture, so this is the fixture's own parse.
        awaitState("the XDF's definitions and tables") { s ->
            s.xdfDefinitions.any { it.tableName == "KFMIRL" } &&
                s.tableDefinitions.any { it.tableName == "KFMIRL" } &&
                s.tables.any { it.first.tableName == "KFMIRL" }
        }

        controller.resetActiveWorkspace()

        val cleared = awaitState("no definitions or tables after workspace reset") { s ->
            s.xdfDefinitions.isEmpty() && s.tableDefinitions.isEmpty() && s.tables.isEmpty()
        }
        assertNull(cleared.xdfParseError)
    }

    @Test
    fun `switching XDF to an invalid file clears previous definitions and tables and records the error`() {
        controller.openCar(carId)
        awaitState("the valid XDF's definitions and tables") { s ->
            s.tableDefinitions.any { it.tableName == "KFMIRL" } && s.tables.isNotEmpty()
        }

        val brokenXdf = File(root, "broken.xdf").apply { writeText("<XDFFORMAT><XDFTABLE><title>broken") }
        controller.switchDefinitionFile(xdf = brokenXdf)

        val failed = awaitState("cleared definitions and tables with parse error") { s ->
            s.xdfDefinitions.isEmpty() && s.tableDefinitions.isEmpty() && s.tables.isEmpty() && s.xdfParseError != null
        }
        assertNotNull(failed.xdfParseError)
    }

    @Test
    fun `switching XDF to an empty definition file clears previous definitions and tables`() {
        controller.openCar(carId)
        awaitState("the valid XDF's definitions and tables") { s ->
            s.tableDefinitions.any { it.tableName == "KFMIRL" } && s.tables.isNotEmpty()
        }

        val emptyXdf = File(root, "empty.xdf").apply { writeText("<XDFFORMAT></XDFFORMAT>") }
        controller.switchDefinitionFile(xdf = emptyXdf)

        val cleared = awaitState("no definitions or tables after switching to empty XDF") { s ->
            s.xdfDefinitions.isEmpty() && s.tableDefinitions.isEmpty() && s.tables.isEmpty()
        }
        assertNull(cleared.xdfParseError)
    }

    private fun awaitState(what: String, predicate: (CalibrationState) -> Boolean): CalibrationState {
        val deadline = System.currentTimeMillis() + WAIT_LIMIT_MS
        while (!predicate(calibration.state.value)) {
            val now = calibration.state.value
            assertTrue(
                System.currentTimeMillis() < deadline,
                "timed out waiting for $what: ${now.tableDefinitions.size} definitions, " +
                    "${now.tables.size} tables, xdfParseError=${now.xdfParseError}, " +
                    "first ${now.tableDefinitions.take(3).map { it.tableName }}"
            )
            Thread.sleep(5)
        }
        return calibration.state.value
    }
}
