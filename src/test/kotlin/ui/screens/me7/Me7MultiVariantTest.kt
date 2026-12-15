package ui.screens.me7

import data.model.EcuPlatform
import data.writer.BinWriter
import domain.math.map.Map3d
import domain.port.CalibrationMapSlot
import support.TestCarFixture
import ui.screens.med17.BinaryDiffHelper
import java.io.File
import kotlin.test.*

/**
 * Multi-variant end-to-end write tests for all ME7 XDF/BIN pairs.
 *
 * For each XDF/BIN pair:
 * 1. Parse XDF + BIN
 * 2. Apply MBox profile
 * 3. Verify all 13 map slots resolve
 * 4. For each writable map: identity-write → binary diff
 *
 * Binary diff asserts that ONLY the expected address range was modified.
 */
class Me7MultiVariantTest {

    data class Variant(
        val name: String,
        val xdfPath: String,
        val binPath: String
    )

    companion object {
        private val PROJECT_ROOT = File(System.getProperty("user.dir"))

        val VARIANTS = listOf(
            Variant("stock", Me7TestBase.STOCK_XDF_REL, Me7TestBase.STOCK_BIN_REL),
            Variant("16bit-kfzw", Me7TestBase.XDF_16BIT, Me7TestBase.BIN_16BIT),
            Variant("5120", Me7TestBase.XDF_16BIT, Me7TestBase.BIN_5120),
            Variant("5120-nyet", Me7TestBase.XDF_16BIT, Me7TestBase.BIN_NYET),
            Variant("5120-16bit", Me7TestBase.XDF_16BIT, Me7TestBase.BIN_5120_16BIT)
        )

        /** All map slots the MBox profile should populate. */
        val MAP_SLOTS = listOf(
            "KRKTE" to CalibrationMapSlot.KRKTE,
            "MLHFM" to CalibrationMapSlot.MLHFM,
            "KFMIOP" to CalibrationMapSlot.KFMIOP,
            "KFMIRL" to CalibrationMapSlot.KFMIRL,
            "KFZWOP" to CalibrationMapSlot.KFZWOP,
            "KFZW" to CalibrationMapSlot.KFZW,
            "KFVPDKSD" to CalibrationMapSlot.KFVPDKSD,
            "WDKUGDN" to CalibrationMapSlot.WDKUGDN,
            "KFWDKMSN" to CalibrationMapSlot.KFWDKMSN,
            "KFLDRL" to CalibrationMapSlot.KFLDRL,
            "KFLDIMX" to CalibrationMapSlot.KFLDIMX,
            "KFPBRK" to CalibrationMapSlot.KFPBRK,
            "KFPBRKNW" to CalibrationMapSlot.KFPBRKNW,
        )
    }

    private lateinit var fixture: TestCarFixture
    private lateinit var tempBinFile: File
    private lateinit var stockBinCopy: File

    @AfterTest
    fun tearDown() {
        if (::stockBinCopy.isInitialized && stockBinCopy.exists()) stockBinCopy.delete()
        if (::fixture.isInitialized) fixture.close()
    }

    private fun loadVariant(variant: Variant) {
        if (::fixture.isInitialized) fixture.close()
        if (::stockBinCopy.isInitialized && stockBinCopy.exists()) stockBinCopy.delete()

        val xdfFile = File(PROJECT_ROOT, variant.xdfPath)
        val binFile = File(PROJECT_ROOT, variant.binPath)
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
        stockBinCopy = File.createTempFile("me7_stock_${variant.name}_", ".bin")
        binFile.copyTo(stockBinCopy, overwrite = true)

        fixture.applyBundledProfile("/profiles/MBox.mxtprofile.json")
    }

    /**
     * Identity-write a resolved map and verify only its bytes changed.
     * Some maps may not differ from stock after identity write (equation rounding).
     */
    private fun verifyIdentityWrite(mapKey: String, slot: CalibrationMapSlot, requireChanges: Boolean = false) {
        val pair = fixture.findMap(slot) ?: fail("$mapKey preference not resolved")
        val (def, map) = pair

        // Skip degenerate maps (no z-axis data or address=0)
        if (map.zAxis.isEmpty() || def.zAxis.address == 0) return

        BinWriter.write(tempBinFile, def, map, knownDefinitions = fixture.defs)
        BinaryDiffHelper.assertOnlyExpectedBytesChanged(
            stockBinCopy, tempBinFile, def, requireChanges = requireChanges
        )

        // Reset for next write
        stockBinCopy.copyTo(tempBinFile, overwrite = true)
    }

