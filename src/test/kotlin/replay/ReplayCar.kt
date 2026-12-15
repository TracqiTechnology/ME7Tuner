package replay

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import data.model.EcuPlatform
import data.project.Car
import support.TestCarFixture
import ui.navigation.MxTApp
import ui.navigation.NavigationState

/**
 * Opens a store-backed car via [TestCarFixture] for real-app sessions rendering [MxTApp].
 */
object ReplayCar {
    fun install(blankFamily: EcuPlatform? = null): Car {
        if (blankFamily == null) {
            ReplayHarness.activeFixture?.openCar?.let { return it }
            error("No active car in ReplayHarness — open a session through DraftSessions, ReplayHarness, or pass blankFamily")
        }
        val fixture = TestCarFixture()
        val opened = fixture.openCar(family = blankFamily, bin = null, awaitParse = false)
        ReplayHarness.setActiveFixture(fixture)
        return opened.car
    }

    fun installFixture(blankFamily: EcuPlatform? = null): TestCarFixture {
        if (blankFamily == null) {
            ReplayHarness.activeFixture?.let { return it }
            return TestCarFixture().also { ReplayHarness.setActiveFixture(it) }
        }
        val fixture = TestCarFixture()
        fixture.openCar(family = blankFamily, bin = null, awaitParse = false)
        ReplayHarness.setActiveFixture(fixture)
        return fixture
    }
}

/** [MxTApp] over the active [TestCarFixture] (or a freshly installed blank car when [blankFamily] is given). */
@Composable
fun MxTAppWithCar(
    navState: NavigationState,
    blankFamily: EcuPlatform? = null,
    fixture: TestCarFixture? = null,
) {
    val active = fixture ?: remember(blankFamily) {
        if (blankFamily != null) ReplayCar.installFixture(blankFamily)
        else ReplayHarness.activeFixture ?: TestCarFixture().also { ReplayHarness.setActiveFixture(it) }
    }
    active.ProvideKoin {
        MxTApp(navState)
    }
}

@OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)
/** Starts a car of [family] with no files on the active [TestCarFixture] (creating one if needed). */
fun androidx.compose.ui.test.ComposeUiTest.openBlankCar(family: EcuPlatform) {
    val active = ReplayHarness.activeFixture
    if (active != null) {
        active.openCar(family = family, bin = null, awaitParse = false)
    } else {
        ReplayCar.install(family)
    }
    waitForIdle()
}

@OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)
/**
 * Verifies a car is already open through [DraftSessions] on [family].
 */
fun androidx.compose.ui.test.ComposeUiTest.useOpenCar(family: EcuPlatform) {
    val open = checkNotNull(ReplayHarness.activeFixture?.openCar) {
        "No car is open: start the session's car with DraftSessions.startCar"
    }
    check(open.family == family) { "Open car family is ${open.family}, expected $family" }
    waitForIdle()
}
