package data.preferences.logheaderdefinition

import data.contract.Me7LogFileContract
import data.contract.Med17LogFileContract
import data.project.LegacyPreferencesMigration
import support.TestCarFixture
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.prefs.Preferences
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * What an install that stored both families in one legacy `data/preferences/logheaderdefinition`
 * node keeps when [LegacyPreferencesMigration] reads it into `ProjectStore` (`car.json`).
 */
class LogHeaderNodeMigrationTest {
    private val me7Before = Me7LogFileContract.Header.entries.associateWith { it.header }
    private val med17Before = Med17LogFileContract.Header.entries.associateWith { it.header }

    private lateinit var root: Preferences
    private lateinit var base: Preferences
    private lateinit var shared: Preferences
    private lateinit var tempDir: File

    private val me7Rpm = Me7LogFileContract.Header.RPM_COLUMN_HEADER
    private val med17Rpm = Med17LogFileContract.Header.RPM_COLUMN_HEADER

    @BeforeTest
    fun setUp() {
        val id = UUID.randomUUID().toString().replace("-", "")
        root = Preferences.userRoot().node("com/tracqi/mxt/test_lh_mig_$id")
        base = root.node("data/preferences")
        shared = base.node("logheaderdefinition")
        tempDir = Files.createTempDirectory("lh_mig_store_").toFile()
        // Populate a legacy BIN path so LegacyPreferencesMigration.hasLegacyState(root) is true.
        base.node("bin").put("file_path_key", File(tempDir, "legacy.bin").absolutePath)
    }

    @AfterTest
    fun cleanUp() {
        runCatching { root.removeNode() }
        tempDir.walkBottomUp().forEach { it.setWritable(true); it.delete() }
        me7Before.forEach { (h, v) -> h.header = v }
        med17Before.forEach { (h, v) -> h.header = v }
    }

    @Test
    fun `a value that is the other family's default is dropped, the family falls back to its own default`() {
        // Written by MED17 into the ME7 slot (rpm), and by ME7 into the MED17 slot (boost pressure)
        val boostMe7 = Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER
        val boostMed17 = Med17LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER
        assertEquals(false, boostMe7.defaultHeader == boostMed17.defaultHeader, "the two families name it differently")
        shared.put(me7Rpm.name, med17Rpm.defaultHeader)
        shared.put(boostMed17.name, boostMe7.defaultHeader)

        val snap = assertNotNull(LegacyPreferencesMigration.readSnapshot(userRoot = root))
        val settings = assertNotNull(snap.setup.settings)

        assertEquals(me7Rpm.defaultHeader, settings.logHeaders[me7Rpm.name], "ME7 rpm falls back to nmot")
        assertEquals(med17Rpm.defaultHeader, settings.med17LogHeaders[med17Rpm.name], "MED17 rpm keeps its default")
        assertEquals(boostMe7.defaultHeader, settings.logHeaders[boostMe7.name], "ME7 keeps its own name")
        assertEquals(
            boostMed17.defaultHeader,
            settings.med17LogHeaders[boostMed17.name],
            "MED17 boost pressure falls back to its default"
        )
        // LegacyPreferencesMigration must remain strictly read-only on OS preferences
        assertFalse(shared.nodeExists("med17"), "readSnapshot must not mutate legacy OS preferences")
        assertEquals(med17Rpm.defaultHeader, shared.get(me7Rpm.name, null))
    }

    @Test
    fun `a user's own name in a key both families use is kept for both`() {
        shared.put(me7Rpm.name, "rpm_user")

        val snap = assertNotNull(LegacyPreferencesMigration.readSnapshot(userRoot = root))
        val settings = assertNotNull(snap.setup.settings)

        assertEquals("rpm_user", settings.logHeaders[me7Rpm.name])
        assertEquals("rpm_user", settings.med17LogHeaders[med17Rpm.name])
    }

    @Test
    fun `a key only MED17 uses moves to the MED17 headers and is absent from ME7`() {
        val med17Only = Med17LogFileContract.Header.entries.map { it.name }
            .first { name -> Me7LogFileContract.Header.entries.none { it.name == name } }
        shared.put(med17Only, "custom_name")

        val snap = assertNotNull(LegacyPreferencesMigration.readSnapshot(userRoot = root))
        val settings = assertNotNull(snap.setup.settings)

        assertNull(settings.logHeaders[med17Only])
        assertEquals("custom_name", settings.med17LogHeaders[med17Only])
    }

    @Test
    fun `a key only ME7 uses stays in ME7 headers and is not copied to MED17`() {
        val me7Only = Me7LogFileContract.Header.entries.map { it.name }
            .first { name -> Med17LogFileContract.Header.entries.none { it.name == name } }
        shared.put(me7Only, "custom_name")

        val snap = assertNotNull(LegacyPreferencesMigration.readSnapshot(userRoot = root))
        val settings = assertNotNull(snap.setup.settings)

        assertEquals("custom_name", settings.logHeaders[me7Only])
        assertNull(settings.med17LogHeaders[me7Only])
    }

    @Test
    fun `after the split flag is set, a later value in either node is preserved independently`() {
        val med17Node = shared.node("med17")
        med17Node.putBoolean("splitFromSharedNode", true)
        shared.put(me7Rpm.name, med17Rpm.defaultHeader) // after the split this is the user's own ME7 choice
        med17Node.put(med17Rpm.name, "custom_med17_rpm")

        val snap = assertNotNull(LegacyPreferencesMigration.readSnapshot(userRoot = root))
        val settings = assertNotNull(snap.setup.settings)

        assertEquals(med17Rpm.defaultHeader, settings.logHeaders[me7Rpm.name])
        assertEquals("custom_med17_rpm", settings.med17LogHeaders[med17Rpm.name])
    }

    @Test
    fun `AppProjectController startup migrates legacy log headers into StoreProjectWorkspaceRepository`() {
        shared.put(me7Rpm.name, "rpm_custom_migrated")
        val med17Only = Med17LogFileContract.Header.entries
            .first { h -> Me7LogFileContract.Header.entries.none { it.name == h.name } }
        shared.put(med17Only.name, "med17_only_migrated")

        val storeDir = File(tempDir, "store").apply { mkdirs() }
        TestCarFixture.unconfined(root = storeDir, deleteRootOnClose = false).use { fixture ->
            fixture.controller.startup(legacyPrefsRoot = root)
            val wsState = fixture.workspace.state.value

            assertEquals("rpm_custom_migrated", wsState.logHeaders[me7Rpm])
            assertEquals("rpm_custom_migrated", wsState.med17LogHeaders[med17Rpm])
            assertEquals("med17_only_migrated", wsState.med17LogHeaders[med17Only])
        }
    }
}
