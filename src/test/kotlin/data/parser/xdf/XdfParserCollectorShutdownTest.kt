package data.parser.xdf

import data.model.EcuPlatform
import data.project.CarDefinitions
import data.project.ProjectStore
import data.repository.AppProjectController
import data.repository.StoreCalibrationRepository
import data.repository.createStoreBinWriteGateway
import domain.port.DispatcherProvider
import kotlinx.coroutines.Dispatchers
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * [StoreCalibrationRepository.close] cancels its observation and parse scopes cleanly:
 * - an XDF parse already in flight when `close()` is called must not publish to `state` after `close()` returns;
 * - a file change on the controller after `close()` must not trigger re-parsing on the closed instance;
 * - a fresh [StoreCalibrationRepository] instance opened afterwards parses the current XDF cleanly with
 *   zero stale emissions leaking across instances.
 */
class XdfParserCollectorShutdownTest {

    companion object {
        private val PROJECT_ROOT = File(System.getProperty("user.dir"))
        // Public ME7 fixture — this test must run without the private MED17 data.
        private val XDF_FILE = File(PROJECT_ROOT, "example/me7/xdf/8D0907551M-20190711.xdf")
        private const val WAIT_LIMIT_MS = 60_000L
        /** How long a closed repository gets to (wrongly) start a parse before we believe it is stopped. */
        private const val QUIET_MS = 500L
        /** Fresh copies to try before giving up on catching a parse in flight. */
        private const val IN_FLIGHT_ATTEMPTS = 20
    }

    private lateinit var root: File
    private lateinit var store: ProjectStore
    private lateinit var controller: AppProjectController
    private lateinit var calibration: StoreCalibrationRepository
    private lateinit var carId: String
    private lateinit var tmpXdf: File
    private val extraCopies = mutableListOf<File>()

    private val asyncDispatchers = object : DispatcherProvider {
        override val main = Dispatchers.Default
        override val io = Dispatchers.IO
        override val default = Dispatchers.Default
    }

    @BeforeTest
    fun setUp() {
        assertTrue(XDF_FILE.exists(), "ME7 XDF fixture missing: ${XDF_FILE.absolutePath}")
        root = Files.createTempDirectory("mxt-xdf-shutdown-").toFile()
        tmpXdf = File(root, "fixture.xdf").also { XDF_FILE.copyTo(it, overwrite = true) }
        store = ProjectStore(File(root, "store"))
        controller = AppProjectController(store)
        calibration = StoreCalibrationRepository(
            controller = controller,
            binWriteGateway = createStoreBinWriteGateway(controller.draftService),
            dispatchers = asyncDispatchers,
        )
        val customer = store.addCustomer("You")
        carId = store.createCarWithoutBin(
            customerId = customer.id,
            name = "Test ME7",
            family = EcuPlatform.ME7,
            workingBin = null,
            definitions = CarDefinitions(),
            profileName = null,
            partNumber = null,
        ).id
        controller.openCar(carId)
    }

    @AfterTest
    fun tearDown() {
        calibration.close()
        controller.close()
        extraCopies.forEach { it.delete() }
        root.walkBottomUp().forEach { it.setWritable(true); it.delete() }
    }

    @Test
    fun `close cancels an in-flight XDF parse cleanly so nothing publishes after close`() {
        // Close the setUp() instance so only the per-attempt repo observes controller during this test.
        calibration.close()
        awaitBackgroundParse(inFlight = false)

        var caughtBeforePublish = false
        for (attempt in 0 until IN_FLIGHT_ATTEMPTS) {
            val repo = StoreCalibrationRepository(
                controller = controller,
                binWriteGateway = createStoreBinWriteGateway(controller.draftService),
                dispatchers = asyncDispatchers,
            )
            try {
                if (!trySetFileAndCatchItsParseInFlight(repo, attempt)) continue

                repo.close()
                val runningAtReturn = backgroundParseInFlight()
                val defsAtClose = repo.state.value.tableDefinitions
                if (defsAtClose.isNotEmpty()) {
                    awaitBackgroundParse(inFlight = false)
                    continue
                }
                caughtBeforePublish = true
                awaitBackgroundParse(inFlight = false)
                // Wait past mergeDefinitions + publishState on the IO thread so any unguarded post-close publication lands.
                Thread.sleep(QUIET_MS)

                val publishedAfterClose = repo.state.value.tableDefinitions.isNotEmpty()
                assertTrue(
                    !runningAtReturn && !publishedAfterClose,
                    "StoreCalibrationRepository.close() returned with parse still running ($runningAtReturn) " +
                        "or allowed an in-flight XDF parse to publish after close " +
                        "(at close: ${defsAtClose.size}, after background parse finished: ${repo.state.value.tableDefinitions.size})"
                )
                break
            } finally {
                repo.close()
            }
        }
        assertTrue(
            caughtBeforePublish,
            "Never caught an XDF parse in flight before publish in $IN_FLIGHT_ATTEMPTS attempts"
        )
    }

