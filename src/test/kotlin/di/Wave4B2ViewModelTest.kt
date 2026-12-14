package di

import data.contract.Me7LogFileContract
import data.model.EcuPlatform
import data.project.CarContext
import data.project.draft.Draft
import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.model.optimizer.OptimizerCalculator
import domain.model.optimizer.SignalChain
import domain.port.CalibrationMapSlot
import domain.port.ProjectWorkspaceState
import ecu.api.EcuLogAdapter
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import ui.components.BinWriteStatus
import ui.screens.optimizer.OptimizerToolLogsInput
import ui.screens.optimizer.OptimizerViewModel
import java.io.File
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Pure in-memory unit tests for Wave 4B-2 ([OptimizerViewModel]) running against isolated
 * Koin car scopes and fake domain ports (zero disk I/O, zero legacy singletons).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class Wave4B2ViewModelTest {

    private fun sampleMe7LogValues(): Map<Me7LogFileContract.Header, List<Double>> {
        val n = 40
        val rpms = (0 until n).map { 2500.0 + it * 100.0 }
        return mapOf(
            Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER to (0 until n).map { it * 0.1 },
            Me7LogFileContract.Header.RPM_COLUMN_HEADER to rpms,
            Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER to List(n) { 100.0 },
            Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER to List(n) { 1000.0 },
            Me7LogFileContract.Header.REQUESTED_PRESSURE_HEADER to List(n) { 2200.0 },
            Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to List(n) { 2150.0 },
            Me7LogFileContract.Header.WASTEGATE_DUTY_CYCLE_HEADER to List(n) { 68.0 },
            Me7LogFileContract.Header.REQUESTED_LOAD_HEADER to List(n) { 190.0 },
            Me7LogFileContract.Header.ACTUAL_LOAD_HEADER to List(n) { 182.0 },
            Me7LogFileContract.Header.ENGINE_LOAD_HEADER to List(n) { 182.0 },
            Me7LogFileContract.Header.SELECTED_GEAR_HEADER to List(n) { 3.0 }
        )
    }

    @Test
    fun `OptimizerViewModel analyzes ME7 logs, strips KFPBRK on duplicate KFURL, guards invalid params, and drops results on new BIN`(@TempDir tmp: File) = runTest {
        val binA = File(tmp, "551M_A.bin").apply { writeBytes(ByteArray(32)) }
        val binB = File(tmp, "551M_B.bin").apply { writeBytes(ByteArray(32)) }
        val logFile = File(tmp, "pull.csv").apply { writeText("rpm\n3000\n") }

        val rpmAxis = arrayOf(2000.0, 3000.0, 4000.0, 5000.0, 6000.0)
        val dutyAxis = arrayOf(10.0, 30.0, 50.0, 70.0, 90.0)
        val pressAxis = arrayOf(400.0, 800.0, 1200.0, 1600.0)
        val loadAxis = arrayOf(40.0, 80.0, 120.0, 160.0)

        val kfldrlDef = fakeTableDef("KFLDRL", unit = "%", rows = 5, cols = 5, zAddress = 0x1000)
        val kfldrlMap = Map3d(dutyAxis, rpmAxis, Array(5) { Array(5) { c -> dutyAxis[c] } })
        val kfldimxDef = fakeTableDef("KFLDIMX", unit = "%", rows = 5, cols = 4, zAddress = 0x2000)
        val kfldimxMap = Map3d(pressAxis, rpmAxis, Array(5) { r -> Array(4) { c -> 40.0 + r * 4.0 + c * 8.0 } })
        val kfpbrkDef = fakeTableDef("KFPBRK", unit = "-", rows = 5, cols = 4, zAddress = 0x3000)
        val kfpbrkMap = Map3d(loadAxis, rpmAxis, Array(5) { Array(4) { 1.0 } })
        val kfurlA = fakeTableDef("KFURL (A)", unit = "%/hPa", rows = 4, cols = 4, zAddress = 0x4000)
        val kfurlB = fakeTableDef("KFURL (B)", unit = "%/hPa", rows = 4, cols = 4, zAddress = 0x4100)
        val kfurlMap = Map3d(arrayOf(0.0, 10.0, 20.0, 30.0), arrayOf(1000.0, 2000.0, 3000.0, 4000.0), Array(4) { Array(4) { 0.106 } })

        val cal = FakeCalibrationRepository().apply {
            updateState {
                it.copy(
                    tables = listOf(
                        kfldrlDef to kfldrlMap,
                        kfldimxDef to kfldimxMap,
                        kfpbrkDef to kfpbrkMap,
                        kfurlA to kfurlMap,
                        kfurlB to kfurlMap
                    ),
                    tableDefinitions = listOf(kfldrlDef, kfldimxDef, kfpbrkDef, kfurlA, kfurlB),
                    binFile = binA,
                    mapSource = binA
                )
            }
            assignSlot(CalibrationMapSlot.KFLDRL, kfldrlDef to kfldrlMap)
            assignSlot(CalibrationMapSlot.KFLDIMX, kfldimxDef to kfldimxMap)
            assignSlot(CalibrationMapSlot.KFPBRK, kfpbrkDef to kfpbrkMap)
        }
        val settings = FakeCarSettingsRepository()
        val writer = FakeBinWriteGateway(
            WriteTarget.ToDraft(Draft(carId = "s4", number = 1, parent = 0, binFile = binA, createdAt = Instant.EPOCH))
        )
        val logsRepo = FakeLogSessionRepository().apply {
            nextOptimizerLogs = EcuLogAdapter.ParsedOptimizerLogs(me7FormatValues = sampleMe7LogValues())
        }
        val ws = FakeProjectWorkspaceRepository(
            ProjectWorkspaceState(openCarId = "s4", openCarFamily = EcuPlatform.ME7, binFile = binA)
        )

        val koinApp = MxTKoin.createApplication(
            listOf(
                fakeMxTModule(
                    dispatchers = TestDispatcherProvider(StandardTestDispatcher(testScheduler)),
                    calibration = cal,
                    binWriter = writer,
                    settings = settings,
                    workspace = ws,
                    logsFactory = { logsRepo }
                )
            )
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "opt-me7")
            val vm = scope.get<OptimizerViewModel> { parametersOf(ctx) }

            assertTrue(vm.uiState.value.hasKfpbrk)
            assertEquals(8, vm.uiState.value.tabTitles.size)
            assertTrue(vm.uiState.value.kfurlDefinedTwice)

            // Attach logs -> runs analysis and strips KFPBRK while KFURL is defined twice & unassigned
            vm.onToolLogsChanged(OptimizerToolLogsInput("rev0:pull.csv", listOf(logFile), "1 log from R0"))
            advanceUntilIdle()

            val res = vm.uiState.value.result
            assertNotNull(res)
            assertEquals(40, res.wotEntries.size)
            assertNull(res.kfpbrkMultipliers, "KFPBRK must be withheld while KFURL is defined twice and unassigned")
            assertTrue(res.warnings.firstOrNull()?.contains("KFURL is defined twice") == true)
            assertEquals(1, logsRepo.optimizerParseCalls)

            // Invalid/non-finite inputs must NOT poison saved OptimizerSettings
            vm.onToleranceMbarChanged("NaN")
            vm.onLdrxnTargetChanged("-50")
            vm.onKfldimxOverheadChanged("Infinity")
            vm.onMinThrottleAngleChanged("999")
            vm.onKfurlChanged("0")
            assertEquals(30.0, settings.loadOptimizerSettings().mapToleranceMbar)
            assertEquals(191.0, settings.loadOptimizerSettings().ldrxnTarget)
            assertEquals(8.0, settings.loadOptimizerSettings().kfldimxOverheadPercent)
            assertEquals(80.0, settings.loadOptimizerSettings().minThrottleAngle)
            assertEquals(0.106, settings.loadOptimizerSettings().kfurl)

            // Writing KFLDIMX goes through BinWriteGateway
            res.suggestedKfldimx?.let { suggested ->
                vm.writeSuggestedKfldimx(suggested)
                assertEquals(BinWriteStatus.Success, vm.uiState.value.kfldimxWriteStatus)
                assertEquals(1, writer.writtenSingles.size)
                assertEquals("KFLDIMX", writer.writtenSingles.single().first.tableName)
            }

            // #201: switching mapSource to a new BIN drops the old BIN's results synchronously!
            val gate = CompletableDeferred<Unit>()
            logsRepo.suspendGate = gate
            cal.updateState { it.copy(binFile = binB, mapSource = null) }
            assertNull(vm.uiState.value.result, "Opening another BIN must drop previous BIN's results immediately")
            assertFalse(vm.uiState.value.showProgress)

            // Publishing binB starts a fresh run; releasing gate completes it cleanly
            cal.updateState { it.copy(mapSource = binB) }
            assertTrue(vm.uiState.value.showProgress)
            gate.complete(Unit)
            advanceUntilIdle()
            assertNotNull(vm.uiState.value.result)
            assertFalse(vm.uiState.value.showProgress)

            vm.close()
            scope.close()
        } finally {
            koinApp.close()
        }
    }

    @Test
    fun `OptimizerViewModel batch writeSelectedChanges writes via BinWriteGateway and hides VE Model tab on MED17`(@TempDir tmp: File) = runTest {
        val bin = File(tmp, "404E.bin").apply { writeBytes(ByteArray(32)) }
        val kfldimxDef = fakeTableDef("KFLDIMX", unit = "%", rows = 2, cols = 2, zAddress = 0x2000)
        val kfldimxMap = Map3d(arrayOf(500.0, 1000.0), arrayOf(2000.0, 4000.0), arrayOf(arrayOf(50.0, 60.0), arrayOf(55.0, 65.0)))
        val suggested = Map3d(arrayOf(500.0, 1000.0), arrayOf(2000.0, 4000.0), arrayOf(arrayOf(52.0, 63.0), arrayOf(57.0, 68.0)))

        val cal = FakeCalibrationRepository().apply {
            updateState { it.copy(tables = listOf(kfldimxDef to kfldimxMap), tableDefinitions = listOf(kfldimxDef), binFile = bin, mapSource = bin) }
            assignSlot(CalibrationMapSlot.KFLDIMX, kfldimxDef to kfldimxMap)
        }
        val writer = FakeBinWriteGateway(
            WriteTarget.ToDraft(Draft(carId = "rs3", number = 1, parent = 0, binFile = bin, createdAt = Instant.EPOCH))
        )
        val ws = FakeProjectWorkspaceRepository(
            ProjectWorkspaceState(openCarId = "rs3", openCarFamily = EcuPlatform.MED17, binFile = bin)
        )

        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher(testScheduler)), cal, writer, workspace = ws))
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.MED17)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "opt-med17")
            val vm = scope.get<OptimizerViewModel> { parametersOf(ctx) }

            assertTrue(vm.uiState.value.isAdaptiveVe)
            assertFalse(vm.uiState.value.hasKfpbrk)
            assertEquals(7, vm.uiState.value.tabTitles.size)
            assertFalse("VE Model" in vm.uiState.value.tabTitles)

            val deltaMap = Map3d(arrayOf(500.0, 1000.0), arrayOf(2000.0, 4000.0), arrayOf(arrayOf(2.0, 3.0), arrayOf(2.0, 3.0)))
            val deltaPct = Map3d(arrayOf(500.0, 1000.0), arrayOf(2000.0, 4000.0), arrayOf(arrayOf(4.0, 5.0), arrayOf(3.6, 4.6)))
            val delta = domain.model.optimizer.MapDelta(
                mapName = "KFLDIMX",
                current = kfldimxMap,
                suggested = suggested,
                delta = deltaMap,
                deltaPercent = deltaPct,
                sampleCounts = Array(2) { IntArray(2) { 10 } },
                cellsWithData = 4,
                totalCells = 4,
                avgSamplesPerModifiedCell = 10.0
            )
            val change = SignalChain.Change(SignalChain.MapKey.KFLDIMX, "KFLDIMX", delta, "Boost headroom", SignalChain.LinkId.BOOST)
            val status = vm.writeSelectedChanges(listOf(change), kfldimxAxis = null)

            assertEquals("OK: 1 map(s) written to BIN successfully", status)
            assertEquals(1, writer.writtenBatches.size)
            assertEquals("KFLDIMX", writer.writtenBatches.single().second.single().first.tableName)

            val q0Def = fakeTableDef("KFLDRQ0", "KFLDRQ0", "%", rows = 2, cols = 2)
            val q0ZOnly = Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(12.0, 14.0), arrayOf(15.0, 18.0)))
            val pidOutcome = vm.writePidGainsBatch(listOf(q0Def to q0ZOnly))
            assertEquals(domain.port.BinWriteOutcome.Success, pidOutcome)
            assertEquals(2, writer.writtenBatches.size)
            assertEquals("KFLDRQ0", writer.writtenBatches.last().second.single().first.tableName)

            vm.close()
            scope.close()
        } finally {
            koinApp.close()
        }
    }
}
