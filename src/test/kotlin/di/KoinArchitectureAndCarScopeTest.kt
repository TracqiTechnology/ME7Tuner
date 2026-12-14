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
import ui.screens.fueltrim.FuelTrimViewModel
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

/**
 * Architectural & lifecycle contract tests for the Koin DI composition root and layered
 * Clean Architecture vertical slice.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class KoinArchitectureAndCarScopeTest {

    @Test
    fun `production Koin module resolves AppScope and isolated CarScopes without touching GlobalContext`() {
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
            val ftVm = med17Scope.get<FuelTrimViewModel> { parametersOf(med17Ctx) }
            assertTrue(clVm.uiState.value.hasMlhfmCapability)
            assertEquals(EcuPlatform.MED17, med17Session.context.family)

            clVm.close()
            ftVm.close()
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

            // Switching cars closes Car A's Koin scope -> cancels Car A's session & child coroutines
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
    fun `migrated ClosedLoop and FuelTrim screens and ViewModels have zero direct legacy singleton imports`() {
        val migratedFiles = listOf(
            File("src/main/kotlin/ui/screens/closedloop/ClosedLoopViewModel.kt"),
            File("src/main/kotlin/ui/screens/closedloop/ClosedLoopScreen.kt"),
            File("src/main/kotlin/ui/screens/fueltrim/FuelTrimViewModel.kt"),
            File("src/main/kotlin/ui/screens/fueltrim/FuelTrimScreen.kt")
        )
        val forbidden = Regex(
            """^\s*import\s+(data\.parser\.bin\.BinParser|data\.parser\.me7log\.ClosedLoopLogParser|data\.parser\.med17log\.Med17LogParser|data\.preferences\.|data\.writer\.BinWriter|data\.project\.CurrentProject|data\.project\.draft\.Drafts|org\.koin\.)""",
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
