package ui.screens.me7.replay

import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import replay.DraftSessions
import replay.ReplayFixtures
import replay.ReplaySession
import support.TestCarFixture
import java.io.File
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * ME7 551M (and 404E) fixture and profile helpers for real-wiring tests that extend
 * [replay.ReplayTestBase], backed by an isolated store-backed [TestCarFixture] via [DraftSessions].
 */
class Me7ReplayWorkspace(private val platform: EcuPlatform = EcuPlatform.ME7) {

    companion object {
        const val STOCK_XDF = "example/me7/xdf/8D0907551M-20190711.xdf"
        const val XDF_16BIT = "example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf"
        const val STOCK_BIN = "example/me7/bin/8D0907551M-0002.bin"
        const val BIN_16BIT = "example/me7/bin/8D0907551M-0002 (16Bit KFZW).bin"
    }

    var session: ReplaySession? = null
        private set

    val fixture: TestCarFixture
        get() = session?.fixture ?: fail("no workspace loaded")

    /** The BIN the app has open: the harness's private copy (originals are never written). */
    val tempBin: File
        get() = session?.binFile ?: fail("no workspace loaded")

    /** Loads [xdfRel] + a private copy of [binRel] through the store-backed session harness. */
    fun load(xdfRel: String, binRel: String) =
        load(ReplayFixtures.file(xdfRel), ReplayFixtures.file(binRel))

    /** Loads [xdf] + a private copy of [bin] (already-resolved fixture files) on [platform]. */
    fun load(xdf: File, bin: File) {
        session?.close()
        val opened = DraftSessions.open(xdf.absoluteFile, bin.absoluteFile, family = platform)
        session = opened
        assertTrue(opened.xdfLoaded, "the app never parsed ${xdf.name}")
    }

    fun closeFiles() {
        session?.close()
        session = null
    }

    fun close() {
        closeFiles()
    }

    fun applyMBoxProfile() = applyBundledProfile("/profiles/MBox.mxtprofile.json")

    fun applyBundledProfile(resource: String) {
        val active = session ?: fail("no workspace loaded")
        active.applyBundledProfile(resource)
    }

    /** Polls the calibration state map list until [predicate] holds (background parse). */
    fun awaitMapList(
        timeoutMs: Long = 60_000,
        what: String = "mapList condition",
        predicate: (List<Pair<TableDefinition, Map3d>>) -> Boolean
    ) {
        val active = fixture
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate(active.tables)) return
            Thread.sleep(50)
        }
        fail("Timed out after ${timeoutMs}ms waiting for $what")
    }
}
