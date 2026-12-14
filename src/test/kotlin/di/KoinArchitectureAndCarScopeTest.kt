package di

import data.model.EcuPlatform
import data.project.CarContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import org.koin.core.parameter.parametersOf
import ui.screens.closedloop.ClosedLoopViewModel
import ui.screens.configuration.ConfigurationViewModel
import ui.screens.dualinjection.DualInjectionViewModel
import ui.screens.fueling.FuelingViewModel
import ui.screens.fueltrim.FuelTrimViewModel
import ui.screens.kfmiop.KfmiopViewModel
import ui.screens.kfmirl.KfmirlViewModel
import ui.screens.kfvpdksd.KfvpdksdViewModel
import ui.screens.kfzw.KfzwViewModel
import ui.screens.kfzwop.KfzwopViewModel
import ui.screens.krkte.KrkteViewModel
import ui.screens.ldrpid.LdrpidViewModel
import ui.screens.logger.LoggerViewModel
import ui.screens.me7maps.Me7ProtectionViewModel
import ui.screens.mlhfm.MlhfmViewModel
import ui.screens.openloop.OpenLoopViewModel
import ui.screens.optimizer.OptimizerViewModel
import ui.screens.plotter.LogPlotterViewModel
import ui.screens.plsol.PlsolViewModel
import ui.screens.simulator.SimulatorViewModel
import ui.screens.wdkugdn.WdkugdnViewModel
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

