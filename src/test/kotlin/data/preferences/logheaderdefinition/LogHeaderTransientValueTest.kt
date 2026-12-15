package data.preferences.logheaderdefinition

import data.contract.Me7LogFileContract
import data.contract.Med17LogFileContract
import data.model.EcuPlatform
import data.profile.ProfileCatalog
import support.TestCarFixture
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A test (or a screen) may set a column name on the enum for a while without saving it, as the MED9
 * log tests do. Exporting the car's profile must record what is saved in `Car.setup.settings`, or
 * the default, never that passing value; otherwise the next car open applies it for good.
 */
class LogHeaderTransientValueTest {
    private val rpm = Me7LogFileContract.Header.RPM_COLUMN_HEADER
    private val med17Rpm = Med17LogFileContract.Header.RPM_COLUMN_HEADER
    private val before = rpm.header to med17Rpm.header
    private val fixtures = mutableListOf<TestCarFixture>()

    private fun newFixture(): TestCarFixture = TestCarFixture.unconfined().also { fixtures += it }

    @BeforeTest
    fun resetEnums() {
        rpm.header = rpm.defaultHeader
        med17Rpm.header = med17Rpm.defaultHeader
    }

    @AfterTest
    fun restore() {
        fixtures.forEach { it.close() }
        fixtures.clear()
        rpm.header = before.first
        med17Rpm.header = before.second
    }

    @Test
    fun `an unsaved column name on the enum is not exported`() {
        val fixture = newFixture()
        val opened = fixture.openCar(family = EcuPlatform.ME7)
        val workspace = fixture.workspace

        rpm.header = "nmot_w"
        med17Rpm.header = "nmot_transient"

        val exportedViaWorkspace = workspace.exportCurrentProfile("car")
        val exportedViaCatalog = ProfileCatalog.exportCarProfile(opened.car, "car", emptyList())

        assertEquals("nmot", exportedViaWorkspace.logHeaders.getValue(rpm.name))
        assertEquals("nmot_w", exportedViaWorkspace.med17LogHeaders.getValue(med17Rpm.name))
        assertEquals("nmot", exportedViaCatalog.logHeaders.getValue(rpm.name))
        assertEquals("nmot_w", exportedViaCatalog.med17LogHeaders.getValue(med17Rpm.name))

        // Saved custom headers are exported, while subsequent transient enum edits are still ignored.
        workspace.setLogHeader(rpm, "rpm_saved")
        workspace.setMed17LogHeader(med17Rpm, "med17_rpm_saved")
        rpm.header = "rpm_transient"
        med17Rpm.header = "med17_rpm_transient"

        val exportedAfterSave = workspace.exportCurrentProfile("car-saved")
        assertEquals("rpm_saved", exportedAfterSave.logHeaders.getValue(rpm.name))
        assertEquals("med17_rpm_saved", exportedAfterSave.med17LogHeaders.getValue(med17Rpm.name))
    }

    @Test
    fun `reloading the saved headers drops an unsaved column name`() {
        val fixture = newFixture()
        val opened = fixture.openCar(family = EcuPlatform.ME7)
        // Instantiate StoreProjectWorkspaceRepository so it syncs contract headers on openCar changes
        val workspace = fixture.workspace
        assertEquals("nmot", workspace.state.value.logHeaders[rpm])

        rpm.header = "nmot_w"
        med17Rpm.header = "nmot_transient"

        fixture.controller.closeCar()
        fixture.controller.openCar(opened.car.id)

        assertEquals("nmot", rpm.header)
        assertEquals("nmot_w", med17Rpm.header)
    }
}
