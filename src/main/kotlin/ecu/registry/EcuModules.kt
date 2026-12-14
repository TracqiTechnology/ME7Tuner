package ecu.registry

import data.model.EcuPlatform
import data.preferences.platform.EcuPlatformPreference
import data.project.CurrentProject
import ecu.api.EcuModule
import ecu.me7.Me7Module
import ecu.med17.Med17Module
import ecu.med9.Med9Module
import ecu.motronic.MotronicModule

/**
 * Central plug-in registry mapping each [EcuPlatform] to its single authoritative [EcuModule].
 *
 * Shared shell code (`ui/`, `domain/`, `cli/`, `agent/`) looks up capabilities, physics,
 * map write-target policies, log adapters, optimizer pipelines, and simulator adapters here
 * instead of scattering `if (platform == EcuPlatform.MED17)` conditionals.
 */
object EcuModules {

    private val byPlatform: Map<EcuPlatform, EcuModule> = mapOf(
        EcuPlatform.ME7 to Me7Module,
        EcuPlatform.MED17 to Med17Module,
        EcuPlatform.MED9 to Med9Module,
        EcuPlatform.MOTRONIC to MotronicModule
    )

    /** Canonical display order for ECU families across the UI. */
    val all: List<EcuModule> = listOf(Me7Module, Med17Module, Med9Module, MotronicModule)

    /** Look up the registered [EcuModule] for [platform]. */
    fun forPlatform(platform: EcuPlatform): EcuModule =
        byPlatform[platform] ?: error("No EcuModule registered for platform $platform")

    /** Resolve the currently active car's (or preference's) [EcuModule]. */
    fun active(): EcuModule = forPlatform(CurrentProject.ecuFamily.value ?: EcuPlatformPreference.platform)
}
