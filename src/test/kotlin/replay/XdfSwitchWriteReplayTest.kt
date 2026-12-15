package replay

import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import domain.math.map.Map3d
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import support.TestCarFixture
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The write re-read of #250's window: the car was switched to an XDF with the same table names (its parse has not
 * ended) and a write to the new BIN commits. The re-read after that write must not publish the new BIN decoded
 * with the previous XDF's tables either.
 */
class XdfSwitchWriteReplayTest : ReplayTestBase() {

    @Test
    fun `a write committed before the new XDF is parsed does not publish the previous XDF's tables`() {
        val xdf = ReplayFixtures.MED17_404E_XDF
        val bin = ReplayFixtures.MED17_404E_BIN
        ReplayFixtures.require(xdf)
        ReplayFixtures.require(bin)
        val dir = Files.createTempDirectory("mxt-xdf-switch-write").toFile()
        try {
            val xdfText = String(xdf.readBytes(), Charsets.ISO_8859_1)
            val zAt = xdfText.indexOf("<XDFAXIS id=\"z\">")
            val needle = "<MATH equation=\"X*0.0078125-0.0\""
            val at = xdfText.indexOf(needle, zAt)
            assertTrue(zAt >= 0 && at > zAt, "the 404E XDF no longer has the equation this test changes")
            val changed = xdfText.replaceRange(at, at + needle.length, "<MATH equation=\"X*0.015625-0.0\"")
            val real = File(dir, "404E_real.xdf").also { it.writeBytes(xdf.readBytes()) }
            val variant = File(dir, "404E_previous.xdf").also { it.writeBytes(changed.toByteArray(Charsets.ISO_8859_1)) }
            val first = bin.copyTo(File(dir, "first.bin"))
            val second = bin.copyTo(File(dir, "second.bin"))

            val realDefs = BinParser.mergeDefinitions(
                XdfParser.parseToList(ByteArrayInputStream(real.readBytes())).second, emptyList()
            )
            val variantDefs = BinParser.mergeDefinitions(
                XdfParser.parseToList(ByteArrayInputStream(variant.readBytes())).second, emptyList()
            )
            assertEquals(realDefs.map { it.tableName }, variantDefs.map { it.tableName })
            val i = realDefs.indices.first { realDefs[it] != variantDefs[it] }
            val probe = realDefs[i]
            val variantProbe = variantDefs[i]

            TestCarFixture().use { active ->
                ReplayHarness.setActiveFixture(active)
                active.openCar(
                    family = EcuPlatform.MED17,
                    bin = first,
                    xdf = variant,
                    openDraft = false,
                    awaitParse = false,
                    awaitDefinitions = false,
                )
                awaitUntil("the first BIN decoded with the previous XDF") {
                    TestCarFixture.sameFile(active.calibration.state.value.mapSource, first) &&
                        active.tables.any { it.first == variantProbe }
                }
                // Tables both XDFs define the same way, with the values the BIN holds: a write of them changes nothing.
                val sameInBoth = active.tables.filter { it.first != variantProbe && it.first in realDefs }

                val mutex = active.storeCalibration.parseMutex
                runBlocking { mutex.lock() }
                var held = true
                val published = Collections.synchronizedList(mutableListOf<Pair<File, List<Pair<TableDefinition, Map3d>>>>())
                val recorder = CoroutineScope(Dispatchers.Unconfined)
                recorder.launch {
                    active.calibration.state.collect { state ->
                        state.mapSource?.let { source -> published += source to state.tables }
                    }
                }
                try {
                    active.controller.switchDefinitionFile(xdf = real)
                    active.controller.setWorkingBin(second)
                    assertTrue(
                        active.tables.isEmpty(),
                        "Switching XDF + BIN must clear previous XDF's tables immediately before new XDF parse completes"
                    )
                    assertTrue(
                        active.calibration.state.value.tableDefinitions.isEmpty(),
                        "Switching XDF must clear previous XDF's definitions immediately before new XDF parse completes"
                    )
                    Thread.sleep(1_000)

                    val commitsBefore = active.binWriter.commitCount.value
                    var written: TableDefinition? = null
                    for ((def, map) in sameInBoth.take(200)) {
                        try {
                            active.binWriter.writeBatchToFile(second, listOf(def to map))
                            written = def
                            break
                        } catch (_: IllegalArgumentException) {
                            // a table the writer refuses; the next one
                        }
                    }
                    assertNotNull(written, "no table of the 404E XDF could be written back unchanged")
                    assertEquals(commitsBefore + 1, active.binWriter.commitCount.value, "the write committed")
                    Thread.sleep(3_000)
                    assertTrue(
                        active.tables.isEmpty(),
                        "Write commit during in-flight XDF switch must not re-publish previous XDF's tables"
                    )

                    mutex.unlock()
                    held = false
                    awaitUntil("the second BIN decoded with the new XDF") {
                        TestCarFixture.sameFile(active.calibration.state.value.mapSource, second) &&
                            active.tables.any { it.first == probe }
                    }

                    val stale = published.filter { (source, list) ->
                        TestCarFixture.sameFile(source, second) && list.any { it.first == variantProbe }
                    }
                    assertTrue(
                        stale.isEmpty(),
                        "${stale.size} publications of ${second.name} after the write of '${written.tableName}' held the " +
                            "previous XDF's table '${probe.tableName}' (z ${variantProbe.zAxis.equation})"
                    )
                } finally {
                    if (held) mutex.unlock()
                    recorder.cancel()
                }
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun awaitUntil(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + ReplayHarness.DEFAULT_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(25)
        }
        fail("Timed out waiting for $what")
    }
}
