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
 * Log contract headers on [Me7LogFileContract.Header] and [Med17LogFileContract.Header] are
 * immutable defaults; per-car overrides live solely in `Car.setup.settings` and are never shared
 * across cars or fixtures.
 */
class LogHeaderTransientValueTest {
    private val rpm = Me7LogFileContract.Header.RPM_COLUMN_HEADER
    private val med17Rpm = Med17LogFileContract.Header.RPM_COLUMN_HEADER
    private val fixtures = mutableListOf<TestCarFixture>()

    private fun newFixture(): TestCarFixture = TestCarFixture.unconfined().also { fixtures += it }

    @AfterTest
    fun restore() {
        fixtures.forEach { it.close() }
        fixtures.clear()
    }

    @Test
    fun `default headers export cleanly and saved custom headers stay isolated from enum defaults and sibling fixtures`() {
        val fixtureA = newFixture()
        val openedA = fixtureA.openCar(family = EcuPlatform.ME7)
        val workspaceA = fixtureA.workspace

        val exportedViaWorkspace = workspaceA.exportCurrentProfile("car")
        val exportedViaCatalog = ProfileCatalog.exportCarProfile(openedA.car, "car", emptyList())

        assertEquals("nmot", exportedViaWorkspace.logHeaders.getValue(rpm.name))
        assertEquals("nmot_w", exportedViaWorkspace.med17LogHeaders.getValue(med17Rpm.name))
        assertEquals("nmot", exportedViaCatalog.logHeaders.getValue(rpm.name))
        assertEquals("nmot_w", exportedViaCatalog.med17LogHeaders.getValue(med17Rpm.name))

        // Saved custom headers on fixtureA never mutate enum defaults or bleed into fixtureB.
        workspaceA.setLogHeader(rpm, "rpm_saved")
        workspaceA.setMed17LogHeader(med17Rpm, "med17_rpm_saved")

        val fixtureB = newFixture()
        fixtureB.openCar(family = EcuPlatform.ME7)
        val workspaceB = fixtureB.workspace
        assertEquals("nmot", rpm.header)
        assertEquals("nmot_w", med17Rpm.header)
        assertEquals("nmot", workspaceB.state.value.logHeaders[rpm])
        assertEquals("nmot_w", workspaceB.state.value.med17LogHeaders[med17Rpm])

        val exportedAfterSave = workspaceA.exportCurrentProfile("car-saved")
        assertEquals("rpm_saved", exportedAfterSave.logHeaders.getValue(rpm.name))
        assertEquals("med17_rpm_saved", exportedAfterSave.med17LogHeaders.getValue(med17Rpm.name))
    }

    @Test
    fun `reopening a car restores its persisted headers while leaving defaults untouched`() {
        val fixture = newFixture()
        val opened = fixture.openCar(family = EcuPlatform.ME7)
        val workspace = fixture.workspace
        assertEquals("nmot", workspace.state.value.logHeaders[rpm])

        workspace.setLogHeader(rpm, "nmot_custom")
        workspace.setMed17LogHeader(med17Rpm, "med17_custom")
        assertEquals("nmot", rpm.header)
        assertEquals("nmot_w", med17Rpm.header)

        fixture.controller.closeCar()
        fixture.controller.openCar(opened.car.id)

        assertEquals("nmot_custom", workspace.state.value.logHeaders[rpm])
        assertEquals("med17_custom", workspace.state.value.med17LogHeaders[med17Rpm])
        assertEquals("nmot", rpm.header)
        assertEquals("nmot_w", med17Rpm.header)
    }
}
