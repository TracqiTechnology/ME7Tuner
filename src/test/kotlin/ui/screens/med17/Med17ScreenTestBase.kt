package ui.screens.med17

import androidx.compose.runtime.Composable
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import data.profile.ConfigurationProfile
import domain.math.map.Map3d
import domain.port.CalibrationMapSlot
import support.RequiresPrivateTestData
import support.TestCarFixture
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.assertTrue

/**
 * Shared base for MED17 Compose UI screen tests.
 *
 * Opens an isolated store-backed MED17 car via [TestCarFixture], parses the real 404E XDF +
 * stock BIN, creates an open draft BIN for write verification (leaving R0 untouched), and
 * applies the MED17 profile — with zero global legacy singletons.
 */
@RequiresPrivateTestData
abstract class Med17ScreenTestBase {

    companion object {
        private val PROJECT_ROOT = File(System.getProperty("user.dir"))
        val XDF_FILE = File(PROJECT_ROOT, "example/med17/404E/404E_normal.xdf")
        val BIN_FILE = File(PROJECT_ROOT, "example/med17/404E/MED17_1_62_STOCK.bin")

        // 404E Normal XDF map titles
        const val KFMIOP_TITLE = "Opt eng tq"
        const val KFMIRL_TITLE = "Tgt filling"
        const val KFLDRL_TITLE = "KF to linearize boost pressure = fTV"
        const val KFLDIMX_TITLE = "LDR I controller limitation map"
        const val KFZWOP_TITLE = "Opt model ref ignition"
        const val KFZW_TITLE = "Ignition GDI ex cam control/std valve lift (MAIN) Gasoline 0"
        const val KRKTE_GDI_TITLE = "Conv rel fuel mass rk into effective inj time te"
        const val KRKTE_PFI_TITLE = "Conv rel fuel mass rk to effective inj time te or intake man inj PFI"
        const val WASTEGATE_TITLE = "Precontrol wastegate for LDR inactive"
    }

    protected lateinit var fixture: TestCarFixture
    protected lateinit var tableDefs: List<TableDefinition>
    protected lateinit var allMaps: List<Pair<TableDefinition, Map3d>>
    /** The draft's BIN: every write in these tests lands here, R0 stays at [r0Bin]. */
    protected lateinit var tempBinFile: File
    protected lateinit var r0Bin: File
    protected lateinit var stockBinCopy: File
    protected lateinit var profile: ConfigurationProfile

    @BeforeTest
    open fun setUp() {
        assertTrue(XDF_FILE.exists(), "XDF not found: ${XDF_FILE.absolutePath}")
        assertTrue(BIN_FILE.exists(), "BIN not found: ${BIN_FILE.absolutePath}")

        fixture = TestCarFixture.unconfined()
        val opened = fixture.openCar(
            family = EcuPlatform.MED17,
            bin = BIN_FILE,
            xdf = XDF_FILE,
            openDraft = true,
        )
        tempBinFile = opened.draft!!.binFile
        r0Bin = opened.r0Bin!!
        stockBinCopy = File.createTempFile("med17_stock_", ".bin")
        BIN_FILE.copyTo(stockBinCopy, overwrite = true)

        tableDefs = fixture.defs
        assertTrue(tableDefs.isNotEmpty(), "XDF produced no table definitions")
        allMaps = fixture.tables

        profile = fixture.applyBundledProfile("/profiles/MED17_162_RS3_TTRS_2_5T.mxtprofile.json")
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

    /** Find a map by exact table name. */
    protected fun findMap(title: String): Pair<TableDefinition, Map3d>? =
        allMaps.find { it.first.tableName == title }

    /** Find a map by partial title match (case-insensitive). */
    protected fun findMapContaining(keyword: String): Pair<TableDefinition, Map3d>? =
        allMaps.find { it.first.tableName.contains(keyword, ignoreCase = true) }

    /**
     * Find maps matching a keyword and return the largest one (by total cell count).
     * Useful for finding the "main" ignition or load table among several variants.
     */
    protected fun findLargestMapContaining(keyword: String): Pair<TableDefinition, Map3d>? =
        allMaps
            .filter { it.first.tableName.contains(keyword, ignoreCase = true) }
            .maxByOrNull { it.second.xAxis.size * it.second.yAxis.size }

    /** Read raw bytes from the temp BIN at a given address. */
    protected fun readBinBytes(address: Long, length: Int): ByteArray {
        val bytes = ByteArray(length)
        java.io.RandomAccessFile(tempBinFile, "r").use { raf ->
            raf.seek(address)
            raf.readFully(bytes)
        }
        return bytes
    }
}
