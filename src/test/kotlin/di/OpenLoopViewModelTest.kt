package di

import data.contract.AfrLogFileContract
import data.contract.Me7LogFileContract
import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import data.project.CarContext
import data.project.draft.Draft
import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.port.AfrLogOutcome
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
import domain.port.OpenLoopFilterSettings
import domain.port.OpenLoopLogOutcome
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import ui.screens.openloop.OpenLoopViewModel
import java.io.File
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Pure fake-backed ViewModel tests for [OpenLoopViewModel]: zero disk parsing, zero `BinWriter`,
 * zero `OpenLoopLogParser`/`AfrLogParser`, zero `java.util.prefs`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class OpenLoopViewModelTest {

    private fun syntheticMlhfm(): Pair<TableDefinition, Map3d> {
        val voltages = Array(16) { i -> 0.5 + i * 0.3 }
        val flows = Array(16) { i -> arrayOf(10.0 + i * 35.0) }
        return fakeTableDef("MLHFM", "MAF linearization", "kg/h", rows = 16, cols = 1) to
            Map3d(emptyArray(), voltages, flows)
    }

    private fun syntheticMe7Log(includeWideband: Boolean = false): Map<Me7LogFileContract.Header, List<Double>> {
        val n = 60
        val times = List(n) { i -> i * 0.05 }
        val rpms = List(n) { i -> 2500.0 + i * 70.0 }
        val tps = List(n) { 95.0 }
        val lambdaActive = List(n) { 0.0 }
        val reqLambda = List(n) { 0.80 }
        val voltage = List(n) { i -> 1.8 + (i.toDouble() / n) * 2.6 }
        val mafGs = List(n) { i -> 40.0 + i * 3.0 }
        val injMs = List(n) { i -> 8.0 + i * 0.15 }
        val baro = List(n) { 1013.0 }
        val absBoost = List(n) { 2100.0 }
        return buildMap {
            put(Me7LogFileContract.Header.START_TIME_HEADER, listOf(0.0))
            put(Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER, times)
            put(Me7LogFileContract.Header.RPM_COLUMN_HEADER, rpms)
            put(Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER, tps)
            put(Me7LogFileContract.Header.LAMBDA_CONTROL_ACTIVE_HEADER, lambdaActive)
            put(Me7LogFileContract.Header.REQUESTED_LAMBDA_HEADER, reqLambda)
            put(Me7LogFileContract.Header.STFT_COLUMN_HEADER, List(n) { 1.0 })
            put(Me7LogFileContract.Header.LTFT_COLUMN_HEADER, List(n) { 1.0 })
            put(Me7LogFileContract.Header.MAF_VOLTAGE_HEADER, voltage)
            put(Me7LogFileContract.Header.MAF_GRAMS_PER_SECOND_HEADER, mafGs)
            put(Me7LogFileContract.Header.FUEL_INJECTOR_ON_TIME_HEADER, injMs)
            put(Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER, baro)
            put(Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER, absBoost)
            if (includeWideband) {
                put(Me7LogFileContract.Header.WIDE_BAND_O2_HEADER, List(n) { 0.84 })
            }
        }
    }

    private fun syntheticExternalAfrLog(): Map<String, List<Double>> {
        val n = 60
        return mapOf(
            AfrLogFileContract.START_TIME to listOf(0.0),
            AfrLogFileContract.TIMESTAMP to List(n) { i -> i * 0.05 },
            AfrLogFileContract.RPM_HEADER to List(n) { i -> 2500.0 + i * 70.0 },
            AfrLogFileContract.TPS_HEADER to List(n) { 95.0 },
            AfrLogFileContract.AFR_HEADER to List(n) { 12.2 },
            AfrLogFileContract.BOOST_HEADER to List(n) { 16.0 }
        )
    }

    @Test
    fun `loads ME7 and AFR logs, computes correction and airflow, fits polynomial, and writes via BinWriteGateway`(
        @TempDir tmp: File
    ) = runTest {
        val bin = File(tmp, "r1.bin").apply { writeBytes(ByteArray(16)) }
        val mlhfm = syntheticMlhfm()
        val cal = FakeCalibrationRepository(CalibrationState(tables = listOf(mlhfm), binFile = bin, mapSource = bin))
        cal.assignSlot(CalibrationMapSlot.MLHFM, mlhfm)
        val writer = FakeBinWriteGateway(
            WriteTarget.ToDraft(Draft(carId = "car-1", number = 1, parent = 0, binFile = bin, createdAt = Instant.EPOCH))
        )
        val settings = FakeCarSettingsRepository(
            initialOpenLoop = OpenLoopFilterSettings(minMe7Points = 10, minAfrPoints = 10)
        )
        val logsRepo = FakeLogSessionRepository().apply {
            nextOpenLoopOutcome = OpenLoopLogOutcome.Loaded(syntheticMe7Log())
            nextAfrOutcome = AfrLogOutcome.Loaded(syntheticExternalAfrLog())
        }

        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher(testScheduler)), cal, writer, settings) { logsRepo })
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "ol-happy")
            val vm = scope.get<OpenLoopViewModel> { parametersOf(ctx) }

            assertTrue(vm.uiState.value.hasMap)
            assertFalse(vm.uiState.value.isTabEnabled(1))

            vm.onMe7ToolLogsChanged("rev0:me7", File(tmp, "me7.csv"), "me7.csv")
            vm.onAfrToolLogsChanged("rev0:afr", File(tmp, "afr.csv"), "afr.csv")
            advanceUntilIdle()

            val state = vm.uiState.value
            assertTrue(state.hasMe7Logs)
            assertTrue(state.hasAfrLogs)
            assertNotNull(state.correction, "Expected open-loop MLHFM correction")
            assertNotNull(state.airflowEstimation, "Expected airflow estimation")
            assertTrue(state.isTabEnabled(1))
            assertTrue(state.isTabEnabled(2))
            assertTrue(state.fuelingPlot.desiredAfrSeries.isNotEmpty())
            assertTrue(state.fuelingPlot.actualAfrSeries.isNotEmpty())

            // Invalid degree surfaces fitError
            vm.fitPolynomial("abc", enforceMonotone = false)
            assertNotNull(vm.uiState.value.fitError)

            // Valid degree fits polynomial and clears fitError
            vm.fitPolynomial("5", enforceMonotone = true)
            assertNull(vm.uiState.value.fitError)
            assertTrue(vm.uiState.value.correction!!.fitMlhfm.yAxis.isNotEmpty())

            // Both write actions route through FakeBinWriteGateway
            assertEquals(BinWriteOutcome.Success, vm.writeFromMlhfmTab())
            assertEquals(BinWriteOutcome.Success, vm.writeFromCorrectionTab())
            assertEquals(2, writer.writtenSingles.size)
            assertEquals("MLHFM", writer.writtenSingles.first().first.tableName)

            vm.close()
            scope.close()
        } finally {
            koinApp.close()
        }
    }

    @Test
    fun `embedded wideband ME7 log derives AFR directly and respects updated stoichAfr`() = runTest {
        val mlhfm = syntheticMlhfm()
        val cal = FakeCalibrationRepository(CalibrationState(tables = listOf(mlhfm)))
        cal.assignSlot(CalibrationMapSlot.MLHFM, mlhfm)
        val settings = FakeCarSettingsRepository(
            initialOpenLoop = OpenLoopFilterSettings(minMe7Points = 10, minAfrPoints = 10, stoichAfr = 14.7)
        )
        val logsRepo = FakeLogSessionRepository().apply {
            nextOpenLoopOutcome = OpenLoopLogOutcome.Loaded(syntheticMe7Log(includeWideband = true))
        }

        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher(testScheduler)), cal, settings = settings) { logsRepo })
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "ol-wb")
            val vm = scope.get<OpenLoopViewModel> { parametersOf(ctx) }

            vm.onMe7ToolLogsChanged("rev0:wb", File("wb.csv"), "wb.csv")
            advanceUntilIdle()

            val afrBefore = vm.uiState.value.afrLogMap[AfrLogFileContract.AFR_HEADER]!!.first()
            assertEquals(0.84 * 14.7, afrBefore, 1e-6)
            assertNotNull(vm.uiState.value.correction)

            // Switch to E85 stoich AFR via settings repository -> embedded AFR recomputes
            vm.saveFilterSettings(vm.uiState.value.filterSettings.copy(stoichAfr = 9.765))
            advanceUntilIdle()

            val afrAfter = vm.uiState.value.afrLogMap[AfrLogFileContract.AFR_HEADER]!!.first()
            assertEquals(0.84 * 9.765, afrAfter, 1e-6)

            vm.close()
            scope.close()
        } finally {
            koinApp.close()
        }
    }

    @Test
    fun `closing CarScope mid-parse cancels in-flight open-loop load cleanly`() = runTest {
        val mlhfm = syntheticMlhfm()
        val cal = FakeCalibrationRepository(CalibrationState(tables = listOf(mlhfm)))
        cal.assignSlot(CalibrationMapSlot.MLHFM, mlhfm)
        val gate = CompletableDeferred<Unit>()
        val logsRepo = FakeLogSessionRepository().apply {
            suspendGate = gate
            nextOpenLoopOutcome = OpenLoopLogOutcome.Loaded(syntheticMe7Log(includeWideband = true))
        }

        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher(testScheduler)), cal, logsFactory = { logsRepo }))
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "ol-cancel")
            val vm = scope.get<OpenLoopViewModel> { parametersOf(ctx) }

            vm.onMe7ToolLogsChanged("rev0:slow", File("slow.csv"), "slow.csv")
            testScheduler.runCurrent()
            assertEquals(1, logsRepo.openLoopLoadCalls)

            scope.close()
            gate.complete(Unit)
            advanceUntilIdle()

            assertNull(vm.uiState.value.correction, "Cancelled open-loop load must never populate correction after CarScope close")
        } finally {
            koinApp.close()
        }
    }
}
