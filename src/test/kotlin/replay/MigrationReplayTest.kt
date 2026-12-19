package replay

import androidx.compose.ui.test.ExperimentalTestApi
import data.model.EcuPlatform
import domain.port.CalibrationMapSlot
import org.junit.jupiter.api.Tag
import java.io.File
import java.security.MessageDigest
import java.util.prefs.Preferences
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * First start after the upgrade: the preferences of a user who had the 551M BIN, its XDF and the
 * "Audi B5 S4 2.7T" profile (`src/test/resources/migration/prefs-me7-551m.xml`, a real export; see its
 * README) become the customer "You" with one car. Nothing of the user's is changed.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class MigrationReplayTest : ProjectReplayTest() {

    private val me7Bin = File(PROJECT_ROOT, "example/me7/bin/8D0907551M-0002.bin")
    private val me7Xdf = File(PROJECT_ROOT, "example/me7/xdf/8D0907551M-20190711.xdf")

    private fun sha(f: File): String =
        MessageDigest.getInstance("SHA-256").digest(f.readBytes()).joinToString("") { "%02x".format(it) }

    /**
     * Imports the real v1/v2 XML export into an isolated temp Preferences root node (never touching
     * the host machine's real `data/preferences` nodes), pointing at [folder].
     */
    private fun oldPreferences(folder: File): Preferences {
        val root = isolatedPrefsRoot("me7_mig")
        val segments = root.absolutePath().trim('/').split('/')
        val openWrapper = segments.joinToString("") { """<node name="$it"><map/>""" }
        val closeWrapper = "</node>".repeat(segments.size)
        val raw = javaClass.getResourceAsStream("/migration/prefs-me7-551m.xml")!!
            .use { it.readBytes().toString(Charsets.UTF_8) }
            .replace("@@DIR@@/", folder.absolutePath + File.separator)
        val wrapped = raw
            .replaceFirst(Regex("""<root type="user">\s*<map/>"""), """<root type="user"><map/>$openWrapper""")
            .replaceFirst("</root>", "$closeWrapper</root>")
        Preferences.importPreferences(wrapped.byteInputStream())
        root.flush()
        return root
    }

    private fun userFolder(): File = tempDir("mxt-user-folder").also {
        me7Bin.copyTo(File(it, me7Bin.name))
        me7Xdf.copyTo(File(it, me7Xdf.name))
    }

    @Test
    fun `an upgrade makes customer You with one car from today's files and settings, and changes none of them`() {
        val folder = userFolder()
        val bin = File(folder, me7Bin.name)
        val xdf = File(folder, me7Xdf.name)
        val binSha = sha(bin)
        val xdfSha = sha(xdf)
        val legacyPrefs = oldPreferences(folder)
        assertEquals(
            bin.absolutePath,
            legacyPrefs.node("data.preferences.bin.BinFilePreferences").get("file_path_key", ""),
            "the imported preferences point at the user's BIN"
        )
        assertEquals(
            "KFMIOP",
            legacyPrefs.node("data/preferences").get(CalibrationMapSlot.KFMIOP.storageKey, ""),
            "the export carries the map assignments"
        )

        val root = tempDir("mxt-store")
        val store = restart(root, legacyPrefsRoot = legacyPrefs)

        // customer "You", one car named after the BIN
        val customer = store.customers.value.single()
        assertEquals("You", customer.name)
        val car = store.cars.value.single()
        assertEquals(customer.id, car.customerId)
        assertEquals("8D0907551M-0002", car.name)
        assertEquals(EcuPlatform.ME7, car.family)
        assertEquals(xdf.absolutePath, car.definitions.xdf)
        assertEquals(bin.absolutePath, car.workingBin, "writes go on to the user's BIN")
        assertNull(car.profileName, "no profile is claimed for a migrated car")
        assertNull(car.partNumber)
        assertEquals("KFMIOP", car.setup.maps.values.firstOrNull { it.title == "KFMIOP" }?.title, "the map assignments are in the record")

        // R0 is named after its file, is a read-only copy, and nothing is "on the car"
        val r0 = car.revisions.single()
        assertEquals(0, r0.number)
        assertEquals(bin.name, r0.name)
        assertFalse(car.revisions.any { it.onTheCar }, "the user marks what is on the car")
        assertNull(r0.flashedOn)
        assertContentEquals(bin.readBytes(), store.revisionBin(car.id, 0).readBytes())
        assertFalse(store.revisionBin(car.id, 0).canWrite(), "R0 is read-only")

        // the user's files and the preferences are what they were
        assertEquals(binSha, sha(bin))
        assertEquals(xdfSha, sha(xdf))
        assertEquals(bin.absolutePath, legacyPrefs.node("data.preferences.bin.BinFilePreferences").get("file_path_key", ""))
        assertEquals(xdf.absolutePath, legacyPrefs.node("data.preferences.xdf.XdfFilePreferences").get("file_path_key", ""))
        assertEquals(EcuPlatform.ME7.name, legacyPrefs.node("data/preferences/platform").get("ecu_platform", ""))
        assertEquals("KFMIOP", legacyPrefs.node("data/preferences").get(CalibrationMapSlot.KFMIOP.storageKey, ""))

        // the app opens on the car, in a rail under "You"
        app(FakeFileChooser()) {
            assertEquals(car.id, projectFixture?.openCar?.id, "the migrated car is open at startup")
            assertText("rail-customer-name", "You")
            assertText("revisions-title", "8D0907551M-0002")
            assertText("revision-name-0", bin.name)
            assertFalse(exists("revision-on-car-0"))
        }

        // a second start migrates nothing again
        val again = restart(root, legacyPrefsRoot = legacyPrefs)
        assertEquals(1, again.customers.value.size)
        assertEquals(1, again.cars.value.size)
        assertEquals(car.id, again.cars.value.single().id)
        assertEquals(1, again.cars.value.single().revisions.size)
    }

    @Test
    fun `a first start with no files makes no customer and no car`() {
        val emptyPrefs = isolatedPrefsRoot("me7_empty")
        val store = restart(tempDir("mxt-store"), legacyPrefsRoot = emptyPrefs)
        assertTrue(store.customers.value.isEmpty())
        assertTrue(store.cars.value.isEmpty())
        app(FakeFileChooser()) { assertText("customer-empty", "No customers yet.") }
    }

    @Test
    fun `a migration that cannot copy the BIN leaves nothing half made and is tried again at the next start`() {
        val folder = userFolder()
        val legacyPrefs = oldPreferences(folder)
        val root = tempDir("mxt-store")
        // The store's cars folder is a file, so the copy of the BIN cannot be made
        File(root, "cars").also { root.mkdirs() }.writeText("in the way")

        val store = restart(root, legacyPrefsRoot = legacyPrefs)
        assertTrue(store.cars.value.isEmpty(), "no half-made car")
        assertFalse(store.migratedFromPreferences, "the next start retries")
        assertTrue(store.customers.value.isEmpty(), "no empty customer is left behind")
        assertTrue(projectFixture?.controller?.migrationError?.value != null, "the user is told")

        // the obstacle goes; the next start migrates everything
        File(root, "cars").delete()
        val retried = restart(root, legacyPrefsRoot = legacyPrefs)
        assertEquals(1, retried.cars.value.size)
        assertTrue(retried.migratedFromPreferences)
        assertEquals(listOf("You"), retried.customers.value.map { it.name })
    }

    @Test
    fun `a stored BIN that is gone makes a car with no revisions whose next step is Pick the stock BIN, and importing then locks R0`() {
        val folder = tempDir("mxt-user-folder").also { me7Xdf.copyTo(File(it, me7Xdf.name)) }   // the XDF is there, the BIN is not
        val legacyPrefs = oldPreferences(folder)
        val missing = File(folder, me7Bin.name)
        assertFalse(missing.exists())
        assertEquals(missing.absolutePath, legacyPrefs.node("data.preferences.bin.BinFilePreferences").get("file_path_key", ""))

        val root = tempDir("mxt-store")
        val store = restart(root, legacyPrefsRoot = legacyPrefs)
        val car = store.cars.value.single()
        assertTrue(car.revisions.isEmpty(), "no BIN to copy, so no R0")
        assertEquals(missing.absolutePath, car.workingBin)

        val chooser = FakeFileChooser()
        app(chooser) {
            click("rail-all-cars")
            assertText("car-card-next-${car.id}", "Pick the stock BIN")

            // importing a BIN now makes R0, and R0 is locked
            val picked = File(tempDir("mxt-user-folder"), me7Bin.name).also { me7Bin.copyTo(it) }
            chooser.queueOpen(picked)
            click("rail-car-${car.id}")
            click("revisions-import")
            waitForTag("import-name")
            click("import-confirm")
            waitForTag("revision-row-0")
            val r0 = store.revisionBin(car.id, 0)
            assertContentEquals(me7Bin.readBytes(), r0.readBytes(), "R0 equals the imported BIN")
            assertFalse(r0.canWrite(), "R0 is read-only")
            assertText("revision-detail-0", "${me7Bin.name} \u00b7 locked")
        }
    }
}
