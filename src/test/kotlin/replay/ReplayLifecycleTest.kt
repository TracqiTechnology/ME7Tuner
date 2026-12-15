package replay

import data.model.EcuPlatform
import org.junit.jupiter.api.Tag
import support.TestCarFixture
import kotlin.test.Test
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Proves the isolated store-backed lifecycle contract between [ReplayHarness] and
 * [ReplayTestBase] / [TestCarFixture]: each session owns its own store-backed
 * [data.repository.StoreCalibrationRepository], tears down cleanly on close or
 * [ReplayTestBase]-style teardown, and leaves zero stale state for the next session
 * regardless of test-class order or platform switches.
 */
@Tag("replay")
class ReplayLifecycleTest {

    /** Mirrors what [ReplayTestBase.stopWiring] does to the active fixture on teardown. */
    private fun stopAsReplayTestBaseTeardownDoes() {
        ReplayHarness.activeFixture?.close()
        ReplayHarness.setActiveFixture(null)
        ReplayHarness.notifyCollectorsStopped()
    }

    /**
     * Each step loads a DIFFERENT public XDF than the one before on a fresh [TestCarFixture],
     * asserting the XDF parsed, its tables loaded from disk, and closing cleans up [ReplayHarness.activeFixture].
     */
    private fun openAndAssertParsed(step: String, xdf: String, bin: String, family: EcuPlatform) {
        ReplayHarness.open(
            xdf = ReplayFixtures.file(xdf),
            bin = ReplayFixtures.file(bin),
            family = family,
            timeoutMs = 60_000L,
        ).use { session ->
            assertTrue(
                session.xdfLoaded,
                "$step: the XDF parse never published — the fixture's StoreCalibrationRepository did not load"
            )
            assertTrue(session.shown.isNotEmpty(), "$step: BIN tables must be parsed")
            assertTrue(
                TestCarFixture.sameFile(ReplayHarness.xdfSource()?.value, session.xdfFile),
                "$step: xdfSource must match the opened XDF"
            )
        }
        assertNull(ReplayHarness.activeFixture, "$step: closing ReplaySession must clear activeFixture")
    }

    @Test
    fun `collectors restart after a ReplayTestBase-style stop, in either direction`() {
        // (1) Harness path first: open a public ME7 fixture, see the parse.
        openAndAssertParsed(
            "step 1 (initial ReplayHarness.open)",
            "example/me7/xdf/8D0907551M-20190711.xdf",
            "example/me7/bin/8D0907551M-0002.bin",
            EcuPlatform.ME7,
        )

        // (2) ReplayTestBase teardown path, then start the way the base does
        //     (ReplayHarness.ensureStarted) and load a different platform/XDF.
        stopAsReplayTestBaseTeardownDoes()
        ReplayHarness.ensureStarted()
        openAndAssertParsed(
            "step 2 (ReplayTestBase-style restart after stop)",
            "example/med9/1K090711S.xdf",
            "example/med9/MED9_STOCK.bin",
            EcuPlatform.MED9,
        )

        // (3) Stop again, then a plain ReplayHarness.open() must create and parse
        //     a fresh fixture cleanly with zero stale state.
        stopAsReplayTestBaseTeardownDoes()
        openAndAssertParsed(
            "step 3 (ReplayHarness.open after stop)",
            "example/me7/xdf/8D0907551M-20190711.xdf",
            "example/me7/bin/8D0907551M-0002.bin",
            EcuPlatform.ME7,
        )
    }
}
