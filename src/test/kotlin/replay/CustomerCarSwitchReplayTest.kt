package replay

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.onNodeWithTag
import data.project.Car
import domain.port.CalibrationMapSlot
import org.junit.jupiter.api.Tag
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * Two customers with a car each: switching customer and car through the screens moves every file and
 * assignment with the car, and a long name stays inside the window at both sizes the app is used at.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class CustomerCarSwitchReplayTest : ProjectReplayTest() {

    private val binA = File(PROJECT_ROOT, "example/me7/bin/8D0907551M-0002.bin")
    private val xdfA = File(PROJECT_ROOT, "example/me7/xdf/8D0907551M-20190711.xdf")
    private val binB = File(PROJECT_ROOT, "example/me7/bin/8D0907551M-0002 (16Bit KFZW).bin")
    private val xdfB = File(PROJECT_ROOT, "example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf")

    private fun title(): String? =
        projectFixture!!.openCar?.setup?.maps?.get(CalibrationMapSlot.KFMIOP.storageKey)?.title

    private fun folder(vararg files: File): File = tempDir("mxt-user-folder").also { dir ->
        files.forEach { it.copyTo(File(dir, it.name)) }
    }

    @Test
    fun `switching customer and car moves the files and the assignments with the car, nothing leaks`() {
        val a = folder(binA, xdfA)
        val b = folder(binB, xdfB)
        firstStart()
        val chooser = FakeFileChooser()
        lateinit var carA: Car
        lateinit var carB: Car
        app(chooser) {
            addCustomer("Customer B")
            carA = createCar(chooser, File(a, binA.name), "Test car 551M")
            // Setup applies the car's profile: KFMIOP is assigned on this car only
            openSection("Setup")
            waitUntil(timeoutMillis = WAIT_MS) { title() == "KFMIOP" }
            assertEquals(File(a, xdfA.name).absolutePath, projectFixture!!.workspace.state.value.xdfFile.absolutePath)

            // Another customer, another car
            click("rail-customer")
            addCustomer("Customer C")
            carB = createCar(chooser, File(b, binB.name), "Test car 551M 16 bit")
            assertNotEquals(carA.id, carB.id)
            assertEquals(File(b, binB.name).absolutePath, projectFixture!!.workspace.state.value.binFile.absolutePath, "the BIN is the new car's")
            assertEquals(File(b, xdfB.name).absolutePath, projectFixture!!.workspace.state.value.xdfFile.absolutePath, "the XDF is the new car's")
            assertTrue(title().isNullOrEmpty(), "car A's KFMIOP assignment did not follow the user to car B: '${title()}'")
            assertText("rail-customer-name", "Customer C")
            assertTrue(!exists("rail-car-${carA.id}"), "Customer B's car is not in Customer C's rail")

            // Back to Customer B's car through Choose customer and the customer's home
            click("rail-customer")
            val customerB = projectFixture!!.store.customers.value.first { it.name == "Customer B" }
            click("customer-row-${customerB.id}")
            waitForTag("customer-home-title")
            assertText("customer-home-title", "Customer B")
            click("car-card-${carA.id}")
            waitForTag("revisions-title")
            assertText("revisions-title", "Test car 551M")
            assertEquals(File(a, binA.name).absolutePath, projectFixture!!.workspace.state.value.binFile.absolutePath)
            assertEquals(File(a, xdfA.name).absolutePath, projectFixture!!.workspace.state.value.xdfFile.absolutePath)
            assertEquals("KFMIOP", title(), "car A's assignment is back")
            assertEquals(carA.id, projectFixture!!.openCar?.id)

            // The other car again, from the rail of its customer
            click("rail-customer")
            val customerC = projectFixture!!.store.customers.value.first { it.name == "Customer C" }
            click("customer-row-${customerC.id}")
            click("car-card-${carB.id}")
            waitForTag("revisions-title")
            assertEquals(File(b, xdfB.name).absolutePath, projectFixture!!.workspace.state.value.xdfFile.absolutePath)
            assertTrue(title().isNullOrEmpty(), "still nothing assigned on car B: '${title()}'")
        }
    }

    @Test
    fun `a VIN entered in Setup is found by the search on Choose customer`() {
        val a = folder(binA, xdfA)
        val b = folder(binB, xdfB)
        firstStart()
        val chooser = FakeFileChooser()
        lateinit var carA: Car
        app(chooser) {
            addCustomer("Customer B")
            carA = createCar(chooser, File(a, binA.name), "Test car 551M")
            openSection("Setup")
            typeInto("setup-vin", " wvwzzz1jzxw000001 ")
            assertEquals("WVWZZZ1JZXW000001", projectFixture!!.store.cars.value.single().vin, "recorded trimmed and upper-case")

            click("rail-customer")
            addCustomer("Customer C")
            createCar(chooser, File(b, binB.name), "Test car 551M 16 bit")

            click("rail-customer")
            val customerB = projectFixture!!.store.customers.value.first { it.name == "Customer B" }
            val customerC = projectFixture!!.store.customers.value.first { it.name == "Customer C" }
            assertTrue(exists("customer-row-${customerB.id}") && exists("customer-row-${customerC.id}"), "both listed with no search")

            typeInto("customer-search", "zzz1jzxw000001")   // part of the VIN, in the case the user types it
            assertTrue(exists("customer-row-${customerB.id}"), "the customer of the car with that VIN is found")
            assertTrue(!exists("customer-row-${customerC.id}"), "the other customer is not")

            typeInto("customer-search", "WVWZZZ1JZXW999999")
            assertTrue(!exists("customer-row-${customerB.id}"), "a VIN that is nobody's finds nobody")
        }
    }

    private val longCustomer = "Customer with a very long name that goes on and on past any reasonable width of a rail"
    private val longCar = "Test car with a very long name that also goes on and on past any reasonable width of a card"

    private fun SkikoComposeUiTest.assertInside(tag: String, window: Size) {
        val node = onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode()
        val r = node.boundsInRoot
        assertTrue(r.left >= 0f && r.right <= window.width + 0.5f, "$tag spans ${r.left}..${r.right} in a window ${window.width} wide")
    }

    /** A long name is cut with an ellipsis on one line, not wrapped over the controls below it. */
    private fun SkikoComposeUiTest.assertOneLine(tag: String) {
        val node = onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode()
        val results = mutableListOf<TextLayoutResult>()
        val read = node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action ?: error("$tag has no text layout")
        read(results)
        assertEquals(1, results.single().lineCount, "$tag wraps")
        assertTrue(results.single().hasVisualOverflow, "$tag is cut short, so the test really used a name too long to fit")
    }

    private fun longTextAt(window: Size) {
        val dir = folder(binA, xdfA)
        val store = firstStart()
        val customer = store.addCustomer(longCustomer)
        val car = store.createCar(
            customer.id, longCar, data.model.EcuPlatform.ME7, File(dir, binA.name),
            data.project.CarDefinitions(xdf = File(dir, xdfA.name).absolutePath), null, null,
        )
        projectFixture!!.controller.openCustomer(customer.id)
        projectFixture!!.controller.openCar(car.id)
        app(FakeFileChooser(), window) {
            waitForTag("revisions-title")
            val railRight = onNodeWithTag("project-rail").fetchSemanticsNode().boundsInRoot.right
            assertOneLine("rail-customer-name")
            for (tag in listOf("rail-customer-name", "rail-car-${car.id}")) {
                assertInside(tag, window)
                assertTrue(onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.right <= railRight + 0.5f, "$tag stays inside the rail")
            }
            assertInside("revisions-title", window)
            assertTrue(onNodeWithTag("revisions-title", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.left >= railRight - 0.5f, "the title starts right of the rail")
            assertInside("revisions-sub", window)

            click("rail-customer")
            assertInside("customer-name-${customer.id}", window)
            assertOneLine("customer-name-${customer.id}")
            click("customer-row-${customer.id}")
            waitForTag("customer-home-title")
            assertInside("customer-home-title", window)
            assertInside("car-card-name-${car.id}", window)
            assertOneLine("car-card-name-${car.id}")
            assertInside("car-card-meta-${car.id}", window)
            assertInside("car-card-${car.id}", window)
        }
    }

    @Test
    fun `long customer and car names stay inside a 1280 by 800 window`() = longTextAt(Size(1280f, 800f))

    @Test
    fun `long customer and car names stay inside a 1920 by 1080 window`() = longTextAt(Size(1920f, 1080f))

    @Test
    fun `clicking the open car in the rail keeps the numeric settings edited since it was opened`() {
        val a = folder(binA, xdfA)
        firstStart()
        val chooser = FakeFileChooser()
        app(chooser) {
            addCustomer("Customer B")
            val car = createCar(chooser, File(a, binA.name), "Test car 551M")
            // a calibration screen edits a numeric setting: it has no flow, so only a capture records it
            val before = projectFixture!!.settings.loadPlsolSettings()
            val edited = before.rpm + 250
            projectFixture!!.settings.savePlsolSettings(before.copy(rpm = edited))

            click("rail-car-${car.id}")   // the rail opens the car that is already open

            assertEquals(edited, projectFixture!!.settings.loadPlsolSettings().rpm, "the edit is still in the settings")
            assertEquals(edited, projectFixture!!.openCar!!.setup.settings?.plsol?.rpm, "and in the car record")
        }
    }
}
