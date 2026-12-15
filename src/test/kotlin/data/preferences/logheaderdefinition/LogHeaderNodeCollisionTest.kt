package data.preferences.logheaderdefinition

import data.contract.Me7LogFileContract
import data.contract.Med17LogFileContract
import data.model.EcuPlatform
import support.TestCarFixture
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.prefs.Preferences
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The ME7 and MED17 log header mappings are two families with two sets of column names. Some names
 * are the same key in both (RPM, STFT, LTFT, ...); applying a profile that carries both (or switching
 * cars in [data.repository.StoreProjectWorkspaceRepository]) must leave each family with its own names.
 */
class LogHeaderNodeCollisionTest {
    private val me7Before = Me7LogFileContract.Header.entries.associateWith { it.header }
    private val med17Before = Med17LogFileContract.Header.entries.associateWith { it.header }
    private val fixtures = mutableListOf<TestCarFixture>()

    private fun newFixture(
        root: File = Files.createTempDirectory("lh_collision_").toFile(),
        deleteRootOnClose: Boolean = true,
    ): TestCarFixture = TestCarFixture.unconfined(root = root, deleteRootOnClose = deleteRootOnClose)
        .also { fixtures += it }

    @BeforeTest
    fun startFromDefaults() {
        Me7LogFileContract.Header.entries.forEach { it.header = it.defaultHeader }
        Med17LogFileContract.Header.entries.forEach { it.header = it.defaultHeader }
    }

    @AfterTest
    fun restoreHeaders() {
        fixtures.forEach { it.close() }
        fixtures.clear()
        me7Before.forEach { (h, v) -> h.header = v }
        med17Before.forEach { (h, v) -> h.header = v }
    }

    @Test
    fun `ME7 rpm column keeps its name after two export and apply cycles`() {
        val fixture = newFixture()
        val opened = fixture.openCar(family = EcuPlatform.ME7)
        val workspace = fixture.workspace

        assertEquals("nmot", Me7LogFileContract.Header.RPM_COLUMN_HEADER.header, "the ME7 default")
        assertEquals("nmot_w", Med17LogFileContract.Header.RPM_COLUMN_HEADER.header, "the MED17 default")

        repeat(2) {
            val exported = workspace.exportCurrentProfile("roundtrip-$it")
            assertNull(workspace.applyProfileToCar(exported))
            fixture.controller.closeCar()
            fixture.controller.openCar(opened.car.id)
        }

        assertEquals("nmot", Me7LogFileContract.Header.RPM_COLUMN_HEADER.header)
        assertEquals("nmot", workspace.state.value.logHeaders[Me7LogFileContract.Header.RPM_COLUMN_HEADER])
        assertEquals("nmot_w", Med17LogFileContract.Header.RPM_COLUMN_HEADER.header)
        assertEquals("nmot_w", workspace.state.value.med17LogHeaders[Med17LogFileContract.Header.RPM_COLUMN_HEADER])
    }

    @Test
    fun `every header present in both families keeps its own default through an export and apply round trip`() {
        val shared = Me7LogFileContract.Header.entries.map { it.name }
            .intersect(Med17LogFileContract.Header.entries.map { it.name }.toSet())
        assertTrue(shared.isNotEmpty())

        val fixture = newFixture()
        val opened = fixture.openCar(family = EcuPlatform.ME7)
        val workspace = fixture.workspace

        repeat(2) {
            val exported = workspace.exportCurrentProfile("shared-$it")
            assertNull(workspace.applyProfileToCar(exported))
            fixture.controller.closeCar()
            fixture.controller.openCar(opened.car.id)
        }

        for (name in shared) {
            val me7 = Me7LogFileContract.Header.valueOf(name)
            val med17 = Med17LogFileContract.Header.valueOf(name)
            assertEquals(me7.defaultHeader, me7.header, "ME7 enum $name")
            assertEquals(me7.defaultHeader, workspace.state.value.logHeaders[me7], "ME7 workspace $name")
            assertEquals(med17.defaultHeader, med17.header, "MED17 enum $name")
            assertEquals(med17.defaultHeader, workspace.state.value.med17LogHeaders[med17], "MED17 workspace $name")
        }
    }

