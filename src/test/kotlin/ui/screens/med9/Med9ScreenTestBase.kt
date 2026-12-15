package ui.screens.med9

import androidx.compose.runtime.Composable
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import data.profile.ConfigurationProfile
import domain.math.map.Map3d
import domain.port.CalibrationMapSlot
import support.TestCarFixture
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.assertTrue

/**
 * Shared base for MED9 screen tests.
 *
 * Opens an isolated store-backed MED9 car via [TestCarFixture], parses the real 1K090711S XDF +
 * stock BIN, creates an open draft BIN for write verification, and applies the MED9 profile —
 * with zero global legacy singletons.
 */
abstract class Med9ScreenTestBase {

    companion object {
        private val PROJECT_ROOT = File(System.getProperty("user.dir"))
        val XDF_FILE = File(PROJECT_ROOT, "example/med9/1K090711S.xdf")
        val BIN_FILE = File(PROJECT_ROOT, "example/med9/MED9_STOCK.bin")

        // MED9 XDF map titles (from enhanced 1K090711S.xdf)
        const val KFMIOP_TITLE = "Optimal Engine Torque (KFMIOP)"
        const val KFMIRL_TITLE = "Specified Load (KFMIRL)"
        const val KFLDRL_TITLE = "Boost Linearization (KFLDRL)"
        const val KFLDHBN_TITLE = "Max Compressor Pressure Ratio (KFLDHBN)"
        const val KFLDIMX_TITLE = "Boost I-Regulator Limit (KFLDIMX)"
        const val KFVPDKLD_TITLE = "Max Permissible Pressure Ratio (KFVPDKLD)"
        const val KRKATE_TITLE = "Conversion of Relative Fuel Mass into Effective Injection time (KRKATE)"
        const val KFDPLGU_TITLE = "Boost Altitude Correction (KFDPLGU)"
        const val KFZWOP_TITLE = "Optimal Ignition Angle (KFZWOP)"
        const val WDKUGDN_TITLE = "Throttle Angle No-Restriction (WDKUGDN)"
    }

    protected lateinit var fixture: TestCarFixture
    protected lateinit var tableDefs: List<TableDefinition>
    protected lateinit var allMaps: List<Pair<TableDefinition, Map3d>>
    protected lateinit var tempBinFile: File
    protected lateinit var stockBinCopy: File
    protected lateinit var profile: ConfigurationProfile

    @BeforeTest
    open fun setUp() {
        assertTrue(XDF_FILE.exists(), "XDF not found: ${XDF_FILE.absolutePath}")
        assertTrue(BIN_FILE.exists(), "BIN not found: ${BIN_FILE.absolutePath}")

        fixture = TestCarFixture.unconfined()
        val opened = fixture.openCar(
            family = EcuPlatform.MED9,
            bin = BIN_FILE,
            xdf = XDF_FILE,
            openDraft = true,
        )
        tempBinFile = opened.draft!!.binFile
        stockBinCopy = File.createTempFile("med9_stock_", ".bin")
        BIN_FILE.copyTo(stockBinCopy, overwrite = true)

        tableDefs = fixture.defs
        assertTrue(tableDefs.isNotEmpty(), "XDF produced no table definitions")
        allMaps = fixture.tables

        profile = fixture.applyBundledProfile("/profiles/MED9_Golf_GTI_2_0_TFSI.mxtprofile.json")
    }

    @AfterTest
    open fun tearDown() {
        if (::stockBinCopy.isInitialized && stockBinCopy.exists()) {
            stockBinCopy.delete()
        }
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

    protected fun findMapContaining(keyword: String): Pair<TableDefinition, Map3d>? =
        allMaps.find { it.first.tableName.contains(keyword, ignoreCase = true) }

    protected fun findLargestMapContaining(keyword: String): Pair<TableDefinition, Map3d>? =
        allMaps
            .filter { it.first.tableName.contains(keyword, ignoreCase = true) }
            .maxByOrNull { it.second.xAxis.size * it.second.yAxis.size }

    protected fun readBinBytes(address: Long, length: Int): ByteArray {
        val bytes = ByteArray(length)
        java.io.RandomAccessFile(tempBinFile, "r").use { raf ->
            raf.seek(address)
            raf.readFully(bytes)
        }
        return bytes
    }
}
