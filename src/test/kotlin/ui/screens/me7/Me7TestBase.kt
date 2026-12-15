package ui.screens.me7

import androidx.compose.runtime.Composable
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import data.profile.ConfigurationProfile
import domain.math.map.Map3d
import domain.port.CalibrationMapSlot
import kotlinx.serialization.json.Json
import support.TestCarFixture
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.assertTrue

/**
 * Shared base for ME7 end-to-end tests.
 *
 * Opens an isolated store-backed ME7 car via [TestCarFixture], parses the stock XDF + BIN,
 * creates an open draft BIN for write verification, and applies the MBox profile — with zero
 * global legacy singletons.
 */
abstract class Me7TestBase(
    private val xdfRelPath: String = STOCK_XDF_REL,
    private val binRelPath: String = STOCK_BIN_REL,
    private val profileResource: String = "/profiles/MBox.mxtprofile.json"
) {

    companion object {
        val PROJECT_ROOT: File = File(System.getProperty("user.dir"))

        const val STOCK_XDF_REL = "example/me7/xdf/8D0907551M-20190711.xdf"
        const val STOCK_BIN_REL = "example/me7/bin/8D0907551M-0002.bin"

        const val XDF_16BIT = "example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf"
        const val BIN_16BIT = "example/me7/bin/8D0907551M-0002 (16Bit KFZW).bin"
        const val BIN_5120 = "example/me7/bin/8D0907551M-0002 (stock MAP 5120).bin"
        const val BIN_NYET = "example/me7/bin/8D0907551M-002_5120-stock_map-nyet.bin"
        const val BIN_5120_16BIT = "example/me7/xdf/8D0907551M-0002 (stock MAP 5120 16Bit KFZW).bin"

        val profileJson = Json { ignoreUnknownKeys = true }
    }

    protected lateinit var fixture: TestCarFixture
    protected lateinit var tableDefs: List<TableDefinition>
    protected lateinit var allMaps: List<Pair<TableDefinition, Map3d>>
    protected lateinit var tempBinFile: File
    protected lateinit var stockBinCopy: File
    protected lateinit var profile: ConfigurationProfile

    private val xdfFile get() = File(PROJECT_ROOT, xdfRelPath)
    protected val binFile get() = File(PROJECT_ROOT, binRelPath)

    @BeforeTest
    open fun setUp() {
        assertTrue(xdfFile.exists(), "XDF not found: ${xdfFile.absolutePath}")
        assertTrue(binFile.exists(), "BIN not found: ${binFile.absolutePath}")

        fixture = TestCarFixture.unconfined()
        val opened = fixture.openCar(
            family = EcuPlatform.ME7,
            bin = binFile,
            xdf = xdfFile,
            openDraft = true,
        )
        tempBinFile = opened.draft!!.binFile
        stockBinCopy = File.createTempFile("me7_stock_", ".bin")
        binFile.copyTo(stockBinCopy, overwrite = true)

        tableDefs = fixture.defs
        assertTrue(tableDefs.isNotEmpty(), "XDF produced no table definitions")
        allMaps = fixture.tables

        profile = fixture.applyBundledProfile(profileResource)
    }

    @AfterTest
    open fun tearDown() {
        if (::stockBinCopy.isInitialized && stockBinCopy.exists()) stockBinCopy.delete()
        if (::fixture.isInitialized) fixture.close()
    }

    @OptIn(ExperimentalTestApi::class)
    protected fun ComposeUiTest.setFixtureContent(content: @Composable () -> Unit) {
        setContent { fixture.ProvideKoin(content) }
    }

    protected fun selectedMap(slot: CalibrationMapSlot): Pair<TableDefinition, Map3d>? =
        fixture.findMap(slot)

    protected fun selectMap(slot: CalibrationMapSlot, definition: TableDefinition) {
        fixture.selectMap(slot, definition)
    }

    protected fun clearMap(slot: CalibrationMapSlot) {
        fixture.clearMap(slot)
    }

    protected fun findMap(title: String): Pair<TableDefinition, Map3d>? =
        allMaps.find { it.first.tableName == title }

    protected fun findMapStartsWith(prefix: String): Pair<TableDefinition, Map3d>? =
        allMaps.find { it.first.tableName.startsWith(prefix, ignoreCase = true) }

    protected fun findMapContaining(keyword: String): Pair<TableDefinition, Map3d>? =
        allMaps.find { it.first.tableName.contains(keyword, ignoreCase = true) }

    /** Reset the draft BIN to stock state. */
    protected fun resetBin() {
        binFile.copyTo(tempBinFile, overwrite = true)
    }
}