    private fun verifyIncompatibleMapWriteRejected(
        variantName: String,
        mapKey: String,
        slot: CalibrationMapSlot,
    ) {
        loadVariant(VARIANTS.first { it.name == variantName })
        val (definition, map) = fixture.findMap(slot) ?: fail("$mapKey preference not resolved")
        val before = tempBinFile.readBytes()

        // Writing the map back exactly as read changes nothing, so it is allowed.
        BinWriter.write(tempBinFile, definition, map, knownDefinitions = fixture.defs)
        assertContentEquals(before, tempBinFile.readBytes(), "Unchanged write must leave BIN byte-identical")

        // Any real edit (what the KFZW calculator does) is refused: the 16-bit
        // definition's breakpoints read as one repeated value in this 8-bit BIN.
        val cells = map.zAxis.flatten()
        val other = cells.firstOrNull { it != cells.first() } ?: fail("$mapKey has no distinct cell to edit")
        val edited = Map3d(map).apply { zAxis[0][0] = other }
        val error = assertFailsWith<IllegalArgumentException> {
            BinWriter.write(tempBinFile, definition, edited, knownDefinitions = fixture.defs)
        }

        assertTrue(error.message.orEmpty().contains("does not match"), error.message)
        assertContentEquals(before, tempBinFile.readBytes(), "Rejected write must leave BIN byte-identical")
    }

    // ── Stock variant ──────────────────────────────────────────────────

    @Test fun `stock - all map preferences resolve`() = verifyAllPreferences("stock")
    @Test fun `stock - write KRKTE`() = verifyWrite("stock", "KRKTE", CalibrationMapSlot.KRKTE)
    @Test fun `stock - write MLHFM`() = verifyWrite("stock", "MLHFM", CalibrationMapSlot.MLHFM)
    @Test fun `stock - write KFMIOP`() = verifyWrite("stock", "KFMIOP", CalibrationMapSlot.KFMIOP)
    @Test fun `stock - write KFMIRL`() = verifyWrite("stock", "KFMIRL", CalibrationMapSlot.KFMIRL)
    @Test fun `stock - write KFZWOP`() = verifyWrite("stock", "KFZWOP", CalibrationMapSlot.KFZWOP)
    @Test fun `stock - write KFZW`() = verifyWrite("stock", "KFZW", CalibrationMapSlot.KFZW)
    @Test fun `stock - write KFVPDKSD`() = verifyWrite("stock", "KFVPDKSD", CalibrationMapSlot.KFVPDKSD)
    @Test fun `stock - write WDKUGDN`() = verifyWrite("stock", "WDKUGDN", CalibrationMapSlot.WDKUGDN)
    @Test fun `stock - write KFWDKMSN`() = verifyWrite("stock", "KFWDKMSN", CalibrationMapSlot.KFWDKMSN)
    @Test fun `stock - write KFLDRL`() = verifyWrite("stock", "KFLDRL", CalibrationMapSlot.KFLDRL)
    @Test fun `stock - write KFLDIMX`() = verifyWrite("stock", "KFLDIMX", CalibrationMapSlot.KFLDIMX)
    @Test fun `stock - write KFPBRK`() = verifyWrite("stock", "KFPBRK", CalibrationMapSlot.KFPBRK)
    @Test fun `stock - write KFPBRKNW`() = verifyWrite("stock", "KFPBRKNW", CalibrationMapSlot.KFPBRKNW)

    // ── 16-bit KFZW variant ─────────────────────────────────────────

