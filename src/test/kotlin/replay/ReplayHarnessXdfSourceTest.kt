package replay

import data.model.EcuPlatform
import data.parser.xdf.XdfParser
import kotlinx.coroutines.runBlocking
import support.TestCarFixture
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [ReplaySession.load] must not take the previous XDF's tables for the selected XDF's (#259).
 *
 * Two XDFs of one family have the same table names, so a wait on the names alone is satisfied by the tables that
 * are still shown from the previous XDF. Here the previous XDF is a copy of the 404E one with one table's z equation
 * changed (`X*0.0078125-0.0` -> `X*0.015625-0.0`): [ReplaySession.load] checks `xdfSource`, so it rejects the prior
 * XDF's tables even when the table names match, and while a new XDF parse is held back on `parseMutex`,
 * [data.repository.StoreCalibrationRepository] clears stale tables/xdfSource until the new XDF is parsed.
 */
class ReplayHarnessXdfSourceTest : ReplayTestBase() {

    @Test
    fun `load does not accept the previous XDF's tables, which have the same names, as the selected XDF's`() {
        val xdf = ReplayFixtures.MED17_404E_XDF
        val bin = ReplayFixtures.MED17_404E_BIN
        ReplayFixtures.require(xdf); ReplayFixtures.require(bin)
        val dir = Files.createTempDirectory("mxt-harness-xdf-source").toFile()
        try {
            val text = String(xdf.readBytes(), Charsets.ISO_8859_1)
            val zAt = text.indexOf("<XDFAXIS id=\"z\">")
            val at = text.indexOf("<MATH equation=\"X*0.0078125-0.0\"", zAt)
            assertTrue(zAt >= 0 && at > zAt, "the 404E XDF no longer has the equation this test changes")
            val previous = File(dir, "404E_previous.xdf").also {
                it.writeBytes(
                    text.replaceRange(at, at + "<MATH equation=\"X*0.0078125-0.0\"".length, "<MATH equation=\"X*0.015625-0.0\"")
                        .toByteArray(Charsets.ISO_8859_1)
                )
            }
            val selectedCopy = File(dir, "404E_selected.xdf").also { it.writeBytes(xdf.readBytes()) }
            val expectedNames = XdfParser.parseToList(ByteArrayInputStream(xdf.readBytes())).second.map { it.tableName }

            // 1. The previous car: its XDF and BIN, loaded by the app, with xdfSource pointing at the previous XDF.
            ReplayHarness.open(previous, bin, family = EcuPlatform.MED17).use { first ->
                assertTrue(first.xdfLoaded, "the previous XDF loads")
                assertTrue(
                    TestCarFixture.sameFile(ReplayHarness.xdfSource()?.value, first.xdfFile),
                    "xdfSource must identify the loaded previous XDF"
                )

                // 2. While the store still holds the previous XDF's tables (same names as selectedCopy),
                //    ReplaySession.load() for selectedCopy must NOT accept them because xdfSource disagrees.
                val staleCheckDir = Files.createTempDirectory("mxt-harness-xdf-stale").toFile()
                ReplaySession(
                    dir = staleCheckDir,
                    xdfFile = selectedCopy,
                    binFile = first.binFile,
                    expectedNames = expectedNames,
                    timeoutMs = 1_500L,
                    fixture = first.fixture,
                    ownsFixture = false,
                ).use { stale ->
                    stale.load()
                    assertFalse(stale.xdfLoaded, "load() must not accept previous XDF's tables when xdfSource differs")
                }

                // 3. When switching to selectedCopy while its parse has not run (parseMutex held),
                //    StoreCalibrationRepository clears stale tables and xdfSource immediately, and load() stays false.
                val mutex = first.fixture.storeCalibration.parseMutex
                runBlocking { mutex.lock() }
                try {
                    first.fixture.controller.switchDefinitionFile(xdf = selectedCopy)
                    assertNull(ReplayHarness.xdfSource()?.value, "xdfSource must clear while new XDF is unparsed")
                    assertTrue(first.fixture.tables.isEmpty(), "stale tables must clear on XDF switch")
                    val blockedDir = Files.createTempDirectory("mxt-harness-xdf-blocked").toFile()
                    ReplaySession(
                        dir = blockedDir,
                        xdfFile = selectedCopy,
                        binFile = first.binFile,
                        expectedNames = expectedNames,
                        timeoutMs = 1_500L,
                        fixture = first.fixture,
                        ownsFixture = false,
                    ).use { blocked ->
                        blocked.load()
                        assertFalse(blocked.xdfLoaded, "xdfLoaded, with the selected XDF never parsed")
                    }
                } finally {
                    mutex.unlock()
                }

                // 4. Once the parser is free to run on the same fixture, selectedCopy loads and updates xdfSource.
                val resumedDir = Files.createTempDirectory("mxt-harness-xdf-resumed").toFile()
                ReplaySession(
                    dir = resumedDir,
                    xdfFile = selectedCopy,
                    binFile = first.binFile,
                    expectedNames = expectedNames,
                    timeoutMs = ReplayHarness.DEFAULT_TIMEOUT_MS,
                    fixture = first.fixture,
                    ownsFixture = false,
                ).use { resumed ->
                    resumed.load()
                    assertTrue(resumed.xdfLoaded, "the selected XDF loads once parsed")
                    assertTrue(
                        TestCarFixture.sameFile(ReplayHarness.xdfSource()?.value, selectedCopy),
                        "xdfSource must update to the selected XDF"
                    )
                }
            }

            // 5. Fresh ReplayHarness.open() on the selected XDF also loads cleanly.
            ReplayHarness.open(xdf, bin, family = EcuPlatform.MED17).use {
                assertEquals(true, it.xdfLoaded, "the selected XDF loads once it is parsed")
                assertTrue(TestCarFixture.sameFile(ReplayHarness.xdfSource()?.value, it.xdfFile))
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