    @Test
    fun `a file set after close does not re-parse, and a new instance picks up the current file without cross-instance bleed`() {
        controller.switchDefinitionFile(xdf = tmpXdf)
        awaitDefinitionsPublished(calibration)
        awaitBackgroundParse(inFlight = false)
        assertTrue(calibration.state.value.tableDefinitions.any { it.tableName == "KFMIRL" }, "initial parse published no definitions")

        calibration.close()
        val snapshotAtClose = calibration.state.value

        // A new file after close must not be parsed by the closed repository.
        val secondXdf = File(root, "second.xdf").also {
            it.writeText("<XDFFORMAT></XDFFORMAT>")
        }
        controller.switchDefinitionFile(xdf = secondXdf)
        Thread.sleep(QUIET_MS)
        awaitBackgroundParse(inFlight = false)
        assertTrue(
            calibration.state.value == snapshotAtClose,
            "a closed repository mutated its state after close when the car's XDF changed"
        )

        // A fresh StoreCalibrationRepository instance picks up the current XDF cleanly and never leaks into the closed one.
        val thirdXdf = File(root, "third.xdf").also { XDF_FILE.copyTo(it, overwrite = true) }
        controller.switchDefinitionFile(xdf = thirdXdf)
        val fresh = StoreCalibrationRepository(
            controller = controller,
            binWriteGateway = createStoreBinWriteGateway(controller.draftService),
            dispatchers = asyncDispatchers,
        )
        try {
            awaitDefinitionsPublished(fresh)
            assertTrue(
                fresh.state.value.tableDefinitions.any { it.tableName == "KFMIRL" },
                "fresh StoreCalibrationRepository published no definitions for ${thirdXdf.name}"
            )
            assertTrue(
                calibration.state.value == snapshotAtClose,
                "fresh repository emissions leaked into the closed repository"
            )
        } finally {
            fresh.close()
        }
    }

    /** True while another thread is inside [XdfParser.parseToList] — i.e. a repository parse is running. */
    private fun backgroundParseInFlight(): Boolean =
        Thread.getAllStackTraces().any { (thread, frames) ->
            thread !== Thread.currentThread() && frames.any {
                it.className == XdfParser::class.java.name && it.methodName.startsWith("parseToList")
            }
        }

    /**
     * Switches to a fresh copy of the fixture as the car's XDF file and returns true while its parse is
     * in flight, or false if a fast runner finished before sampling saw it.
     */
    private fun trySetFileAndCatchItsParseInFlight(repo: StoreCalibrationRepository, attempt: Int): Boolean {
        controller.resetActiveWorkspace()
        awaitDefinitionsCleared(repo)
        val copy = File(root, "in-flight-$attempt.xdf").also {
            XDF_FILE.copyTo(it, overwrite = true)
            extraCopies += it
        }
        controller.switchDefinitionFile(xdf = copy)
        val deadline = System.nanoTime() + WAIT_LIMIT_MS * 1_000_000
        while (!backgroundParseInFlight()) {
            if (repo.state.value.tableDefinitions.isNotEmpty()) return false
            check(System.nanoTime() < deadline) { "No background parse started within $WAIT_LIMIT_MS ms" }
            Thread.onSpinWait()
        }
        return true
    }

    private fun awaitDefinitionsPublished(repo: StoreCalibrationRepository) {
        val deadline = System.nanoTime() + WAIT_LIMIT_MS * 1_000_000
        while (repo.state.value.tableDefinitions.isEmpty()) {
            check(System.nanoTime() < deadline) { "No XDF parse published within $WAIT_LIMIT_MS ms" }
            Thread.sleep(1)
        }
    }

    private fun awaitDefinitionsCleared(repo: StoreCalibrationRepository) {
        val deadline = System.nanoTime() + WAIT_LIMIT_MS * 1_000_000
        while (repo.state.value.tableDefinitions.isNotEmpty()) {
            check(System.nanoTime() < deadline) { "Definitions did not clear within $WAIT_LIMIT_MS ms" }
            Thread.sleep(1)
        }
    }

    private fun awaitBackgroundParse(inFlight: Boolean) {
        val deadline = System.nanoTime() + WAIT_LIMIT_MS * 1_000_000
        while (backgroundParseInFlight() != inFlight) {
            check(System.nanoTime() < deadline) {
                "No background parse ${if (inFlight) "started" else "finished"} within $WAIT_LIMIT_MS ms"
            }
            Thread.sleep(1)
        }
    }
}
