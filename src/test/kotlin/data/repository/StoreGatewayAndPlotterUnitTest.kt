package data.repository

import data.adapter.DefaultCalibrationExportGateway
import data.adapter.DefaultRamSnifferGateway
import data.logger.LogSample
import data.logger.LogSession
import data.logger.LogVariable
import data.logger.LoggerMode
import data.logger.Me7LoggerProcess
import data.logger.kwp2000.Kwp2000NativeLogger
import data.logger.uds.CanAdapterType
import data.logger.uds.UdsNativeLogger
import data.logs.ImportResult
import data.model.EcuPlatform
import data.project.CarDefinitions
import data.project.ProjectStore
import data.sniffer.RamVariable
import data.sniffer.SignatureDatabase
import data.sniffer.SniffResult
import data.sniffer.SnifferPhase
import domain.math.map.Map3d
import domain.model.optimizer.MapDelta
import domain.model.optimizer.OptimizerCalculator
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.LocalDate
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Direct unit coverage for pure store-backed gateways and repositories:
 * - [StoreLogPlotterRepository]
 * - [StoreLoggerGateway]
 * - [DefaultRamSnifferGateway]
 * - [DefaultCalibrationExportGateway]
 */
class StoreGatewayAndPlotterUnitTest {

    private val me7Bin = File("example/me7/bin/8D0907551M-0002.bin")
    private val me7Xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
    private val me7Ecu = File("example/me7/ME7_06A906012AE.ecu")
    private val me7Log = File("example/me7/logs/me7/log_typical_20180722_131032.csv")

    @Test
    fun `StoreLogPlotterRepository lists cars and revision logs, loads CSV tables, scans folders, and stops observing on close`(@TempDir dir: File) {
        val store = ProjectStore(File(dir, "store"))
        val controller = AppProjectController(store)
        val logLibrary = StoreCarLogLibraryRepository(controller)
        val plotter = StoreLogPlotterRepository(controller, logLibrary)
        try {
            val initialTick = plotter.changes.value
            val customer = controller.addCustomer("Shop")
            val car = controller.createCar(
                customerId = customer.id,
                name = "B5 S4",
                family = EcuPlatform.ME7,
                stockBin = me7Bin,
                definitions = CarDefinitions(xdf = me7Xdf.absolutePath),
                profileName = null,
                partNumber = null,
            )
            assertEquals(listOf(car.id), plotter.allCars().map { it.id })
            assertTrue(plotter.changes.value > initialTick, "Adding a car must bump plotter.changes")

            val beforeImportTick = plotter.changes.value
            val imported = logLibrary.import(car, 0, listOf(me7Log))
            assertTrue(imported.single() is ImportResult.Imported)
            assertTrue(plotter.changes.value > beforeImportTick, "Importing a log must bump plotter.changes")

            val byRev = plotter.listCarLogs(car)
            assertEquals(1, byRev[0]?.size)
            assertEquals(1, plotter.listRevisionLogs(car.id, 0).size)

            // loadLogTable: valid ME7 CSV succeeds; missing or empty CSV returns null
            val table = assertNotNull(plotter.loadLogTable(me7Log, "id-1", "Typical Pull", revision = 0, hack5120 = false))
            assertTrue(table.rowCount > 1000)
            assertNull(plotter.loadLogTable(File(dir, "does-not-exist.csv"), "id-2", "Missing", null, false))
            val emptyCsv = File(dir, "empty.csv").apply { writeText("TIME,nmot\n") }
            assertNull(plotter.loadLogTable(emptyCsv, "id-3", "Empty", null, false))

            // scanLogFilesInFolder finds CSV files and ignores non-CSV files
            val folder = File(dir, "logs").apply { mkdirs() }
            me7Log.copyTo(File(folder, "pull1.csv"))
            File(folder, "notes.txt").writeText("not a log")
            val scanned = plotter.scanLogFilesInFolder(folder)
            assertEquals(listOf("pull1.csv"), scanned.map { it.name })

            // After close(), further mutations must not advance plotter.changes
            plotter.close()
            val tickAtClose = plotter.changes.value
            controller.createCarWithoutBin(customer.id, "Car 2", EcuPlatform.ME7, null, CarDefinitions(), null, null)
            assertEquals(tickAtClose, plotter.changes.value, "Closed StoreLogPlotterRepository must stop collecting changes")
        } finally {
            plotter.close()
            logLibrary.close()
            controller.close()
        }
    }

