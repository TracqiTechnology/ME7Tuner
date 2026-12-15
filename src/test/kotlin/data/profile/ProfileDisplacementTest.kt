package data.profile

import kotlinx.serialization.json.Json
import support.TestCarFixture
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * `primaryFueling.displacement` is the engine's total displacement: the KRKATE screen divides it by
 * `numCylinders` to get Vhzyl ("Hubvolumen eines Zylinders", the term in the FR's KRKATE formula).
 */
class ProfileDisplacementTest {

    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `every bundled profile gives the KRKATE screen the engine's total displacement`() {
        val files = File("core/src/main/resources/profiles").listFiles { f -> f.name.endsWith(".mxtprofile.json") }!!
        assertTrue(files.size >= 10, "bundled profiles found: ${files.map { it.name }}")
        val wrong = files.sortedBy { it.name }.mapNotNull { file ->
            val profile = json.decodeFromString(ConfigurationProfile.serializer(), file.readText())
            val fueling = profile.primaryFueling
            val perCylinder = fueling.displacement / fueling.numCylinders
            if (fueling.displacement == profile.plsol.displacement && perCylinder in 0.1..1.0) null
            else "${file.name}: primaryFueling ${fueling.displacement} dm3 / ${fueling.numCylinders} cylinders = " +
                "$perCylinder dm3 each; the engine is ${profile.plsol.displacement} dm3"
        }
        assertEquals(emptyList(), wrong)
    }

    @Test
    fun `the default displacement is the total of six 0_4496 dm3 cylinders`() {
        val defaultConfig = PrimaryFuelingConfig()
        assertEquals(6, defaultConfig.numCylinders)
        assertEquals(2.6976, defaultConfig.displacement, 1e-9) // 6 x 0.4496

        TestCarFixture.unconfined().use { fixture ->
            fixture.openCar(bin = null)
            val defaults = fixture.settings.loadPrimaryFuelingSettings()
            assertEquals(6, defaults.numCylinders)
            assertEquals(2.6976, defaults.displacement, 1e-9)
        }
    }
}