/**
 * Architectural & lifecycle contract tests for the Koin DI composition root and layered
 * Clean Architecture vertical slices.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class KoinArchitectureAndCarScopeTest {

    @Test
    fun `production Koin module resolves AppScope, isolated CarScopes, and all migrated ViewModels`() {
        val koinApp = MxTKoin.createApplication(listOf(mxTAppModule))
        try {
            val koin = koinApp.koin
            val me7Ctx = CarContext.forPlatform(EcuPlatform.ME7)
            val med17Ctx = CarContext.forPlatform(EcuPlatform.MED17)

            val (me7Scope, me7Session) = MxTKoin.openCarScope(koin, me7Ctx, keyPrefix = "test-me7")
            val (med17Scope, med17Session) = MxTKoin.openCarScope(koin, med17Ctx, keyPrefix = "test-med17")

            assertNotSame(me7Session, med17Session)
            assertNotSame(me7Session.logs, med17Session.logs)
            assertEquals(EcuPlatform.ME7, me7Session.ecuModule.platform)
            assertEquals(EcuPlatform.MED17, med17Session.ecuModule.platform)

            val clVm = me7Scope.get<ClosedLoopViewModel> { parametersOf(me7Ctx) }
            val olVm = me7Scope.get<OpenLoopViewModel> { parametersOf(me7Ctx) }
            val kfmiopVm = me7Scope.get<KfmiopViewModel> { parametersOf(me7Ctx) }
            val kfmirlVm = me7Scope.get<KfmirlViewModel> { parametersOf(me7Ctx) }
            val kfzwopVm = me7Scope.get<KfzwopViewModel> { parametersOf(me7Ctx) }
            val mlhfmVm = me7Scope.get<MlhfmViewModel> { parametersOf(me7Ctx) }
            val plsolVm = me7Scope.get<PlsolViewModel> { parametersOf(me7Ctx) }
            val kfvpdksdVm = me7Scope.get<KfvpdksdViewModel> { parametersOf(me7Ctx) }
            val kfzwVm = me7Scope.get<KfzwViewModel> { parametersOf(me7Ctx) }
            val krkteVm = me7Scope.get<KrkteViewModel> { parametersOf(me7Ctx) }
            val fuelingVm = me7Scope.get<FuelingViewModel> { parametersOf(me7Ctx) }
            val me7ProtVm = me7Scope.get<Me7ProtectionViewModel> { parametersOf(me7Ctx) }
            val wdkugdnVm = me7Scope.get<WdkugdnViewModel> { parametersOf(me7Ctx) }
            val ldrpidVm = me7Scope.get<LdrpidViewModel> { parametersOf(me7Ctx) }
            val cfgVm = me7Scope.get<ConfigurationViewModel> { parametersOf(me7Ctx) }
            val simVm = me7Scope.get<SimulatorViewModel> { parametersOf(me7Ctx) }
            val optVm = me7Scope.get<OptimizerViewModel> { parametersOf(me7Ctx) }
            val plotterVm = me7Scope.get<LogPlotterViewModel> { parametersOf(me7Ctx) }
            val loggerVm = me7Scope.get<LoggerViewModel> { parametersOf(me7Ctx) }
            val ftVm = med17Scope.get<FuelTrimViewModel> { parametersOf(med17Ctx) }
            val med17PlsolVm = med17Scope.get<PlsolViewModel> { parametersOf(med17Ctx) }
            val med17KfzwVm = med17Scope.get<KfzwViewModel> { parametersOf(med17Ctx) }
            val med17KrkteVm = med17Scope.get<KrkteViewModel> { parametersOf(med17Ctx) }
            val med17LdrpidVm = med17Scope.get<LdrpidViewModel> { parametersOf(med17Ctx) }
            val med17CfgVm = med17Scope.get<ConfigurationViewModel> { parametersOf(med17Ctx) }
            val med17SimVm = med17Scope.get<SimulatorViewModel> { parametersOf(med17Ctx) }
            val med17OptVm = med17Scope.get<OptimizerViewModel> { parametersOf(med17Ctx) }
            val med17PlotterVm = med17Scope.get<LogPlotterViewModel> { parametersOf(med17Ctx) }
            val med17LoggerVm = med17Scope.get<LoggerViewModel> { parametersOf(med17Ctx) }
            val dualInjVm = med17Scope.get<DualInjectionViewModel> { parametersOf(med17Ctx) }

            assertTrue(clVm.uiState.value.hasMlhfmCapability)
            assertTrue(olVm.uiState.value.hasMlhfmCapability)
            assertEquals("KFMIOP", kfmiopVm.uiState.value.mapLabel)
            assertEquals("KFMIRL", kfmirlVm.uiState.value.kfmirlLabel)
            assertFalse(kfzwopVm.uiState.value.hasDualInjectionVariants)
            assertEquals("No Definition Selected", mlhfmVm.uiState.value.statusText)
            assertFalse(plsolVm.uiState.value.usesAdaptiveVe)
            assertTrue(med17PlsolVm.uiState.value.usesAdaptiveVe)
            assertEquals("KFVPDKSD", kfvpdksdVm.uiState.value.mapLabel)
            assertFalse(kfzwVm.uiState.value.isDs1MapSwitch)
            assertTrue(med17KfzwVm.uiState.value.isDs1MapSwitch)
            assertEquals("KRKTE", krkteVm.uiState.value.label)
            assertTrue(med17KrkteVm.uiState.value.supportsDualFuelFlex)
            assertTrue(fuelingVm.uiState.value.hasFkkvsTab)
            assertTrue(me7ProtVm.uiState.value.protectionEditor.specs.isNotEmpty())
            assertEquals("wnwsrm_w", wdkugdnVm.uiState.value.camColumn)
            assertEquals(null, ldrpidVm.uiState.value.writeBlockReason)
            assertEquals(null, med17LdrpidVm.uiState.value.writeBlockReason)
            assertFalse(cfgVm.uiState.value.usesAutoDetectedLogs)
            assertTrue(med17CfgVm.uiState.value.usesAutoDetectedLogs)
            assertFalse(simVm.uiState.value.supportsMapSwitching)
            assertTrue(med17SimVm.uiState.value.supportsMapSwitching)
            assertFalse(optVm.uiState.value.isAdaptiveVe)
            assertTrue(med17OptVm.uiState.value.isAdaptiveVe)
            assertTrue(plotterVm.uiState.value.etRanges.isNotEmpty())
            assertTrue(med17PlotterVm.uiState.value.etRanges.isNotEmpty())
            assertEquals(data.logger.LoggerMode.ME7LOGGER_EXE, loggerVm.uiState.value.loggerMode)
            assertEquals(data.logger.LoggerMode.NATIVE_UDS, med17LoggerVm.uiState.value.loggerMode)
            assertTrue(dualInjVm.uiState.value.split.pfiResult.rpmAxis.isNotEmpty())
            assertEquals(EcuPlatform.MED17, med17Session.context.family)

            clVm.close()
            olVm.close()
            kfmiopVm.close()
            kfmirlVm.close()
            kfzwopVm.close()
            mlhfmVm.close()
            plsolVm.close()
            kfvpdksdVm.close()
            kfzwVm.close()
            krkteVm.close()
            fuelingVm.close()
            me7ProtVm.close()
            wdkugdnVm.close()
            ldrpidVm.close()
            cfgVm.close()
            simVm.close()
            optVm.close()
            plotterVm.close()
            loggerVm.close()
            ftVm.close()
            med17PlsolVm.close()
            med17KfzwVm.close()
            med17KrkteVm.close()
            med17LdrpidVm.close()
            med17CfgVm.close()
            med17SimVm.close()
            med17OptVm.close()
            med17PlotterVm.close()
            med17LoggerVm.close()
            dualInjVm.close()
            me7Scope.close()
            med17Scope.close()
        } finally {
            koinApp.close()
        }
    }

    @Test
    fun `closing CarScope cancels outgoing CarSession and in-flight jobs without affecting incoming car`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val koinApp = MxTKoin.createApplication(
            listOf(fakeMxTModule(dispatchers = TestDispatcherProvider(dispatcher)))
        )
        try {
            val koin = koinApp.koin
            val (scopeA, sessionA) = MxTKoin.openCarScope(koin, CarContext.forPlatform(EcuPlatform.ME7), "car-A")
            val (scopeB, sessionB) = MxTKoin.openCarScope(koin, CarContext.forPlatform(EcuPlatform.MED17), "car-B")

            val blocker = CompletableDeferred<Unit>()
            var completedAfterCancel = false
            val jobA = sessionA.scope.launch {
                blocker.await()
                completedAfterCancel = true
            }
            assertTrue(sessionA.scope.isActive)
            assertTrue(sessionB.scope.isActive)

            scopeA.close()
            advanceUntilIdle()

            assertFalse(sessionA.scope.isActive, "Closed CarScope must cancel CarSession.scope")
            assertTrue(jobA.isCancelled, "In-flight coroutine inside outgoing CarSession must be cancelled")
            assertTrue(sessionB.scope.isActive, "Incoming car's CarSession must remain active")

            blocker.complete(Unit)
            advanceUntilIdle()
            assertFalse(completedAfterCancel, "Cancelled outgoing car job must never execute post-close callback")

            scopeB.close()
        } finally {
            koinApp.close()
        }
    }

    @Test
    fun `core and ecu subprojects contain zero Koin DI imports`() {
        val roots = listOf(
            File("core/src/main/kotlin"),
            File("ecu-me7/src/main/kotlin"),
            File("ecu-med17/src/main/kotlin"),
            File("ecu-med9/src/main/kotlin"),
            File("ecu-motronic/src/main/kotlin")
        )
        val forbidden = Regex("""^\s*import\s+org\.koin\.""", RegexOption.MULTILINE)
        val violations = roots
            .flatMap { it.walkTopDown().filter { f -> f.isFile && f.extension == "kt" }.toList() }
            .mapNotNull { file ->
                forbidden.find(file.readText())?.let { "${file.path}: ${it.value.trim()}" }
            }
        assertTrue(violations.isEmpty(), ":core and :ecu-* must stay pure constructor-injected (no Koin):\n${violations.joinToString("\n")}")
    }

    @Test
    fun `migrated screens and ViewModels have zero direct legacy singleton imports`() {
        val migratedFiles = listOf(
            File("src/main/kotlin/ui/screens/closedloop/ClosedLoopViewModel.kt"),
            File("src/main/kotlin/ui/screens/closedloop/ClosedLoopScreen.kt"),
            File("src/main/kotlin/ui/screens/openloop/OpenLoopViewModel.kt"),
            File("src/main/kotlin/ui/screens/openloop/OpenLoopScreen.kt"),
            File("src/main/kotlin/ui/screens/fueltrim/FuelTrimViewModel.kt"),
            File("src/main/kotlin/ui/screens/fueltrim/FuelTrimScreen.kt"),
            File("src/main/kotlin/ui/screens/kfmiop/KfmiopViewModel.kt"),
            File("src/main/kotlin/ui/screens/kfmiop/KfmiopScreen.kt"),
            File("src/main/kotlin/ui/screens/kfmirl/KfmirlViewModel.kt"),
            File("src/main/kotlin/ui/screens/kfmirl/KfmirlScreen.kt"),
            File("src/main/kotlin/ui/screens/kfzwop/KfzwopViewModel.kt"),
            File("src/main/kotlin/ui/screens/kfzwop/KfzwopScreen.kt"),
            File("src/main/kotlin/ui/screens/mlhfm/MlhfmViewModel.kt"),
            File("src/main/kotlin/ui/screens/mlhfm/MlhfmScreen.kt"),
            File("src/main/kotlin/ui/screens/plsol/PlsolViewModel.kt"),
            File("src/main/kotlin/ui/screens/plsol/PlsolScreen.kt"),
            File("src/main/kotlin/ui/screens/kfvpdksd/KfvpdksdViewModel.kt"),
            File("src/main/kotlin/ui/screens/kfvpdksd/KfvpdksdScreen.kt"),
            File("src/main/kotlin/ui/screens/kfzw/KfzwViewModel.kt"),
            File("src/main/kotlin/ui/screens/kfzw/KfzwScreen.kt"),
            File("src/main/kotlin/ui/screens/krkte/KrkteViewModel.kt"),
            File("src/main/kotlin/ui/screens/krkte/KrkteScreen.kt"),
            File("src/main/kotlin/ui/screens/fueling/FuelingViewModel.kt"),
            File("src/main/kotlin/ui/screens/fueling/FuelingScreen.kt"),
            File("src/main/kotlin/ui/screens/dualinjection/DualInjectionViewModel.kt"),
            File("src/main/kotlin/ui/screens/dualinjection/DualInjectionScreen.kt"),
            File("src/main/kotlin/ui/screens/me7maps/Me7ProtectionViewModel.kt"),
            File("src/main/kotlin/ui/screens/me7maps/Me7ProtectionScreen.kt"),
            File("src/main/kotlin/ui/screens/wdkugdn/WdkugdnViewModel.kt"),
            File("src/main/kotlin/ui/screens/wdkugdn/WdkugdnScreen.kt"),
            File("src/main/kotlin/ui/screens/ldrpid/LdrpidViewModel.kt"),
            File("src/main/kotlin/ui/screens/ldrpid/LdrpidScreen.kt"),
            File("src/main/kotlin/ui/screens/configuration/ConfigurationViewModel.kt"),
            File("src/main/kotlin/ui/screens/configuration/ConfigurationScreen.kt"),
            File("src/main/kotlin/ui/screens/simulator/SimulatorViewModel.kt"),
            File("src/main/kotlin/ui/screens/simulator/SimulatorScreen.kt"),
            File("src/main/kotlin/ui/screens/optimizer/OptimizerViewModel.kt"),
            File("src/main/kotlin/ui/screens/optimizer/OptimizerScreen.kt"),
            File("src/main/kotlin/ui/screens/optimizer/SignalChainView.kt"),
            File("src/main/kotlin/ui/screens/plotter/LogPlotterViewModel.kt"),
            File("src/main/kotlin/ui/screens/plotter/LogPlotterScreen.kt"),
            File("src/main/kotlin/ui/screens/plotter/ChannelPickerControls.kt"),
            File("src/main/kotlin/ui/screens/plotter/LogPlotterSidebars.kt"),
            File("src/main/kotlin/ui/screens/logger/LoggerViewModel.kt"),
            File("src/main/kotlin/ui/screens/logger/LoggerScreen.kt"),
            File("src/main/kotlin/ui/components/PidGainOptimizationCard.kt"),
            File("src/main/kotlin/ui/components/SharedAxisConfirmationText.kt")
        )
        val forbidden = Regex(
            """^\s*import\s+(data\.parser\.bin\.BinParser|data\.parser\.xdf\.XdfParser|data\.parser\.a2l\.A2lCalibrationParser|data\.parser\.kp\.KpHintParser|data\.parser\.me7log\.ClosedLoopLogParser|data\.parser\.me7log\.OpenLoopLogParser|data\.parser\.me7log\.KfvpdksdLogParser|data\.parser\.me7log\.WdkugdnLogParser|data\.parser\.me7log\.AlphaNLogParser|data\.parser\.afrlog\.AfrLogParser|data\.parser\.med17log\.Med17LogParser|data\.parser\.ecu\.EcuFileParser|data\.parser\.ecu\.CfgFileParser|data\.preferences\.|data\.profile\.ProfileManager|data\.writer\.BinWriter|data\.writer\.EcuWriter|data\.project\.CurrentProject|data\.project\.draft\.Drafts|data\.logs\.ProjectAccess|data\.logger\.protocol\.JSerialCommProvider|data\.logger\.protocol\.SerialPortEnumerator|data\.logger\.kwp2000\.Kwp2000NativeLogger|data\.logger\.uds\.PcanTransport|data\.logger\.uds\.SlcanTransport|data\.logger\.uds\.UdsNativeLogger|data\.logger\.Me7LoggerProcess|data\.logger\.CsvExporter|org\.koin\.)""",
            RegexOption.MULTILINE
        )
        val violations = mutableListOf<String>()
        for (file in migratedFiles) {
            assertTrue(file.isFile, "Expected migrated file ${file.path}")
            for (match in forbidden.findAll(file.readText())) {
                violations += "${file.path}: ${match.value.trim()}"
            }
        }
        assertTrue(
            violations.isEmpty(),
            "Migrated screens/ViewModels must talk exclusively through domain ports:\n${violations.joinToString("\n")}"
        )
    }
}