    @Test
    fun `StoreLoggerGateway enforces canStartLogging rules, dispatches logger modes, parses ecu and cfg, and round-trips CSV`(@TempDir dir: File) {
        val store = ProjectStore(File(dir, "store"))
        val controller = AppProjectController(store)
        val logLibrary = StoreCarLogLibraryRepository(controller)
        val gateway = StoreLoggerGateway(controller, logLibrary)
        try {
            assertTrue(gateway.canStartLogging(null), "Logging allowed with no car open")
            assertTrue(gateway.isSerialLibraryAvailable(), "jSerialComm must be available on JVM classpath")
            assertNotNull(gateway.inspectPcanEnvironment())

            val cust = controller.addCustomer("Owner")
            val noRevCar = controller.createCarWithoutBin(cust.id, "Empty Car", EcuPlatform.ME7, null, CarDefinitions(), null, null)
            assertTrue(gateway.canStartLogging(noRevCar), "Logging allowed when car has no revisions yet")

            val revCar = controller.createCar(cust.id, "R0 Car", EcuPlatform.ME7, me7Bin, CarDefinitions(), null, null)
            assertFalse(gateway.canStartLogging(revCar), "Car with revisions but none marked on-the-car must block logging")
            controller.draftService.markFlashed(data.project.draft.DraftCar(revCar.id, controller.carDir(revCar.id)), 0, LocalDate.of(2026, 12, 15))
            val flashedCar = controller.cars.value.first { it.id == revCar.id }
            assertTrue(gateway.canStartLogging(flashedCar), "Car with R0 marked on-the-car must allow logging")

            controller.openCar(revCar.id)
            assertEquals(revCar.id, gateway.openCar.value?.id)

            // Logger mode / adapter dispatch
            assertIs<Me7LoggerProcess>(gateway.createLogger(LoggerMode.ME7LOGGER_EXE, CanAdapterType.SLCAN))
            assertIs<Kwp2000NativeLogger>(gateway.createLogger(LoggerMode.NATIVE_KWP2000, CanAdapterType.SLCAN))
            assertIs<UdsNativeLogger>(gateway.createLogger(LoggerMode.NATIVE_UDS, CanAdapterType.SLCAN))
            assertIs<UdsNativeLogger>(gateway.createLogger(LoggerMode.NATIVE_UDS, CanAdapterType.PCAN))

            // .ecu & .cfg parsing + round-trip writing
            val parsedEcu = assertNotNull(gateway.parseEcuFile(me7Ecu))
            assertTrue(parsedEcu.entries.isNotEmpty())
            assertNull(gateway.parseEcuFile(File(dir, "missing.ecu")))
            assertNull(gateway.parseCfgVariables(File(dir, "missing.cfg")))

            val cfgOut = File(dir, "custom.cfg")
            gateway.writeCfgFile(
                outputFile = cfgOut,
                ecuFilename = me7Ecu.name,
                variables = listOf(
                    Triple("nmot", "EngineSpeed", "RPM"),
                    Triple("rl_w", "EngineLoad", "Load"),
                ),
                description = "Unit test config",
            )
            val parsedVars = assertNotNull(gateway.parseCfgVariables(cfgOut))
            assertEquals(setOf("nmot", "rl_w"), parsedVars)
            assertTrue("nmot_w" in gateway.basicPresetVariableNames())
            assertTrue("ldtvm" in gateway.ldrpidPresetVariableNames())

            // CSV export + parseLogFile round-trip
            val session = LogSession(
                startTime = 1_700_000_000_000L,
                variables = listOf(
                    LogVariable("nmot", "EngineSpeed", "1/min", 0),
                    LogVariable("rl_w", "EngineLoad", "%", 1),
                ),
                samples = mutableListOf(
                    LogSample(0.05, doubleArrayOf(3000.0, 120.5)),
                    LogSample(0.10, doubleArrayOf(3500.0, 145.0)),
                ),
            )
            val csvOut = File(dir, "exported.csv")
            gateway.exportCsv(session, csvOut)
            assertTrue(csvOut.isFile && csvOut.length() > 20)
            val reRead = gateway.parseLogFile(csvOut)
            assertEquals(2, reRead.sampleCount)
        } finally {
            logLibrary.close()
            controller.close()
        }
    }

