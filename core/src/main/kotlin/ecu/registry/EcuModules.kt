package ecu.registry

import data.model.EcuPlatform
import data.preferences.platform.EcuPlatformPreference
import data.project.CurrentProject
import ecu.api.EcuModule
import java.util.ServiceLoader

/**
 * Central plug-in registry mapping each [EcuPlatform] to its single authoritative [EcuModule].
 *
 * Modules are discovered at runtime via [ServiceLoader] (`META-INF/services/ecu.api.EcuModule`)
 * from the physically isolated `:ecu-me7`, `:ecu-med17`, `:ecu-med9`, and `:ecu-motronic`
 * subprojects, so `:core` has zero compile-time dependency on any concrete ECU implementation.
 */
object EcuModules {

    private val canonicalOrder: List<EcuPlatform> = listOf(
        EcuPlatform.ME7,
        EcuPlatform.MED17,
        EcuPlatform.MED9,
        EcuPlatform.MOTRONIC
    )

    private val byPlatform: Map<EcuPlatform, EcuModule> by lazy { discoverModules() }

    /** Canonical display order for ECU families across the UI. */
    val all: List<EcuModule> by lazy {
        val loaded = byPlatform
        val ordered = canonicalOrder.mapNotNull { loaded[it] }
        val extras = loaded.entries
            .filter { (platform, _) -> platform !in canonicalOrder }
            .sortedBy { it.key.ordinal }
            .map { it.value }
        ordered + extras
    }

    /** Look up the registered [EcuModule] for [platform]. */
    fun forPlatform(platform: EcuPlatform): EcuModule =
        byPlatform[platform] ?: error(
            "No EcuModule registered for platform $platform. " +
                "Registered platforms: ${byPlatform.keys}. " +
                "Ensure the corresponding :ecu-* module is on the runtime classpath with " +
                "META-INF/services/ecu.api.EcuModule."
        )

    /** Resolve the currently active car's (or preference's) [EcuModule]. */
    fun active(): EcuModule = forPlatform(CurrentProject.ecuFamily.value ?: EcuPlatformPreference.platform)

    private fun discoverModules(): Map<EcuPlatform, EcuModule> {
        val primaryLoader = EcuModule::class.java.classLoader
        val discovered = ServiceLoader.load(EcuModule::class.java, primaryLoader).toList()
            .ifEmpty {
                val contextLoader = Thread.currentThread().contextClassLoader
                if (contextLoader != null && contextLoader !== primaryLoader) {
                    ServiceLoader.load(EcuModule::class.java, contextLoader).toList()
                } else {
                    emptyList()
                }
            }

        check(discovered.isNotEmpty()) {
            "No EcuModule providers discovered via ServiceLoader(META-INF/services/ecu.api.EcuModule). " +
                "Ensure :ecu-me7, :ecu-med17, :ecu-med9, and :ecu-motronic are on the runtime classpath."
        }

        val map = LinkedHashMap<EcuPlatform, EcuModule>()
        for (module in discovered) {
            val existing = map[module.platform]
            if (existing != null) {
                check(existing::class.java == module::class.java) {
                    "Conflicting EcuModule providers for ${module.platform}: " +
                        "${existing::class.java.name} vs ${module::class.java.name}"
                }
            } else {
                map[module.platform] = module
            }
        }
        return map
    }
}
