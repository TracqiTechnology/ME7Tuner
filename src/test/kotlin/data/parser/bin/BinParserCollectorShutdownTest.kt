package data.parser.bin

import data.model.EcuPlatform
import data.project.CarDefinitions
import data.project.ProjectStore
import data.project.draft.DraftCar
import data.repository.AppProjectController
import data.repository.StoreCalibrationRepository
import data.repository.createStoreBinWriteGateway
import domain.math.map.Map3d
import domain.port.BinWriteGateway
import domain.port.BinWriteOutcome
import domain.port.CalibrationState
import domain.port.DispatcherProvider
import kotlinx.coroutines.Dispatchers
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * [StoreCalibrationRepository.close] cancels in-flight BIN parses cleanly so nothing is still
 * running or able to publish to `state` after `close()` returns — whether triggered by opening
 * a BIN+definition or by a committed draft write — and separate [StoreCalibrationRepository]
 * instances never leak emissions across each other.
 */
class BinParserCollectorShutdownTest {

    companion object {
        private val PROJECT_ROOT = File(System.getProperty("user.dir"))
        // Public ME7 fixtures — always run without requiring private MED17 data.
        private val XDF_FILE = File(PROJECT_ROOT, "example/me7/xdf/8D0907551M-20190711.xdf")
        private val BIN_FILE = File(PROJECT_ROOT, "example/me7/bin/8D0907551M-0002.bin")
        private const val WAIT_LIMIT_MS = 60_000L
        private const val QUIET_MS = 500L
        private const val IN_FLIGHT_ATTEMPTS = 25
    }

    private lateinit var root: File
    private lateinit var tmpXdf: File
    private lateinit var tmpBin: File
    private lateinit var store: ProjectStore
    private lateinit var controller: AppProjectController
    private lateinit var binWriter: BinWriteGateway
    private lateinit var carId: String
    private val extraBins = mutableListOf<File>()

    private val asyncDispatchers = object : DispatcherProvider {
        override val main = Dispatchers.Default
        override val io = Dispatchers.IO
        override val default = Dispatchers.Default
    }

    @BeforeTest
    fun setUp() {
        assertTrue(XDF_FILE.exists(), "ME7 XDF fixture missing: ${XDF_FILE.absolutePath}")
        assertTrue(BIN_FILE.exists(), "ME7 BIN fixture missing: ${BIN_FILE.absolutePath}")
        root = Files.createTempDirectory("mxt-bin-shutdown-").toFile()
        tmpXdf = File(root, "fixture.xdf").also { XDF_FILE.copyTo(it, overwrite = true) }
        tmpBin = File(root, "fixture.bin").also { BIN_FILE.copyTo(it, overwrite = true) }
        store = ProjectStore(File(root, "store"))
        controller = AppProjectController(store)
        binWriter = createStoreBinWriteGateway(controller.draftService)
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
        controller.close()
        extraBins.forEach { it.delete() }
        root.walkBottomUp().forEach { it.setWritable(true); it.delete() }
    }

    @Test
    fun `close cancels an in-flight BIN parse started by a BIN or definition change so nothing publishes after close`() {
        var caughtBeforePublish = false
        for (attempt in 0 until IN_FLIGHT_ATTEMPTS) {
            val calibration = StoreCalibrationRepository(
                controller = controller,
                binWriteGateway = binWriter,
                dispatchers = asyncDispatchers,
            )
            try {
                if (!tryCatchBinParseInFlight(calibration, attempt)) continue

                calibration.close()
                val runningAtReturn = backgroundBinParseInFlight()
                val tablesAtClose = calibration.state.value.tables.size
                if (tablesAtClose != 0) {
                    // Warm JIT finished publishing in the gap between stack sampling and close(); retry.
                    awaitBackgroundBinParse(inFlight = false)
                    continue
                }
                caughtBeforePublish = true
                awaitBackgroundBinParse(inFlight = false)
                Thread.sleep(QUIET_MS)

                val tablesAfterClose = calibration.state.value.tables.size
                assertTrue(
                    !runningAtReturn && tablesAfterClose == 0,
                    "StoreCalibrationRepository.close() returned with BIN parse still running ($runningAtReturn) " +
                        "or allowed an in-flight BIN parse to publish after close " +
                        "(tables at close: $tablesAtClose, after: $tablesAfterClose)"
                )
                break
            } finally {
                calibration.close()
            }
        }
        assertTrue(
            caughtBeforePublish,
            "Never caught a BIN parse in flight before publish in $IN_FLIGHT_ATTEMPTS attempts"
        )
    }

