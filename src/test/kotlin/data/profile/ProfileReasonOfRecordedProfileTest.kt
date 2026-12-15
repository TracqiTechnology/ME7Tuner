package data.profile

import data.model.EcuPlatform
import data.project.Car
import data.project.CarDefinitions
import data.project.ProjectStore
import domain.port.CalibrationMapSlot
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import support.TestCarFixture
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.prefs.Preferences
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * #206: after a restart the map references the Configuration screen explains come from the profile the car
 * RECORDED, not from the first bundled profile of its family. The two bundled 2.7T profiles name KFZW differently
 * (profiles/MBox.mxtprofile.json: "KFZW"; profiles/ABox.mxtprofile.json: "KFZW (16-bit load)"); MBox is the first
 * ME7 profile of profiles/index.txt.
 */
class ProfileReasonOfRecordedProfileTest {

    private lateinit var root: File
    private lateinit var emptyLegacyPrefs: Preferences
    private var activeFixture: TestCarFixture? = null

    @BeforeEach
    fun setUp() {
        root = Files.createTempDirectory("profile_reason_recorded_").toFile()
        val id = UUID.randomUUID().toString().replace("-", "")
        emptyLegacyPrefs = Preferences.userRoot().node("com/tracqi/mxt/test_profile_reason_$id")
    }

    @AfterEach
    fun tearDown() {
        activeFixture?.close()
        activeFixture = null
        runCatching { emptyLegacyPrefs.removeNode() }
        root.walkBottomUp().forEach { it.setWritable(true); it.delete() }
    }

    /** An ME7 car whose record names [profileName], then a start of the app over that store. */
    private fun startOverCar(profileName: String?): TestCarFixture {
        activeFixture?.close()
        activeFixture = null
        val store = ProjectStore(root)
        val customer = store.addCustomer("You")
        val stock = File(root, "stock.bin").apply { writeBytes(ByteArray(64) { it.toByte() }) }
        store.createCar(
            customer.id, "Car", EcuPlatform.ME7, stock, CarDefinitions(), profileName = profileName, partNumber = null,
        )
        store.lastCarId = store.cars.value.single().id
        store.markMigratedFromPreferences()

        val fixture = TestCarFixture.unconfined(root = root, deleteRootOnClose = false)
        activeFixture = fixture
        fixture.controller.startup(legacyPrefsRoot = emptyLegacyPrefs)
        return fixture
    }

    private fun kfzwNamed(fixture: TestCarFixture): String? =
        fixture.workspace.state.value.unresolvedMapRefsBySlotId[CalibrationMapSlot.KFZW.storageKey]?.tableName

    @Test
    fun `a car that recorded the ABox profile is explained by the ABox profile after a start`() {
        val fixture = startOverCar("Audi B5 RS4 2.7T — ABox")
        assertEquals("KFZW (16-bit load)", kfzwNamed(fixture))
    }

    @Test
    fun `a car with no profile recorded is explained by the first bundled profile of its family`() {
        val fixture = startOverCar(null)
        assertEquals("KFZW", kfzwNamed(fixture))
    }

    @Test
    fun `a car with No profile, or a recorded profile that no longer exists, names no table`() {
        val noProfileFixture = startOverCar(Car.NO_PROFILE)
        val noProfileRefs = noProfileFixture.workspace.state.value.unresolvedMapRefsBySlotId
        assertTrue(noProfileRefs.isEmpty(), "No profile: $noProfileRefs")

        noProfileFixture.close()
        activeFixture = null
        root.walkBottomUp().forEach { it.setWritable(true); it.delete() }
        root.mkdirs()

        val unknownFixture = startOverCar("A profile loaded from a file in an earlier run")
        val unknownRefs = unknownFixture.workspace.state.value.unresolvedMapRefsBySlotId
        assertTrue(unknownRefs.isEmpty(), "unknown name: $unknownRefs")
    }
}