    @Test
    fun `DefaultRamSnifferGateway exposes engine state and exports ecu and basic cfg files`(@TempDir dir: File) {
        val gateway = DefaultRamSnifferGateway()
        assertEquals(SnifferPhase.IDLE, gateway.state.value.phase)

        val vars = mapOf(
            "nmot" to RamVariable(
                name = "nmot",
                alias = "EngineSpeed",
                address = 0x00F89CL,
                size = 2,
                unit = "1/min",
                factor = 0.25,
                offset = 0.0,
                signed = false,
                inverse = false,
                description = "Engine RPM",
            ),
            "rl_w" to RamVariable(
                name = "rl_w",
                alias = "Load",
                address = 0x380998L,
                size = 2,
                unit = "%",
                factor = 0.0234375,
                offset = 0.0,
                signed = false,
                inverse = false,
                description = "Relative Load",
            ),
        )
        val db = SignatureDatabase(
            platform = EcuPlatform.ME7,
            referenceId = "test-ref",
            variables = vars,
            signatures = emptyMap(),
        )
        val results = listOf(
            SniffResult(
                variableName = "nmot",
                discoveredAddress = 0x00F8A0L,
                confidence = 0.99,
                matchCount = 3,
                agreementCount = 3,
                candidateAddresses = mapOf(0x00F8A0L to 3),
            ),
            SniffResult(
                variableName = "rl_w",
                discoveredAddress = 0x3809A0L,
                confidence = 0.95,
                matchCount = 2,
                agreementCount = 2,
                candidateAddresses = mapOf(0x3809A0L to 2),
            ),
        )
        val ecuOut = File(dir, "sniffed_me7.ecu")
        val (count, cfgOut) = gateway.exportToEcuAndCfg(
            results = results,
            db = db,
            ecuFile = ecuOut,
            partNumber = "8D0907551M",
            swNumber = "0002",
            engineId = "2.7l V6/5VT",
        )
        assertEquals(2, count)
        assertTrue(ecuOut.isFile, "Expected .ecu export to be written")
        assertTrue(cfgOut.isFile && cfgOut.name == "sniffed_me7_basic.cfg", "Expected basic cfg alongside .ecu: ${cfgOut.name}")
        val ecuText = ecuOut.readText()
        assertTrue("nmot" in ecuText && "0x00F8A0" in ecuText, ecuText)
        assertTrue("rl_w" in ecuText && "0x3809A0" in ecuText, ecuText)
        assertTrue("sniffed_me7.ecu" in cfgOut.readText())
    }

    @Test
    fun `DefaultCalibrationExportGateway writes valid XDF patch and HTML report files`(@TempDir dir: File) {
        val exporter = DefaultCalibrationExportGateway()
        val def = di.fakeTableDef("KFMIOP", rows = 2, cols = 2, zAddress = 0x1000)
        val cur = Map3d(arrayOf(10.0, 20.0), arrayOf(2000.0, 3000.0), arrayOf(arrayOf(50.0, 60.0), arrayOf(55.0, 65.0)))
        val sug = Map3d(arrayOf(10.0, 20.0), arrayOf(2000.0, 3000.0), arrayOf(arrayOf(52.0, 62.0), arrayOf(57.0, 67.0)))
        val delta = MapDelta.build(
            mapName = "KFMIOP",
            current = cur,
            suggested = sug,
            sampleCounts = arrayOf(intArrayOf(5, 5), intArrayOf(5, 5)),
        )
        val patchFile = File(dir, "patch.xdf")
        exporter.writeXdfPatch(patchFile, listOf(def to delta))
        assertTrue(patchFile.isFile && "KFMIOP" in patchFile.readText())

        val htmlFile = File(dir, "report.html")
        val result = OptimizerCalculator.analyze(
            values = emptyMap(),
            kfldrlMap = null,
            kfldimxMap = null,
            kfpbrkMap = null,
        )
        exporter.exportOptimizerHtmlReport(htmlFile, result)
        assertTrue(htmlFile.isFile && "<html" in htmlFile.readText().lowercase())
    }
}
