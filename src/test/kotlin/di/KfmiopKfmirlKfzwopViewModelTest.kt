package di

import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import data.project.CarContext
import data.project.draft.Draft
import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.model.kfmiop.Kfmiop
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
import domain.port.KfmiopSettings
import domain.port.SharedWorkspaceValue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import ui.screens.kfmiop.KfmiopViewModel
import ui.screens.kfmirl.KfmirlViewModel
import ui.screens.kfzwop.KfzwopViewModel
import java.io.File
import java.time.Instant
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Pure fake-backed ViewModel tests covering the full KFMIOP ↔ KFMIRL ↔ KFZWOP calibration
 * triad across [FakeCalibrationRepository], [FakeSharedAxisWorkspace], [FakeBinWriteGateway],
 * [FakeCarSettingsRepository], and [FakeLogSessionRepository].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class KfmiopKfmirlKfzwopViewModelTest {

    private fun syntheticKfmiop(
        xAddr: Int = 0x1000,
        yAddr: Int = 0x2000,
        zAddr: Int = 0x3000
    ): Pair<TableDefinition, Map3d> {
        val xLoad = arrayOf(20.0, 60.0, 100.0, 150.0, 190.0)
        val yRpm = arrayOf(1000.0, 2500.0, 4500.0, 6500.0)
        val zTorque = Array(yRpm.size) { r ->
            Array(xLoad.size) { c -> 10.0 + c * 18.0 + r * 1.5 }
        }
        val def = fakeTableDef(
            name = "KFMIOP",
            description = "Optimal engine torque",
            unit = "%",
            rows = yRpm.size,
            cols = xLoad.size,
            xAddress = xAddr,
            yAddress = yAddr,
            zAddress = zAddr,
            xUnit = "%",
            yUnit = "1/min"
        )
        return def to Map3d(xLoad, yRpm, zTorque)
    }

    private fun syntheticKfmirl(
        yRpm: Array<Double> = arrayOf(1000.0, 2500.0, 4500.0, 6800.0),
        xAddr: Int = 0x4000,
        yAddr: Int = 0x4100,
        zAddr: Int = 0x4200
    ): Pair<TableDefinition, Map3d> {
        val xTorque = arrayOf(10.0, 30.0, 50.0, 70.0, 88.0)
        val zLoad = Array(yRpm.size) { r ->
            Array(xTorque.size) { c -> 20.0 + c * 40.0 + r * 2.0 }
        }
        val def = fakeTableDef(
            name = "KFMIRL",
            description = "Target filling",
            unit = "%",
            rows = yRpm.size,
            cols = xTorque.size,
            xAddress = xAddr,
            yAddress = yAddr,
            zAddress = zAddr,
            xUnit = "%",
            yUnit = "1/min"
        )
        return def to Map3d(xTorque, yRpm, zLoad)
    }

    private fun syntheticKfzwop(
        name: String = "KFZWOP",
        description: String = "Optimal ignition angle",
        xLoad: Array<Double> = arrayOf(20.0, 60.0, 100.0, 150.0, 190.0),
        yRpm: Array<Double> = arrayOf(1000.0, 2500.0, 4500.0, 6500.0),
        xAddr: Int = 0x1000, // shares KFMIOP X-axis storage by default!
        yAddr: Int = 0x2000, // shares KFMIOP Y-axis storage by default!
        zAddr: Int = 0x5000
    ): Pair<TableDefinition, Map3d> {
        val zIgn = Array(yRpm.size) { r ->
            Array(xLoad.size) { c -> 38.0 - c * 4.0 + r * 1.5 }
        }
        val def = fakeTableDef(
            name = name,
            description = description,
            unit = "deg",
            rows = yRpm.size,
            cols = xLoad.size,
            xAddress = xAddr,
            yAddress = yAddr,
            zAddress = zAddr,
            xUnit = "%",
            yUnit = "1/min"
        )
        return def to Map3d(xLoad, yRpm, zIgn)
    }

    @Test
    fun `KFMIOP to KFMIRL workspace handoff syncs RPM only when edited, and surfaces Dropped reason`(
        @TempDir tmp: File
    ) = runTest {
        val bin = File(tmp, "r1.bin").apply { writeBytes(ByteArray(64)) }
        val kfmiop = syntheticKfmiop()
        val kfmirl = syntheticKfmirl(yRpm = arrayOf(1000.0, 2500.0, 4500.0, 6800.0)) // intentionally differs at top RPM (6800 vs 6500)
        val cal = FakeCalibrationRepository(
            CalibrationState(
                tables = listOf(kfmiop, kfmirl),
                tableDefinitions = listOf(kfmiop.first, kfmirl.first),
                binFile = bin,
                mapSource = bin
            )
        )
        cal.assignSlot(CalibrationMapSlot.KFMIOP, kfmiop)
        cal.assignSlot(CalibrationMapSlot.KFMIRL, kfmirl)

        val writer = FakeBinWriteGateway(
            WriteTarget.ToDraft(Draft(carId = "car-1", number = 1, parent = 0, binFile = bin, createdAt = Instant.EPOCH))
        )
        val settings = FakeCarSettingsRepository(initialKfmiop = KfmiopSettings(maxMapPressure = 3000.0, maxBoostPressure = 2500.0))
        val workspace = FakeSharedAxisWorkspace()

        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher(testScheduler)), cal, writer, settings, workspace))
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "triad-sync")
            val iopVm = scope.get<KfmiopViewModel> { parametersOf(ctx) }
            val irlVm = scope.get<KfmirlViewModel> { parametersOf(ctx) }
            advanceUntilIdle()

            // 1) KFMIOP published calculated map (without editing KFMIOP RPM axis)
            assertTrue(workspace.currentKfmiopCalculated is SharedWorkspaceValue.Available)
            assertTrue(irlVm.uiState.value.calculatedKfmiopResult is SharedWorkspaceValue.Available)

            // Using calculated KFMIOP when only boost/load changed must NOT clobber KFMIRL's stock 6800 RPM
            irlVm.useCalculatedKfmiop()
            assertEquals("Using calculated KFMIOP output", irlVm.uiState.value.workspaceStatus)
            assertContentEquals(arrayOf(1000.0, 2500.0, 4500.0, 6800.0), irlVm.uiState.value.editedYAxis[0])

            // 2) Now edit KFMIOP's RPM axis to 9000 RPM -> KFMIRL "Use in KFMIRL" MUST sync 9000 RPM
            val edited9000 = arrayOf(1000.0, 3000.0, 6000.0, 9000.0)
            iopVm.updateEditedYAxis(arrayOf(edited9000))
            advanceUntilIdle()

            irlVm.useCalculatedKfmiop()
            assertContentEquals(edited9000, irlVm.uiState.value.editedYAxis[0])
            assertNotNull(irlVm.uiState.value.finalOutputKfmirl)

            // Write KFMIRL through FakeBinWriteGateway
            irlVm.requestWrite()
            assertNotNull(irlVm.uiState.value.pendingWrite)
            assertEquals(BinWriteOutcome.Success, irlVm.confirmWrite())
            assertEquals(1, writer.writtenBatches.size)
            assertEquals("KFMIRL", writer.writtenBatches.single().second.first().first.tableName)

            // 3) External BIN modification drops workspace -> KFMIRL exposes Dropped reason cleanly
            workspace.dropKfmiopCalculated("the BIN was modified outside MxT")
            advanceUntilIdle()
            val dropped = irlVm.uiState.value.calculatedKfmiopResult as? SharedWorkspaceValue.Dropped
            assertNotNull(dropped)
            assertEquals("the BIN was modified outside MxT", dropped.reason)

            iopVm.close()
            irlVm.close()
            scope.close()
        } finally {
            koinApp.close()
        }
    }

    @Test
    fun `KFMIOP MED17 MDNORM auto-fit writes atomic 2-table batch and cancels envelope load on CarScope close`(
        @TempDir tmp: File
    ) = runTest {
        val bin = File(tmp, "med17.bin").apply { writeBytes(ByteArray(64)) }
        val kfmiop = syntheticKfmiop()
        val mdnormDef = fakeTableDef(
            name = "MDNORM",
            description = "Max torque normalization MDNORM",
            unit = "Nm",
            rows = 1,
            cols = 1,
            xAddress = 0,
            yAddress = 0,
            zAddress = 0x6000
        )
        val mdnorm = mdnormDef to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(600.0)))

        val cal = FakeCalibrationRepository(
            CalibrationState(
                tables = listOf(kfmiop, mdnorm),
                tableDefinitions = listOf(kfmiop.first, mdnorm.first),
                binFile = bin,
                mapSource = bin
            )
        )
        cal.assignSlot(CalibrationMapSlot.KFMIOP, kfmiop)

        val writer = FakeBinWriteGateway(
            WriteTarget.ToDraft(Draft(carId = "s6", number = 1, parent = 0, binFile = bin, createdAt = Instant.EPOCH))
        )
        val settings = FakeCarSettingsRepository(
            initialKfmiop = KfmiopSettings(maxMapPressure = 3000.0, maxBoostPressure = 3600.0)
        )
        val gate = CompletableDeferred<Unit>()
        val logsRepo = FakeLogSessionRepository().apply {
            suspendGate = gate
            nextKfmiopEnvelope = Kfmiop.LoggedEnvelopeSummary(
                wotSampleCount = 120,
                peakLoadPercent = 320.0,
                p95LoadPercent = 310.0,
                peakBoostMbarAbs = 3400.0,
                peakRpm = 6800.0,
                meanFupsrls = 0.112,
                meanPbrintsMbar = 45.0,
                currentLoadCeiling = 190.0,
                currentRpmCeiling = 6500.0,
                exceedsCurrentLoadCeiling = true,
                exceedsCurrentRpmCeiling = false
            )
        }

        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher(testScheduler)), cal, writer, settings, logsFactory = { logsRepo }))
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.MED17)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "med17-mdnorm")
            val vm = scope.get<KfmiopViewModel> { parametersOf(ctx) }

            assertTrue(vm.uiState.value.supportsMdnormScaling)
            assertEquals(600.0, vm.uiState.value.currentMdnormNm)
            assertTrue(vm.uiState.value.needsHigherMdnorm, "High boost target should exceed 100% torque and request higher MDNORM")

            // Auto-fit MDNORM brings torque back inside encodable range and writes atomically
            vm.autoFitMdnorm()
            assertTrue(vm.uiState.value.mdnormChanged)
            assertNull(vm.uiState.value.torqueRefusal)
            assertTrue(vm.uiState.value.canWrite)

            vm.requestWrite()
            val pending = vm.uiState.value.pendingWrite
            assertNotNull(pending)
            assertTrue(pending.baseText.contains("MDNORM"))
            assertEquals(BinWriteOutcome.Success, vm.confirmWrite())
            val batchNames = writer.writtenBatches.single().second.map { it.first.tableName }
            assertEquals(listOf("KFMIOP", "MDNORM"), batchNames)

            // Start async MED17 log envelope summary and close CarScope mid-flight -> must cancel cleanly
            vm.syncMed17Logs("rev0:ds1", listOf(File(tmp, "ds1.csv")))
            testScheduler.runCurrent()
            assertEquals(1, logsRepo.envelopeCalls)
            scope.close()
            gate.complete(Unit)
            advanceUntilIdle()
            assertNull(vm.uiState.value.loggedEnvelope, "Cancelled envelope load must not emit after CarScope close")
        } finally {
            koinApp.close()
        }
    }

    @Test
    fun `KFZWOP enforces KFMIOP-first order guard, MED17 4-mode variants, and paste dimension validation`(
        @TempDir tmp: File
    ) = runTest {
        val bin = File(tmp, "me7.bin").apply { writeBytes(ByteArray(64)) }
        val kfmiop = syntheticKfmiop(xAddr = 0x1000, yAddr = 0x2000, zAddr = 0x3000)
        val kfzwop = syntheticKfzwop(xAddr = 0x1000, yAddr = 0x2000, zAddr = 0x5000)

        val cal = FakeCalibrationRepository(
            CalibrationState(
                tables = listOf(kfmiop, kfzwop),
                tableDefinitions = listOf(kfmiop.first, kfzwop.first),
                binFile = bin,
                mapSource = bin
            )
        )
        cal.assignSlot(CalibrationMapSlot.KFMIOP, kfmiop)
        cal.assignSlot(CalibrationMapSlot.KFZWOP, kfzwop)

        val writer = FakeBinWriteGateway(
            WriteTarget.ToDraft(Draft(carId = "s4", number = 1, parent = 0, binFile = bin, createdAt = Instant.EPOCH))
        )
        val workspace = FakeSharedAxisWorkspace()

        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher(testScheduler)), cal, writer, sharedAxes = workspace))
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "zwop-order")
            val vm = scope.get<KfzwopViewModel> { parametersOf(ctx) }

            // Paste wrong dimensions -> returns clear error without mutating map
            val wrongSize = Map3d(arrayOf(10.0, 20.0), arrayOf(1000.0, 2000.0), arrayOf(arrayOf(1.0, 2.0), arrayOf(3.0, 4.0)))
            val pasteErr = vm.pasteMap(wrongSize)
            assertNotNull(pasteErr)
            assertTrue(pasteErr.contains("2×2"))

            // Pending recalculated KFMIOP load axis in workspace + KFZWOP edited on same shared storage
            val newLoadAxis = arrayOf(20.0, 75.0, 130.0, 190.0, 250.0)
            workspace.setKfmiopEditedXAxis(newLoadAxis)
            advanceUntilIdle()

            vm.applySyncXAxis(newLoadAxis)
            assertContentEquals(newLoadAxis, vm.uiState.value.editedXAxis[0])

            // Writing KFZWOP before KFMIOP is written must be refused by KFMIOP-first guard!
            vm.requestWrite()
            val refusedPending = vm.uiState.value.pendingWrite
            assertNotNull(refusedPending)
            assertTrue(refusedPending.kfmiopFirstRefused)
            assertNull(vm.confirmWrite())
            assertTrue(vm.uiState.value.showKfmiopFirstRefusal)
            assertEquals(0, writer.writtenBatches.size)
            vm.dismissKfmiopFirstRefusal()

            // Once KFMIOP in the BIN catches up to newLoadAxis, KFZWOP write proceeds cleanly
            val updatedKfmiop = kfmiop.first to Map3d(newLoadAxis, kfmiop.second.yAxis, kfmiop.second.zAxis)
            cal.updateState { it.copy(tables = listOf(updatedKfmiop, kfzwop)) }
            cal.assignSlot(CalibrationMapSlot.KFMIOP, updatedKfmiop)
            advanceUntilIdle()

            vm.requestWrite()
            assertFalse(vm.uiState.value.pendingWrite!!.kfmiopFirstRefused)
            assertEquals(BinWriteOutcome.Success, vm.confirmWrite())
            assertEquals(1, writer.writtenBatches.size)

            vm.close()
            scope.close()
        } finally {
            koinApp.close()
        }
    }

    @Test
    fun `KFZWOP on MED17 discovers 4 mode variants and disables load-axis stretch across different lengths`() = runTest {
        val native = syntheticKfzwop("Opt model ref ignition", "TrqMod_agOpt_GM", xLoad = arrayOf(20.0, 60.0, 100.0, 140.0), zAddr = 0x5000)
        val gdi = syntheticKfzwop("Opt model ref ignition BDE op", "TrqMod_agOptGDI_GM", xLoad = arrayOf(20.0, 60.0, 100.0, 140.0), zAddr = 0x5200)
        val pfi = syntheticKfzwop("Opt model ref ignition SRE op", "TrqMod_agOptPFI_GM", xLoad = arrayOf(20.0, 60.0, 100.0, 140.0), zAddr = 0x5400)
        val gdiPfi = syntheticKfzwop("Opt model ref ignition BDE must be able to SRE", "TrqMod_agOptGDIPFI_GM", xLoad = arrayOf(20.0, 60.0, 100.0, 140.0), zAddr = 0x5600)

        val cal = FakeCalibrationRepository(
            CalibrationState(
                tables = listOf(native, gdi, pfi, gdiPfi),
                tableDefinitions = listOf(native.first, gdi.first, pfi.first, gdiPfi.first)
            )
        )
        cal.assignSlot(CalibrationMapSlot.KFZWOP, native)

        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher(testScheduler)), cal))
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.MED17)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "zwop-med17")
            val vm = scope.get<KfzwopViewModel> { parametersOf(ctx) }

            assertTrue(vm.uiState.value.hasDualInjectionVariants)
            assertFalse(vm.uiState.value.stretchLoadAxis)
            assertEquals(4, vm.uiState.value.med17Variants.count { it.second != null })

            // Switching variant chip updates selected map via CalibrationRepository.selectMap
            vm.selectKfzwopMap(pfi.first)
            advanceUntilIdle()
            assertEquals("Opt model ref ignition SRE op", vm.uiState.value.kfzwopMapName)

            // Different-length KFMIOP load axis must NOT stretch MED17's shared SRLOPUW axis
            val beforeX = vm.uiState.value.editedXAxis[0].copyOf()
            vm.applySyncXAxis(arrayOf(20.0, 60.0, 100.0, 150.0, 220.0, 300.0))
            assertContentEquals(beforeX, vm.uiState.value.editedXAxis[0])

            vm.close()
            scope.close()
        } finally {
            koinApp.close()
        }
    }

    @Test
    fun `KFMIOP projects post-write BIN re-read synchronously without waiting for default dispatcher`() = runTest {
        val kfmiopInitial = syntheticKfmiop()
        val cal = FakeCalibrationRepository(
            CalibrationState(
                tables = listOf(kfmiopInitial),
                tableDefinitions = listOf(kfmiopInitial.first)
            )
        )
        cal.assignSlot(CalibrationMapSlot.KFMIOP, kfmiopInitial)

        // Paused StandardTestDispatcher guarantees that any StateFlow collector resuming on
        // session.dispatchers.default will NOT run until advanceUntilIdle().
        val pausedDispatcher = StandardTestDispatcher(testScheduler)
        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(pausedDispatcher), cal))
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.ME7)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "sync-reread")
            val vm = scope.get<KfmiopViewModel> { parametersOf(ctx) }
            assertEquals(10.0, vm.uiState.value.normalizedKfmiop?.zAxis?.get(0)?.get(0))

            // Simulate BinParser re-reading updated bytes after a BIN write
            val updatedZ = kfmiopInitial.second.zAxis.map { it.copyOf() }.toTypedArray()
            updatedZ[0][0] = 2.96
            val kfmiopAfterWrite = kfmiopInitial.first to Map3d(
                kfmiopInitial.second.xAxis,
                kfmiopInitial.second.yAxis,
                updatedZ
            )
            cal.updateState { it.copy(tables = listOf(kfmiopAfterWrite)) }
            cal.assignSlot(CalibrationMapSlot.KFMIOP, kfmiopAfterWrite)

            // Intentionally do NOT call advanceUntilIdle() — UI state must already match the
            // newly parsed BIN bytes synchronously on the emitter stack.
            assertEquals(
                2.96,
                vm.uiState.value.normalizedKfmiop?.zAxis?.get(0)?.get(0),
                "Post-write BIN re-read must project synchronously without a dispatcher-hop stale window"
            )

            vm.close()
            scope.close()
        } finally {
            koinApp.close()
        }
    }

    @Test
    fun `KFMIOP ViewModel allows 100 pct torque on truncated 16-bit XDF slope without MDNORM refusal`(@TempDir tmp: File) = runTest {
        val bin = File(tmp, "med17_trunc.bin").apply { writeBytes(ByteArray(64)) }
        val base = syntheticKfmiop()
        // Truncated 16-bit torque slope (e.g., MED9 1K090711S.xdf X*0.001525878906): zMax = 99.99847410471,
        // so 100.0% exceeds zMax by 100/65536 + 1.64e-8% (within single-count rounding slack, < 100/65536 + 1e-6).
        val truncZMax = 65535.0 * 0.001525878906
        val mdnormDef = fakeTableDef("MDNORM", "MDNORM", "Nm", 1, 1, 0, 0, 0x6000)
        val mdnorm = mdnormDef to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(600.0)))
        val cal = FakeCalibrationRepository(
            CalibrationState(
                tables = listOf(base, mdnorm),
                tableDefinitions = listOf(base.first, mdnorm.first),
                binFile = bin,
                mapSource = bin
            )
        )
        cal.assignSlot(CalibrationMapSlot.KFMIOP, base)
        val writer = FakeBinWriteGateway(
            WriteTarget.ToDraft(Draft(carId = "s7", number = 1, parent = 0, binFile = bin, createdAt = Instant.EPOCH))
        ).apply {
            encodableRangeResolver = { axis ->
                when (axis.unit) {
                    "%" -> 0.0..truncZMax
                    "Nm" -> 0.0..2550.0
                    else -> 0.0..65535.0
                }
            }
        }
        // maxMapPressure == maxBoostPressure -> Kfmiop peak cell hits exactly 100.0%
        val settings = FakeCarSettingsRepository(
            initialKfmiop = KfmiopSettings(maxMapPressure = 3000.0, maxBoostPressure = 3000.0)
        )
        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(TestDispatcherProvider(StandardTestDispatcher(testScheduler)), cal, writer, settings))
        )
        try {
            val ctx = CarContext.forPlatform(EcuPlatform.MED17)
            val (scope, _) = MxTKoin.openCarScope(koinApp.koin, ctx, "med17-trunc-slope")
            val vm = scope.get<KfmiopViewModel> { parametersOf(ctx) }
            val state = vm.uiState.value
            assertNull(state.torqueRefusal, "100% torque on truncated 16-bit slope must not be refused: ${state.torqueRefusal}")
            assertFalse(state.needsHigherMdnorm, "100% torque on truncated 16-bit slope must not demand higher MDNORM")
            assertTrue(state.canWrite)
            assertNotNull(state.atMaximumNotice)
            val displayedPeak = state.finalOutputKfmiop!!.zAxis.flatMap { it.asList() }.max()
            assertEquals(100.0, displayedPeak, 1e-12, "Displayed KFMIOP must remain unclamped at 100.0%")
            val cappedPeak = state.writableKfmiop!!.zAxis.flatMap { it.asList() }.max()
            assertEquals(truncZMax, cappedPeak, 1e-12, "Writable map must cap 100% cell to truncZMax")

            // Genuine overflow just beyond 1 count (~1.33 counts above truncZMax: 3000.015/3000 -> 100.0005%,
            // strictly between 1 count + 1e-6 and 1.5 counts) must STILL refuse and request higher MDNORM
            vm.updateDesiredMaxBoostPressure("3000.015")
            advanceUntilIdle()
            assertNotNull(vm.uiState.value.torqueRefusal)
            assertTrue(vm.uiState.value.needsHigherMdnorm)
            assertFalse(vm.uiState.value.canWrite)

            vm.close()
            scope.close()
        } finally {
            koinApp.close()
        }
    }
}
