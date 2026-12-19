package replay

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.onNodeWithText
import data.project.Car
import data.project.ProjectStore
import java.io.File
import kotlin.test.assertTrue

/** What the quick-car replay tests share: the public fixtures and the clicks that start a car. */
@OptIn(ExperimentalTestApi::class)
abstract class QuickCarBase : ProjectReplayTest() {

    protected val me7Bin = File(PROJECT_ROOT, "example/me7/bin/8D0907551M-0002.bin")
    protected val me7Xdf = File(PROJECT_ROOT, "example/me7/xdf/8D0907551M-20190711.xdf")
    protected val med9Bin = File(PROJECT_ROOT, "example/med9/MED9_STOCK.bin")
    protected val me7Log = File(PROJECT_ROOT, "example/me7/logs/me7/me7logger.csv")
    protected val zeitronixLog = File(PROJECT_ROOT, "example/me7/logs/ziet/zeitronix.csv")

    // Hashes taken from the committed files with `shasum -a 256`, not from MxT.
    protected val me7BinSha = "630841ee0f26224d5e7e25e786e5071ba9cd88f063b1c16d74ed50a95fb26c13"
    protected val med9BinSha = "7f2480ddbb0398386d3122192f64736afb9285207f76843c1809a16f0bea818c"
    protected val me7LogSha = "710781b56d213886228e7ed0d9ae14dc0182b5a70b41bc2cbfc7c9aa4dcdff46"

    /** The user's own folder: the BIN, with its XDF beside it when asked. */
    protected fun userFolder(bin: File = me7Bin, withXdf: Boolean = true): File {
        val dir = tempDir("mxt-user-folder")
        assertTrue(bin.isFile, "fixture missing: ${bin.path}")
        bin.copyTo(File(dir, bin.name))
        if (withXdf) me7Xdf.copyTo(File(dir, me7Xdf.name))
        return dir
    }

    protected fun SkikoComposeUiTest.openBin(chooser: FakeFileChooser, bin: File) {
        chooser.queueOpen(bin)
        click("quick-open-bin")
    }

    protected fun SkikoComposeUiTest.openLog(chooser: FakeFileChooser, log: File) {
        chooser.queueOpen(log)
        click("quick-open-log")
    }

    protected fun SkikoComposeUiTest.hasText(text: String): Boolean =
        onAllNodesWithTextCount(text) > 0

    private fun SkikoComposeUiTest.onAllNodesWithTextCount(text: String): Int =
        onAllNodes(androidx.compose.ui.test.hasText(text, substring = true)).fetchSemanticsNodes().size

    protected fun carsOf(store: ProjectStore): List<Car> = store.cars.value

    protected fun unfiledRecord(root: File) = File(root, "customers/unfiled.json")
}