    @Test
    fun `close cancels an in-flight re-parse started by a committed write so nothing publishes after close`() {
        var caughtBeforePublish = false
        for (attempt in 0 until IN_FLIGHT_ATTEMPTS) {
            val calibration = StoreCalibrationRepository(
                controller = controller,
                binWriteGateway = binWriter,
                dispatchers = asyncDispatchers,
            )
            try {
                controller.openCar(carId)
                val dc = DraftCar(carId, store.carDir(carId))
                val draft = controller.draftService.draftOf(dc) ?: controller.draftService.create(dc)
                controller.draftService.open(dc)

                awaitState(calibration) { s ->
                    s.tables.isNotEmpty() && s.mapSource?.canonicalFile == draft.binFile.canonicalFile
                }
                val (kfzwDef, kfzwMap) = calibration.state.value.tables.first { it.first.tableName == "KFZW" }
                val values = Map3d(kfzwMap.xAxis, kfzwMap.yAxis, kfzwMap.zAxis)

                awaitBackgroundBinParse(inFlight = false)
                val commitBeforeWrite = calibration.state.value.readCommit
                val outcome = binWriter.writeToDraft(kfzwDef, values)
                assertEquals(BinWriteOutcome.Success, outcome, "draft write should succeed")

                val deadline = System.nanoTime() + WAIT_LIMIT_MS * 1_000_000
                var finishedBeforeSample = false
                while (!backgroundBinParseInFlight()) {
                    if (calibration.state.value.readCommit > commitBeforeWrite) {
                        finishedBeforeSample = true
                        break
                    }
                    check(System.nanoTime() < deadline) { "No write-triggered BIN re-parse started within $WAIT_LIMIT_MS ms" }
                    Thread.onSpinWait()
                }
                if (finishedBeforeSample) continue

                calibration.close()
                val runningAtReturn = backgroundBinParseInFlight()
                val readCommitAtClose = calibration.state.value.readCommit
                if (readCommitAtClose != commitBeforeWrite) {
                    awaitBackgroundBinParse(inFlight = false)
                    continue
                }
                caughtBeforePublish = true
                awaitBackgroundBinParse(inFlight = false)
                Thread.sleep(QUIET_MS)

                val readCommitAfterClose = calibration.state.value.readCommit
                assertTrue(
                    !runningAtReturn && readCommitAfterClose == commitBeforeWrite,
                    "StoreCalibrationRepository.close() returned with write-triggered re-parse still running ($runningAtReturn) " +
                        "or allowed it to publish after close (readCommit at close: $readCommitAtClose, after: $readCommitAfterClose)"
                )
                break
            } finally {
                calibration.close()
            }
        }
        assertTrue(
            caughtBeforePublish,
            "Never caught a write-triggered BIN re-parse in flight before publish in $IN_FLIGHT_ATTEMPTS attempts"
        )
    }

    @Test
    fun `separate StoreCalibrationRepository instances stay isolated and do not leak emissions`() {
        val repo1 = StoreCalibrationRepository(controller, binWriter, asyncDispatchers)
        val repo2 = StoreCalibrationRepository(controller, binWriter, asyncDispatchers)
        try {
            controller.openCar(carId)
            awaitState(repo1) { it.tables.any { (def, _) -> def.tableName == "KFZW" } }
            awaitState(repo2) { it.tables.any { (def, _) -> def.tableName == "KFZW" } }

            repo1.close()
            val repo1Snapshot = repo1.state.value

            controller.resetActiveWorkspace()
            awaitState(repo2) { it.tables.isEmpty() && it.tableDefinitions.isEmpty() }

            assertEquals(
                repo1Snapshot,
                repo1.state.value,
                "closing repo1 must prevent workspace reset on controller from mutating repo1"
            )
            assertTrue(repo2.state.value.tables.isEmpty(), "live repo2 reflects workspace reset cleanly")
        } finally {
            repo1.close()
            repo2.close()
        }
    }

    private fun tryCatchBinParseInFlight(repo: StoreCalibrationRepository, attempt: Int): Boolean {
        // Parse the XDF once with no BIN so the XDF stays cached and setting a BIN goes straight into BinParser.parseToList.
        val customer = store.customers.value.first()
        val emptyCar = store.createCarWithoutBin(
            customerId = customer.id,
            name = "Reset-$attempt",
            family = EcuPlatform.ME7,
            workingBin = null,
            definitions = CarDefinitions(xdf = tmpXdf.absolutePath),
            profileName = null,
            partNumber = null,
        )
        controller.openCar(emptyCar.id)
        awaitState(repo) { it.tableDefinitions.any { d -> d.tableName == "KFZW" } && it.tables.isEmpty() }

        val copy = File(root, "in-flight-$attempt.bin").also {
            BIN_FILE.copyTo(it, overwrite = true)
            extraBins += it
        }
        controller.setWorkingBin(copy)

        val deadline = System.nanoTime() + WAIT_LIMIT_MS * 1_000_000
        while (!backgroundBinParseInFlight()) {
            if (repo.state.value.tables.isNotEmpty()) return false
            check(System.nanoTime() < deadline) { "No background BIN parse started within $WAIT_LIMIT_MS ms" }
            Thread.onSpinWait()
        }
        return true
    }

    private fun backgroundBinParseInFlight(): Boolean =
        Thread.getAllStackTraces().any { (thread, frames) ->
            thread !== Thread.currentThread() && frames.any {
                it.className == BinParser::class.java.name && it.methodName.startsWith("parseToList")
            }
        }

    private fun awaitBackgroundBinParse(inFlight: Boolean) {
        val deadline = System.nanoTime() + WAIT_LIMIT_MS * 1_000_000
        while (backgroundBinParseInFlight() != inFlight) {
            check(System.nanoTime() < deadline) {
                "No background BIN parse ${if (inFlight) "started" else "finished"} within $WAIT_LIMIT_MS ms"
            }
            Thread.sleep(1)
        }
    }

    private fun awaitState(
        repo: StoreCalibrationRepository,
        predicate: (CalibrationState) -> Boolean,
    ) {
        val deadline = System.nanoTime() + WAIT_LIMIT_MS * 1_000_000
        while (!predicate(repo.state.value)) {
            check(System.nanoTime() < deadline) {
                "Timed out waiting for calibration state (defs=${repo.state.value.tableDefinitions.size}, tables=${repo.state.value.tables.size}, readCommit=${repo.state.value.readCommit}, writeCommit=${repo.state.value.writeCommit})"
            }
            Thread.sleep(5)
        }
    }
}
