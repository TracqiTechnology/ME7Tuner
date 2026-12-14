package data.preferences.platform

import data.model.EcuPlatform
import data.preferences.SharedAxisPreferences
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.prefs.Preferences

/**
 * Persists the user's selected ECU platform across app restarts.
 */
object EcuPlatformPreference {
    private val prefs = Preferences.userNodeForPackage(EcuPlatformPreference::class.java)
    private const val PLATFORM_KEY = "ecu_platform"

    private fun readStored(): EcuPlatform {
        val name = prefs.get(PLATFORM_KEY, EcuPlatform.ME7.name)
        return try {
            EcuPlatform.valueOf(name)
        } catch (_: IllegalArgumentException) {
            EcuPlatform.ME7
        }
    }

    private val _platformFlow = MutableStateFlow(readStored())

    /** Reactive stream of the persisted platform (updated whenever [platform] is set). */
    val platformFlow: StateFlow<EcuPlatform> = _platformFlow.asStateFlow()

    var platform: EcuPlatform
        get() = readStored().also { if (_platformFlow.value != it) _platformFlow.value = it }
        set(value) {
            prefs.put(PLATFORM_KEY, value.name)
            _platformFlow.value = value
            SharedAxisPreferences.clear()
        }
}