    @Test
    fun `an ME7 profile with no MED17 log headers leaves MED17 rpm at nmot_w through an export and apply`() {
        // The bundled ME7_27T_A4_A6 carries logHeaders (RPM = nmot) and no med17LogHeaders: ME7 writes last
        val profile = TestCarFixture.loadProfileResource("/profiles/ME7_27T_A4_A6.mxtprofile.json")
        assertTrue(profile.med17LogHeaders.isEmpty(), "the profile carries no MED17 log headers")

        val fixture = newFixture()
        fixture.openCar(family = EcuPlatform.ME7)
        val workspace = fixture.workspace

        assertNull(workspace.applyProfileToCar(profile))
        assertEquals(
            "nmot_w",
            workspace.state.value.med17LogHeaders[Med17LogFileContract.Header.RPM_COLUMN_HEADER],
            "stored MED17 rpm"
        )

        val exported = workspace.exportCurrentProfile("export")
        assertEquals(
            "nmot_w",
            exported.med17LogHeaders[Med17LogFileContract.Header.RPM_COLUMN_HEADER.name],
            "exported MED17 rpm"
        )
        assertNull(workspace.applyProfileToCar(exported))

        assertEquals("nmot_w", Med17LogFileContract.Header.RPM_COLUMN_HEADER.header)
        assertEquals("nmot", Me7LogFileContract.Header.RPM_COLUMN_HEADER.header)
        assertEquals("nmot_w", workspace.state.value.med17LogHeaders[Med17LogFileContract.Header.RPM_COLUMN_HEADER])
        assertEquals("nmot", workspace.state.value.logHeaders[Me7LogFileContract.Header.RPM_COLUMN_HEADER])
    }

    @Test
    fun `ME7 and MED17 header overrides are isolated per car and persist across restart`() {
        val root = Files.createTempDirectory("lh_per_car_").toFile()
        val emptyLegacy = Preferences.userRoot().node("com/tracqi/mxt/test_lh_col_${UUID.randomUUID().toString().replace("-", "")}")
        try {
            val fixture = newFixture(root = root, deleteRootOnClose = false)
            val workspace = fixture.workspace

            val carA = fixture.openCar(family = EcuPlatform.ME7, carName = "ME7 Car")
            workspace.setLogHeader(Me7LogFileContract.Header.RPM_COLUMN_HEADER, "me7_rpm_a")
            workspace.setMed17LogHeader(Med17LogFileContract.Header.RPM_COLUMN_HEADER, "med17_rpm_a")

            val carB = fixture.openCar(family = EcuPlatform.MED17, carName = "MED17 Car")
            assertEquals("nmot", workspace.state.value.logHeaders[Me7LogFileContract.Header.RPM_COLUMN_HEADER])
            assertEquals("nmot_w", workspace.state.value.med17LogHeaders[Med17LogFileContract.Header.RPM_COLUMN_HEADER])
            workspace.setMed17LogHeader(Med17LogFileContract.Header.RPM_COLUMN_HEADER, "med17_rpm_b")

            // Switching back to Car A restores Car A's independent headers without Car B bleed
            fixture.controller.openCar(carA.car.id)
            assertEquals("me7_rpm_a", workspace.state.value.logHeaders[Me7LogFileContract.Header.RPM_COLUMN_HEADER])
            assertEquals("med17_rpm_a", workspace.state.value.med17LogHeaders[Med17LogFileContract.Header.RPM_COLUMN_HEADER])
            assertEquals("me7_rpm_a", Me7LogFileContract.Header.RPM_COLUMN_HEADER.header)
            assertEquals("med17_rpm_a", Med17LogFileContract.Header.RPM_COLUMN_HEADER.header)

            // Persist across restart
            fixture.store.markMigratedFromPreferences()
            fixture.close()

            val restarted = newFixture(root = root, deleteRootOnClose = false)
            restarted.controller.startup(legacyPrefsRoot = emptyLegacy)
            val restartedWs = restarted.workspace
            assertEquals("me7_rpm_a", restartedWs.state.value.logHeaders[Me7LogFileContract.Header.RPM_COLUMN_HEADER])
            assertEquals("med17_rpm_a", restartedWs.state.value.med17LogHeaders[Med17LogFileContract.Header.RPM_COLUMN_HEADER])

            restarted.controller.openCar(carB.car.id)
            assertEquals("nmot", restartedWs.state.value.logHeaders[Me7LogFileContract.Header.RPM_COLUMN_HEADER])
            assertEquals("med17_rpm_b", restartedWs.state.value.med17LogHeaders[Med17LogFileContract.Header.RPM_COLUMN_HEADER])
        } finally {
            runCatching { emptyLegacy.removeNode() }
            root.walkBottomUp().forEach { it.setWritable(true); it.delete() }
        }
    }
}