    @Test fun `16bit-kfzw - all map preferences resolve`() = verifyAllPreferences("16bit-kfzw")
    @Test fun `16bit-kfzw - write KRKTE`() = verifyWrite("16bit-kfzw", "KRKTE", CalibrationMapSlot.KRKTE)
    @Test fun `16bit-kfzw - write MLHFM`() = verifyWrite("16bit-kfzw", "MLHFM", CalibrationMapSlot.MLHFM)
    @Test fun `16bit-kfzw - write KFMIOP`() = verifyWrite("16bit-kfzw", "KFMIOP", CalibrationMapSlot.KFMIOP)
    @Test fun `16bit-kfzw - write KFMIRL`() = verifyWrite("16bit-kfzw", "KFMIRL", CalibrationMapSlot.KFMIRL)
    @Test fun `16bit-kfzw - write KFZWOP`() = verifyWrite("16bit-kfzw", "KFZWOP", CalibrationMapSlot.KFZWOP)
    @Test fun `16bit-kfzw - write KFZW`() = verifyWrite("16bit-kfzw", "KFZW", CalibrationMapSlot.KFZW)
    @Test fun `16bit-kfzw - write KFLDRL`() = verifyWrite("16bit-kfzw", "KFLDRL", CalibrationMapSlot.KFLDRL)
    @Test fun `16bit-kfzw - write KFLDIMX`() = verifyWrite("16bit-kfzw", "KFLDIMX", CalibrationMapSlot.KFLDIMX)
    @Test fun `16bit-kfzw - write KFPBRK`() = verifyWrite("16bit-kfzw", "KFPBRK", CalibrationMapSlot.KFPBRK)

    // ── 5120 variant ────────────────────────────────────────────────

    @Test fun `5120 - all map preferences resolve`() = verifyAllPreferences("5120")
    @Test fun `5120 - write KRKTE`() = verifyWrite("5120", "KRKTE", CalibrationMapSlot.KRKTE)
    @Test fun `5120 - write KFMIOP`() = verifyWrite("5120", "KFMIOP", CalibrationMapSlot.KFMIOP)
    @Test fun `5120 - incompatible 16-bit KFZW is rejected safely`() =
        verifyIncompatibleMapWriteRejected("5120", "KFZW", CalibrationMapSlot.KFZW)
    @Test fun `5120 - write KFLDRL`() = verifyWrite("5120", "KFLDRL", CalibrationMapSlot.KFLDRL)
    @Test fun `5120 - write KFLDIMX`() = verifyWrite("5120", "KFLDIMX", CalibrationMapSlot.KFLDIMX)

    // ── 5120-nyet variant ───────────────────────────────────────────

    @Test fun `5120-nyet - all map preferences resolve`() = verifyAllPreferences("5120-nyet")
    @Test fun `5120-nyet - write KRKTE`() = verifyWrite("5120-nyet", "KRKTE", CalibrationMapSlot.KRKTE)
    @Test fun `5120-nyet - write KFMIOP`() = verifyWrite("5120-nyet", "KFMIOP", CalibrationMapSlot.KFMIOP)
    @Test fun `5120-nyet - incompatible 16-bit KFZW is rejected safely`() =
        verifyIncompatibleMapWriteRejected("5120-nyet", "KFZW", CalibrationMapSlot.KFZW)
    @Test fun `5120-nyet - write KFLDRL`() = verifyWrite("5120-nyet", "KFLDRL", CalibrationMapSlot.KFLDRL)

    // ── 5120-16bit variant ──────────────────────────────────────────

    @Test fun `5120-16bit - all map preferences resolve`() = verifyAllPreferences("5120-16bit")
    @Test fun `5120-16bit - write KRKTE`() = verifyWrite("5120-16bit", "KRKTE", CalibrationMapSlot.KRKTE)
    @Test fun `5120-16bit - write KFMIOP`() = verifyWrite("5120-16bit", "KFMIOP", CalibrationMapSlot.KFMIOP)
    @Test fun `5120-16bit - write KFZW`() = verifyWrite("5120-16bit", "KFZW", CalibrationMapSlot.KFZW)
    @Test fun `5120-16bit - write KFLDRL`() = verifyWrite("5120-16bit", "KFLDRL", CalibrationMapSlot.KFLDRL)

    // ── Helpers ─────────────────────────────────────────────────────

    private fun verifyAllPreferences(variantName: String) {
        val variant = VARIANTS.first { it.name == variantName }
        loadVariant(variant)

        for ((key, slot) in MAP_SLOTS) {
            val pair = fixture.findMap(slot)
            assertNotNull(pair, "MBox profile should resolve '$key' for variant ${variant.name}")
            assertTrue(pair.first.tableName.isNotEmpty(), "'$key' table name should be non-empty")
        }
    }

    private fun verifyWrite(variantName: String, mapKey: String, slot: CalibrationMapSlot) {
        val variant = VARIANTS.first { it.name == variantName }
        loadVariant(variant)
        verifyIdentityWrite(mapKey, slot)
    }
}
