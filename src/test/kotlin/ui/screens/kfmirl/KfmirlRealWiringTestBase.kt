package ui.screens.kfmirl

import androidx.compose.runtime.Composable
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import data.model.EcuPlatform
import replay.DraftSessions
import replay.ReplaySession
import java.io.File
import java.io.RandomAccessFile
import kotlin.test.AfterTest
import kotlin.test.BeforeTest

/**
 * Real-wiring base for the KFMIRL E2E tests, built on the pure store-backed [DraftSessions]
 * harness (`di.mxTStoreAppModule` with real async IO dispatchers, zero legacy singletons).
 */
abstract class KfmirlRealWiringTestBase(
    private val platform: EcuPlatform,
    private val xdfProvider: () -> File,
    private val binProvider: () -> File,
    private val profileResource: String
) {
    protected lateinit var session: ReplaySession
    protected val tempBinFile: File get() = session.binFile
    protected lateinit var stockBinFile: File

    @BeforeTest
    fun setUpRealWiring() {
        stockBinFile = binProvider()
        session = DraftSessions.open(xdfProvider(), stockBinFile, family = platform)
        session.applyBundledProfile(profileResource)
    }

    @AfterTest
    fun tearDownRealWiring() {
        if (::session.isInitialized) session.close()
    }

    @OptIn(ExperimentalTestApi::class)
    protected fun ComposeUiTest.setFixtureContent(content: @Composable () -> Unit) {
        setContent { session.fixture.ProvideKoin(content) }
    }

    /** Raw little-endian u16s read from [file] at [offset]. */
    protected fun readU16s(file: File, offset: Long, count: Int): IntArray {
        val bytes = ByteArray(count * 2)
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(offset)
            raf.readFully(bytes)
        }
        return IntArray(count) { i ->
            (bytes[2 * i].toInt() and 0xFF) or ((bytes[2 * i + 1].toInt() and 0xFF) shl 8)
        }
    }
}
