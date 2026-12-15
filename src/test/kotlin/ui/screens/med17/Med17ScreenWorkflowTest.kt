package ui.screens.med17

import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import data.writer.BinWriter
import domain.math.map.Map3d
import domain.model.krkte.KrkteCalculator
import domain.model.pfi.PfiShareCalculator
import domain.port.CalibrationMapSlot
import java.io.File
import kotlin.test.*
import support.RequiresPrivateTestData
import support.TestCarFixture

/**
 * MED17 screen-level calculation pipeline tests.
 *
 * Validates that domain calculators produce plausible values,
 * profile-driven calibration map slots resolve correctly from the
 * 404E XDF/BIN pair, and BinWriter identity writes produce
 * valid binary output with no stray byte mutations.
 */
@RequiresPrivateTestData
class Med17ScreenWorkflowTest {

    companion object {
        private val PROJECT_ROOT = File(System.getProperty("user.dir"))
        private val XDF_FILE = File(PROJECT_ROOT, "example/med17/404E/404E_normal.xdf")
        private val BIN_FILE = File(PROJECT_ROOT, "example/med17/404E/MED17_1_62_STOCK.bin")
    }

    private lateinit var fixture: TestCarFixture
    private lateinit var tempBinFile: File
    private lateinit var stockBinCopy: File
    private lateinit var allMaps: List<Pair<TableDefinition, Map3d>>

    @BeforeTest
    fun setUp() {
        fixture = TestCarFixture.unconfined()
        val opened = fixture.openCar(
            family = EcuPlatform.MED17,
            bin = BIN_FILE,
            xdf = XDF_FILE,
            openDraft = true,
        )
        tempBinFile = opened.draft!!.binFile
        stockBinCopy = File.createTempFile("med17_stock_", ".bin")
        BIN_FILE.copyTo(stockBinCopy, overwrite = true)

        allMaps = fixture.tables
        fixture.applyBundledProfile("/profiles/MED17_162_RS3_TTRS_2_5T.mxtprofile.json")
    }

    @AfterTest
    fun tearDown() {
        if (::stockBinCopy.isInitialized && stockBinCopy.exists()) stockBinCopy.delete()
        if (::fixture.isInitialized) fixture.close()
    }

    private fun resetBin() {
        BIN_FILE.copyTo(tempBinFile, overwrite = true)
    }

    // ── 1. KRKTE Workflow ────────────────────────────────────────────────

    @Test
    fun `KRKTE PFI calculation produces plausible value for DNWA`() {
        // Profile: displacement=0.496, stoichAfr=14.7, gasDensity=0.755, injSize=220.0
        val krkte = KrkteCalculator.calculateKrkte(
            airDensityGramsPerDecimetersCubed = 1.293,
            cylinderDisplacementDecimetersCubed = 0.496,
            fuelInjectorSizeCubicCentimeters = 220.0,
            gasolineGramsPerCubicCentimeter = 0.755,
            stoichiometricAirFuelRatio = 14.7
        )
        assertTrue(krkte in 0.10..0.30, "PFI KRKTE=$krkte should be in 0.10-0.30 ms/%")
    }

    @Test
    fun `KRKTE GDI produces smaller value than PFI`() {
        val pfi = KrkteCalculator.calculateKrkte(1.293, 0.496, 220.0, 0.755, 14.7)
        val gdi = KrkteCalculator.calculateKrkte(1.293, 0.496, 380.0, 0.755, 14.7)
        assertTrue(gdi < pfi, "GDI KRKTE=$gdi should be < PFI KRKTE=$pfi (bigger injector)")
        assertTrue(gdi in 0.01..0.15, "GDI KRKTE=$gdi should be in 0.01-0.15 ms/%")
    }

    // ── 2. KFMIOP + KFMIRL Workflow ──────────────────────────────────────

    @Test
    fun `KFMIOP and KFMIRL preferences resolve from profile`() {
        val kfmiop = fixture.findMap(CalibrationMapSlot.KFMIOP)
        val kfmirl = fixture.findMap(CalibrationMapSlot.KFMIRL)
        assertNotNull(kfmiop, "KFMIOP should resolve from profile")
        assertNotNull(kfmirl, "KFMIRL should resolve from profile")
    }

    @Test
    fun `KFMIOP write produces valid binary output`() {
        resetBin()
        val kfmiopPair = fixture.findMap(CalibrationMapSlot.KFMIOP)
            ?: fail("KFMIOP not resolved from profile")
        // Identity write: write existing map data back
        BinWriter.write(tempBinFile, kfmiopPair.first, kfmiopPair.second, knownDefinitions = fixture.defs)
        BinaryDiffHelper.assertOnlyExpectedBytesChanged(
            stockBinCopy, tempBinFile, kfmiopPair.first, requireChanges = false
        )
    }

    @Test
    fun `KFMIRL write produces valid binary output`() {
        resetBin()
        val kfmirlPair = fixture.findMap(CalibrationMapSlot.KFMIRL)
            ?: fail("KFMIRL not resolved from profile")
        BinWriter.write(tempBinFile, kfmirlPair.first, kfmirlPair.second, knownDefinitions = fixture.defs)
        BinaryDiffHelper.assertOnlyExpectedBytesChanged(
            stockBinCopy, tempBinFile, kfmirlPair.first, requireChanges = false
        )
    }

    // ── 3. KFZWOP + KFZW Workflow ────────────────────────────────────────

