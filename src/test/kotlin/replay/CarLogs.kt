package replay

import data.logs.ImportResult
import data.model.EcuPlatform
import data.project.Car
import support.TestCarFixture
import java.io.File
import java.nio.file.Files

/**
 * Imports [logs] into the active [TestCarFixture]'s car (or creates a stand-in car of [family]
 * when no fixture is active yet) on its default revision ("N logs from R0").
 */
object CarLogs {
    fun open(logs: List<File>, family: EcuPlatform? = null, fixture: TestCarFixture? = null): Car {
        val active = fixture ?: ReplayHarness.activeFixture
        if (active != null) {
            val open = active.openCar
            if (open != null && (family == null || open.family == family)) {
                return importInto(active, open, logs)
            }
        }
        val created = TestCarFixture()
        val bin = Files.createTempFile("mxt-car-logs", ".bin").toFile().also {
            it.writeBytes(ByteArray(16))
            it.deleteOnExit()
        }
        val opened = created.openCar(
            family = family ?: EcuPlatform.ME7,
            bin = bin,
            openDraft = false,
            awaitParse = false,
        )
        ReplayHarness.setActiveFixture(created)
        return importInto(created, opened.car, logs)
    }

    private fun importInto(fixture: TestCarFixture, open: Car, logs: List<File>): Car {
        val revision = fixture.logLibrary.defaultRevision(open)?.number ?: error("The car has no revision")
        fixture.logLibrary.import(open, revision, logs).forEach {
            check(it is ImportResult.Imported) { "The car did not take a log the test gives its tools: $it" }
        }
        return open
    }
}
