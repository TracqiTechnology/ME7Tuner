package ui.screens.me7

import data.model.EcuPlatform
import data.profile.ConfigurationProfile
import domain.port.CalibrationMapSlot
import support.TestCarFixture
import java.io.File
import kotlin.test.*

/**
 * Cross-profile validation tests for ME7.
 *
 * Verifies that each ME7 profile compatible with the 551M ECU:
 * 1. Loads without error
 * 2. Has all expected map definition keys
 * 3. Resolves all map definitions against the stock XDF
 */
class Me7ProfileTest {

    companion object {
        private val PROJECT_ROOT = File(System.getProperty("user.dir"))
        private val XDF_FILE = File(PROJECT_ROOT, Me7TestBase.STOCK_XDF_REL)
        private val BIN_FILE = File(PROJECT_ROOT, Me7TestBase.STOCK_BIN_REL)

        /** All ME7 profiles compatible with 551M ECU. */
        val PROFILES = listOf(
            "/profiles/MBox.mxtprofile.json" to "MBox",
            "/profiles/ABox.mxtprofile.json" to "ABox",
            "/profiles/ME7_27T_A4_A6.mxtprofile.json" to "ME7_27T"
        )

        /** Common map keys all 551M profiles should define. */
        val REQUIRED_MAP_KEYS = listOf(
            "KRKTE", "MLHFM", "KFMIOP", "KFMIRL", "KFZWOP", "KFZW",
            "KFVPDKSD", "WDKUGDN", "KFWDKMSN", "KFLDRL", "KFLDIMX", "KFPBRK"
        )

        /** Map slots by profile key. */
        val SLOT_BY_KEY = mapOf(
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

    @BeforeTest
    fun setUp() {
        assertTrue(XDF_FILE.exists(), "XDF not found: ${XDF_FILE.absolutePath}")
        assertTrue(BIN_FILE.exists(), "BIN not found: ${BIN_FILE.absolutePath}")

        fixture = TestCarFixture.unconfined()
        fixture.openCar(
            family = EcuPlatform.ME7,
            bin = BIN_FILE,
            xdf = XDF_FILE,
            openDraft = false,
        )
    }

    @AfterTest
    fun tearDown() {
        if (::fixture.isInitialized) fixture.close()
    }

    private fun loadProfile(resourcePath: String): ConfigurationProfile =
        TestCarFixture.loadProfileResource(resourcePath)

    // ── MBox profile ────────────────────────────────────────────────

    @Test
    fun `MBox - profile has all required map definition keys`() {
        val profile = loadProfile("/profiles/MBox.mxtprofile.json")
        for (key in REQUIRED_MAP_KEYS) {
            assertTrue(
                profile.mapDefinitions.containsKey(key),
                "MBox profile missing map key: $key"
            )
        }
    }

    @Test
    fun `MBox - all map preferences resolve against stock XDF`() {
        fixture.applyBundledProfile("/profiles/MBox.mxtprofile.json")
        for (key in REQUIRED_MAP_KEYS) {
            val slot = SLOT_BY_KEY[key] ?: continue
            val pair = fixture.findMap(slot)
            assertNotNull(pair, "MBox: '$key' should resolve against stock XDF")
            assertTrue(pair.second.zAxis.isNotEmpty(), "MBox: '$key' should have non-empty z-axis data")
        }
    }

    @Test
    fun `MBox - primary fueling config has sane values`() {
        val profile = loadProfile("/profiles/MBox.mxtprofile.json")
        assertTrue(profile.primaryFueling.displacement > 0, "Displacement should be > 0")
        assertTrue(profile.primaryFueling.numCylinders > 0, "Cylinders should be > 0")
        assertTrue(profile.primaryFueling.fuelInjectorSize > 0, "Injector size should be > 0")
        assertTrue(profile.primaryFueling.stoichiometricAfr in 10.0..20.0, "AFR should be 10-20")
    }

    // ── ABox profile ────────────────────────────────────────────────

    @Test
    fun `ABox - profile has all required map definition keys`() {
        val profile = loadProfile("/profiles/ABox.mxtprofile.json")
        for (key in REQUIRED_MAP_KEYS) {
            assertTrue(
                profile.mapDefinitions.containsKey(key),
                "ABox profile missing map key: $key"
            )
        }
    }

    @Test
    fun `ABox - all map preferences resolve against stock XDF`() {
        fixture.applyBundledProfile("/profiles/ABox.mxtprofile.json")
        for (key in REQUIRED_MAP_KEYS) {
            val slot = SLOT_BY_KEY[key] ?: continue
            val pair = fixture.findMap(slot)
            assertNotNull(pair, "ABox: '$key' should resolve against stock XDF")
        }
    }

    @Test
    fun `ABox - primary fueling config has sane values`() {
        val profile = loadProfile("/profiles/ABox.mxtprofile.json")
        assertTrue(profile.primaryFueling.displacement > 0, "Displacement should be > 0")
        assertTrue(profile.primaryFueling.numCylinders > 0, "Cylinders should be > 0")
        assertTrue(profile.primaryFueling.fuelInjectorSize > 0, "Injector size should be > 0")
    }

    // ── ME7_27T_A4_A6 profile ───────────────────────────────────────

    @Test
    fun `ME7_27T - profile has all required map definition keys`() {
        val profile = loadProfile("/profiles/ME7_27T_A4_A6.mxtprofile.json")
        for (key in REQUIRED_MAP_KEYS) {
            assertTrue(
                profile.mapDefinitions.containsKey(key),
                "ME7_27T profile missing map key: $key"
            )
        }
    }

    @Test
    fun `ME7_27T - all map preferences resolve against stock XDF`() {
        fixture.applyBundledProfile("/profiles/ME7_27T_A4_A6.mxtprofile.json")
        for (key in REQUIRED_MAP_KEYS) {
            val slot = SLOT_BY_KEY[key] ?: continue
            val pair = fixture.findMap(slot)
            assertNotNull(pair, "ME7_27T: '$key' should resolve against stock XDF")
        }
    }

    @Test
    fun `ME7_27T - primary fueling config has sane values`() {
        val profile = loadProfile("/profiles/ME7_27T_A4_A6.mxtprofile.json")
        assertTrue(profile.primaryFueling.displacement > 0, "Displacement should be > 0")
        assertTrue(profile.primaryFueling.numCylinders > 0, "Cylinders should be > 0")
        assertTrue(profile.primaryFueling.fuelInjectorSize > 0, "Injector size should be > 0")
    }
}