    @Test
    fun `KFZWOP and KFZW preferences resolve from profile`() {
        val kfzwop = fixture.findMap(CalibrationMapSlot.KFZWOP)
        val kfzw = fixture.findMap(CalibrationMapSlot.KFZW)
        assertNotNull(kfzwop, "KFZWOP should resolve from profile")
        assertNotNull(kfzw, "KFZW should resolve from profile")
    }

    @Test
    fun `KFZWOP timing values are within physical bounds`() {
        val kfzwopPair = fixture.findMap(CalibrationMapSlot.KFZWOP)
            ?: fail("KFZWOP not resolved from profile")
        for (row in kfzwopPair.second.zAxis) {
            for (v in row) {
                assertTrue(
                    v in -20.0..80.0,
                    "KFZWOP timing=$v should be in -20..80 grad KW"
                )
            }
        }
    }

    @Test
    fun `KFZW write produces valid binary output`() {
        resetBin()
        val kfzwPair = fixture.findMap(CalibrationMapSlot.KFZW)
            ?: fail("KFZW not resolved from profile")
        BinWriter.write(tempBinFile, kfzwPair.first, kfzwPair.second, knownDefinitions = fixture.defs)
        BinaryDiffHelper.assertOnlyExpectedBytesChanged(
            stockBinCopy, tempBinFile, kfzwPair.first, requireChanges = false
        )
    }

    @Test
    fun `KFZW switch maps from profile resolve in XDF`() {
        val switchCount = fixture.calibration.kfzwSwitchMapCount()
        assertTrue(
            switchCount >= 6,
            "Profile should load >= 6 KFZW switch maps, got $switchCount"
        )
        val switchMaps = fixture.calibration.kfzwSwitchMaps()
        for ((idx, pair) in switchMaps) {
            assertNotNull(pair, "Switch map $idx should resolve")
            val map = pair!!.second
            assertTrue(map.zAxis.isNotEmpty(), "Switch map $idx should have Z data")
        }
    }

    // ── 4. Dual Injection Workflow ───────────────────────────────────────

    @Test
    fun `KRKTE PFI and GDI preferences resolve from profile`() {
        val pfi = fixture.findMap(CalibrationMapSlot.KRKTE_PFI)
        val gdi = fixture.findMap(CalibrationMapSlot.KRKTE_GDI)
        assertNotNull(pfi, "KRKTE_PFI should resolve from profile")
        assertNotNull(gdi, "KRKTE_GDI should resolve from profile")
    }

    @Test
    fun `PFI share calculator produces plausible default curve`() {
        val result = PfiShareCalculator.calculateRpmDependentShare()
        assertEquals(
            PfiShareCalculator.DEFAULT_RPM_AXIS.size,
            result.rpmAxis.size,
            "Default result should have same size as default RPM axis"
        )

        // Verify shares at key RPM points via interpolation from the result
        for (i in result.rpmAxis.indices) {
            val rpm = result.rpmAxis[i]
            val share = result.pfiSharePercent[i]
            assertTrue(
                share in 0.0..100.0,
                "PFI share at RPM=$rpm should be in 0-100%, got $share"
            )
        }

        // Check mid-range PFI share is higher than extremes (shape validation)
        val lowRpmShare = result.pfiSharePercent.first()
        val midIdx = result.rpmAxis.size / 2
        val midRpmShare = result.pfiSharePercent[midIdx]
        val highRpmShare = result.pfiSharePercent.last()
        assertTrue(
            midRpmShare > lowRpmShare,
            "Mid-range PFI share ($midRpmShare) should exceed low-RPM ($lowRpmShare)"
        )
        assertTrue(
            midRpmShare > highRpmShare,
            "Mid-range PFI share ($midRpmShare) should exceed high-RPM ($highRpmShare)"
        )
    }

    @Test
    fun `KRKTE PFI write produces valid binary output`() {
        resetBin()
        val pfiPair = fixture.findMap(CalibrationMapSlot.KRKTE_PFI)
            ?: fail("KRKTE_PFI not resolved from profile")
        BinWriter.write(tempBinFile, pfiPair.first, pfiPair.second, knownDefinitions = fixture.defs)
        BinaryDiffHelper.assertOnlyExpectedBytesChanged(
            stockBinCopy, tempBinFile, pfiPair.first, requireChanges = false
        )
    }

    // ── 5. RKW Workflow ──────────────────────────────────────────────────

    @Test
    fun `RKW default resolves to Gasoline 0 variant`() {
        val rkw = fixture.findMap(CalibrationMapSlot.RKW)
        assertNotNull(rkw, "rk_w should resolve from profile")
        assertTrue(
            rkw.first.tableName.contains("Gasoline 0", ignoreCase = true),
            "Default rk_w should be Gasoline 0 variant, got: ${rkw.first.tableName}"
        )
    }

    @Test
    fun `RKW switch map table names all exist in XDF`() {
        // The profile defines 6 RKW_SWITCH variants — verify they all exist in the XDF
        val expectedNames = listOf(
            "Rel fuel mass fac inj type corr HO1 Gasoline 0",
            "Rel fuel mass fac inj type corr HO1 Ethanol 0",
            "Rel fuel mass fac inj type corr HO1 Gasoline 1",
            "Rel fuel mass fac inj type corr HO1 Ethanol 1",
            "Rel fuel mass fac inj type corr HO1 Gasoline 2",
            "Rel fuel mass fac inj type corr HO1 Ethanol 2"
        )
        for (name in expectedNames) {
            val found = allMaps.any { (def, _) ->
                def.tableName.contains(name, ignoreCase = true)
            }
            assertTrue(found, "XDF should contain rk_w variant: $name")
        }
    }
}
