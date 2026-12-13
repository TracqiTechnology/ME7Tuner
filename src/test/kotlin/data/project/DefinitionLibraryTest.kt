package data.project

import data.logs.ProjectAccess
import data.model.EcuPlatform
import data.preferences.bin.BinFilePreferences
import data.preferences.kfzw.KfzwPreferences
import data.preferences.xdf.XdfFilePreferences
import data.project.draft.DraftCar
import data.project.draft.Drafts
import support.GlobalTestStateSnapshot
import java.io.File
import java.nio.file.Files
import java.time.LocalDate
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class DefinitionLibraryTest {
    private lateinit var snapshot: GlobalTestStateSnapshot
    private lateinit var root: File
    private lateinit var srcDir: File
    private lateinit var xdfA: File
    private lateinit var xdfB: File
    private lateinit var bin0: File
    private lateinit var bin1: File
    private lateinit var bin2: File

    @BeforeTest
    fun setUp() {
        snapshot = GlobalTestStateSnapshot.capture()
        root = Files.createTempDirectory("mxt_deflib_store_").toFile()
        srcDir = Files.createTempDirectory("mxt_deflib_src_").toFile()
        xdfA = File(srcDir, "551M-5120-8bit.xdf").also { it.writeText("<XDFFORMAT/>") }
        xdfB = File(srcDir, "551M-16bit-kfzw.xdf").also { it.writeText("<XDFFORMAT/>") }
        bin0 = File(srcDir, "stock.bin").also { it.writeBytes(ByteArray(64) { 0 }) }
        bin1 = File(srcDir, "rev1.bin").also { it.writeBytes(ByteArray(64) { 1 }) }
        bin2 = File(srcDir, "rev2.bin").also { it.writeBytes(ByteArray(64) { 2 }) }
    }

    @AfterTest
    fun tearDown() {
        CurrentProject.resetForTesting()
        Drafts.unbind()
        root.walkBottomUp().forEach { it.setWritable(true); it.delete() }
        srcDir.deleteRecursively()
        snapshot.restore()
    }

    @Test
    fun `addDefinition deduplicates paths and revisions reference library entries without copying`() {
        val store = ProjectStore(root)
        val customer = store.addCustomer("Kaleb")
        val car = store.createCar(
            customerId = customer.id,
            name = "2000 Audi S4",
            family = EcuPlatform.ME7,
            stockBin = bin0,
            definitions = CarDefinitions(xdf = xdfA.absolutePath),
            profileName = null,
            partNumber = "8D0907551M",
        )
        assertEquals(1, car.definitionLibrary.size)
        val defA = car.definitionLibrary.single()
        assertEquals(defA.id, car.revisions.single().definitionId)

        // Adding the same XDF path again returns the existing entry (no duplication)
        val dup = store.addDefinition(car.id, CarDefinitions(xdf = xdfA.absolutePath))
        assertEquals(defA.id, dup.id)
        assertEquals(1, store.cars.value.single().definitionLibrary.size)

        // Adding a second XDF registers it once
        val defB = store.addDefinition(
            car.id,
            CarDefinitions(xdf = xdfB.absolutePath),
            maps = mapOf(KfzwPreferences.id to MapAssignment("KFZW (16-bit load)", "Ignition angle map", "grad KW")),
        )
        assertNotEquals(defA.id, defB.id)
        assertEquals(2, store.cars.value.single().definitionLibrary.size)

        // R1 inherits R0's definition (defA); R2 explicitly selects defB
        val r1 = store.importRevision(car.id, bin1, "v0.2.2", LocalDate.of(2017, 11, 11), onTheCar = false)
        val r2 = store.importRevision(car.id, bin2, "v1.9.6", LocalDate.of(2019, 6, 22), onTheCar = true, definitionId = defB.id)
        assertEquals(defA.id, r1.definitionId)
        assertEquals(defB.id, r2.definitionId)

        // Persists across store reload
        val reloaded = ProjectStore(root).cars.value.single()
        assertEquals(2, reloaded.definitionLibrary.size)
        assertEquals(defA.id, reloaded.definitionFor(0)?.id)
        assertEquals(defA.id, reloaded.definitionFor(1)?.id)
        assertEquals(defB.id, reloaded.definitionFor(2)?.id)
    }

    @Test
    fun `openRevision and markRevisionOnTheCar switch binary, definition, map assignments, and default logs together`() {
        val store = ProjectStore(root)
        CurrentProject.useStore(store)
        Drafts.unbind()

        val customer = store.addCustomer("Kaleb")
        val setupA = CarSetup(
            maps = mapOf(KfzwPreferences.id to MapAssignment("KFZW", "8-bit ignition", "grad KW"))
        )
        val car = store.createCar(
            customerId = customer.id,
            name = "2000 Audi S4",
            family = EcuPlatform.ME7,
            stockBin = bin0,
            definitions = CarDefinitions(xdf = xdfA.absolutePath),
            profileName = null,
            partNumber = "8D0907551M",
            setup = setupA,
        )
        val defB = store.addDefinition(
            car.id,
            CarDefinitions(xdf = xdfB.absolutePath),
            maps = mapOf(KfzwPreferences.id to MapAssignment("KFZW (16-bit load)", "16-bit ignition", "grad KW")),
        )
        store.importRevision(car.id, bin1, "v1.9.6", LocalDate.of(2019, 6, 22), onTheCar = false, definitionId = defB.id)
        CurrentProject.openCar(car.id)

        // Marking R1 on the car (with no draft open) activates R1's binary + defB + R1 default logs
        CurrentProject.markRevisionOnTheCar(1)
        val afterMark = assertNotNull(CurrentProject.car.value)
        assertEquals(1, afterMark.activeRevision)
        assertEquals(1, ProjectAccess.onTheCar(afterMark)?.number)
        assertEquals(1, ProjectAccess.defaultRevision(afterMark)?.number)
        assertEquals(store.revisionBin(car.id, 1).canonicalFile, BinFilePreferences.getStoredFile().canonicalFile)
        assertEquals(xdfB.canonicalFile, XdfFilePreferences.getStoredFile().canonicalFile)
        assertEquals("KFZW (16-bit load)", KfzwPreferences.snapshotState().title)

        // Opening R0 switches binary + definition + map assignments + default logs to R0 without unmarking R1 as on the car
        CurrentProject.openRevision(0)
        val afterOpen = assertNotNull(CurrentProject.car.value)
        assertEquals(0, afterOpen.activeRevision)
        assertEquals(1, ProjectAccess.onTheCar(afterOpen)?.number, "R1 stays marked on the car for Logger")
        assertEquals(0, ProjectAccess.defaultRevision(afterOpen)?.number, "Tools read active R0's logs")
        assertEquals(store.revisionBin(car.id, 0).canonicalFile, BinFilePreferences.getStoredFile().canonicalFile)
        assertEquals(xdfA.canonicalFile, XdfFilePreferences.getStoredFile().canonicalFile)
        assertEquals("KFZW", KfzwPreferences.snapshotState().title)

        // Creating a draft while R0 is open branches from R0 (the active revision), and switching the draft's
        // definition to defB does not mutate R0's recorded definition
        val draftCar = DraftCar(car.id, store.carDir(car.id))
        val draft = Drafts.create(draftCar)
        assertEquals(0, draft.parent)
        assertEquals(2, draft.number)
        CurrentProject.selectActiveDefinition(defB.id)
        val finished = Drafts.finish(draftCar, "Migrated to 16-bit")
        assertEquals(2, finished.number)
        val finalCar = assertNotNull(CurrentProject.car.value)
        assertEquals(car.definitionLibrary.first().id, finalCar.revisions.first { it.number == 0 }.definitionId, "R0 keeps its original XDF")
        assertEquals(defB.id, finalCar.revisions.first { it.number == 2 }.definitionId, "Finished R2 records the draft's XDF")
        assertTrue(finalCar.activeRevision == 2)
    }
}
