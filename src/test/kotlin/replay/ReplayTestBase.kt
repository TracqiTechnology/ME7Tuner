package replay

import androidx.compose.runtime.Composable
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.jupiter.api.Tag
import support.DraftTestCar
import support.TestCarFixture
import java.io.File
import java.io.RandomAccessFile
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Base class for real-wiring end-to-end tests (`./gradlew replayTest`, JUnit tag "replay").
 *
 * Runs the app's own pure store-backed wiring ([di.mxTStoreAppModule]: [data.repository.AppProjectController],
 * [data.repository.StoreCalibrationRepository], [data.adapter.FileBinWriteGateway]) on real async
 * dispatchers, with zero global singletons and zero cross-test state bleed.
 */
@Tag("replay")
abstract class ReplayTestBase {

    companion object {
        val PROJECT_ROOT: File = File(System.getProperty("user.dir"))
        const val AWAIT_TIMEOUT_MS = 60_000L

        /**
         * Timeout for waiting on the post-write re-parse inside a `runComposeUiTest` body.
         * Kept below the compose test body's own 60 s limit so a missing re-parse fails as
         * a ComposeTimeoutException at the wait, not as an opaque body timeout.
         */
        const val REPARSE_TIMEOUT_MS = 30_000L
    }

    /** Handle to a tune loaded through the app wiring. */
    class LoadedTune(
        /** The car's draft BIN, which the app wiring points at; writes land here. */
        val binFile: File,
        /** Temp copy of the XDF. */
        val xdfFile: File,
        /** The map list published by the real parse that satisfied the load predicate. */
        val mapList: List<Pair<TableDefinition, Map3d>>,
        /** Isolated store-backed fixture owning this tune's car and Koin scope. */
        val fixture: TestCarFixture,
    ) {
        fun findMap(title: String): Pair<TableDefinition, Map3d>? =
            mapList.find { it.first.tableName == title }
    }

    private val tempFiles = mutableListOf<File>()

    /** Isolated store-backed fixture created by [loadTune] (or null if the subclass uses ReplayHarness/LogsCar). */
    protected var fixture: TestCarFixture? = null
        private set

    /** The car [loadTune] made from the BIN; its draft BIN is [LoadedTune.binFile]. */
    protected var draftCar: DraftTestCar? = null
        private set

    @BeforeTest
    fun startWiring() {
        ReplayHarness.setActiveFixture(null)
    }

    @AfterTest
    fun stopWiring() {
        fixture?.close()
        fixture = null
        draftCar = null
        ReplayHarness.activeFixture?.close()
        ReplayHarness.setActiveFixture(null)
        tempFiles.forEach { it.delete() }
        tempFiles.clear()
    }

    @OptIn(ExperimentalTestApi::class)
    protected fun ComposeUiTest.setFixtureContent(content: @Composable () -> Unit) {
        val active = fixture ?: ReplayHarness.currentFixture()
        setContent { active.ProvideKoin(content) }
    }

    /**
     * Loads an XDF+BIN pair through the app's real store-backed wiring: temp copies of both
     * files, a car with R0 + open draft, real async IO parse, and bundled profile application.
     */
    protected fun loadTune(
        platform: EcuPlatform,
        xdfSource: File,
        binSource: File,
        profileResource: String,
        xdfReady: (List<TableDefinition>) -> Boolean,
        mapsReady: (List<Pair<TableDefinition, Map3d>>) -> Boolean
    ): LoadedTune {
        assertTrue(xdfSource.exists(), "XDF fixture missing: ${xdfSource.absolutePath}")
        assertTrue(binSource.exists(), "BIN fixture missing: ${binSource.absolutePath}")

        val tempXdf = File.createTempFile("mxt-replay-", ".xdf").also { tempFiles += it }
        val tempBin = File.createTempFile("mxt-replay-", ".bin").also { tempFiles += it }
        xdfSource.copyTo(tempXdf, overwrite = true)
        binSource.copyTo(tempBin, overwrite = true)

        fixture?.close()
        val f = TestCarFixture().also { fixture = it }
        ReplayHarness.setActiveFixture(f)

        val opened = f.openCar(
            family = platform,
            bin = tempBin,
            xdf = tempXdf,
            openDraft = true,
            awaitParse = false,
            awaitDefinitions = false,
            timeoutMs = AWAIT_TIMEOUT_MS,
        )
        draftCar = DraftTestCar.fromFixture(f, opened)

        awaitFlow(
            f.calibration.state,
            "tableDefinitions for ${xdfSource.name}",
            AWAIT_TIMEOUT_MS,
        ) { xdfReady(it.tableDefinitions) }

        val draftBin = opened.draft!!.binFile
        val maps = awaitFlow(
            f.calibration.state,
            "tables for ${binSource.name}",
            AWAIT_TIMEOUT_MS,
        ) { s ->
            TestCarFixture.sameFile(s.mapSource, draftBin) && mapsReady(s.tables)
        }.tables

        f.applyBundledProfile(profileResource)
        return LoadedTune(draftBin, tempXdf, maps, f)
    }

    /** Waits (up to [timeoutMs]) for [flow] to emit a value satisfying [predicate]. */
    protected fun <T> awaitFlow(
        flow: StateFlow<T>,
        description: String,
        timeoutMs: Long = AWAIT_TIMEOUT_MS,
        predicate: (T) -> Boolean
    ): T = runBlocking {
        withTimeoutOrNull(timeoutMs) { flow.first { predicate(it) } }
            ?: fail("Timed out after ${timeoutMs}ms waiting for $description to satisfy its predicate")
    }

    /**
     * Waits for the background re-parse that a committed write triggers
     * ([domain.port.BinWriteGateway.commitCount] -> [data.repository.StoreCalibrationRepository]).
     */
    protected fun awaitReparse(
        description: String,
        predicate: (List<Pair<TableDefinition, Map3d>>) -> Boolean
    ): List<Pair<TableDefinition, Map3d>> {
        val active = fixture ?: ReplayHarness.currentFixture()
        return awaitFlow(
            active.calibration.state,
            "post-write re-parse: $description",
            AWAIT_TIMEOUT_MS,
        ) { s -> s.readCommit == s.writeCommit && predicate(s.tables) }.tables
    }

    /** Reads raw bytes from [file] at [address]. */
    protected fun readBinBytes(file: File, address: Long, length: Int): ByteArray {
        val bytes = ByteArray(length)
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(address)
            raf.readFully(bytes)
        }
        return bytes
    }
}
