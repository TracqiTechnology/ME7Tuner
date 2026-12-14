package data.adapter

import data.preferences.closedloopfueling.ClosedLoopFuelingLogPreferences
import data.preferences.fueltrim.FuelTrimPreferences
import data.profile.ProfileManager
import domain.model.fueltrim.FuelTrimSettings
import domain.port.CarSettingsRepository
import domain.port.ClosedLoopFilterSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.Closeable

/**
 * Production [CarSettingsRepository] adapter mapping `java.util.prefs`-backed preference
 * singletons ([ClosedLoopFuelingLogPreferences], [FuelTrimPreferences], [ProfileManager])
 * to immutable domain value objects.
 */
class PreferencesCarSettingsRepository : CarSettingsRepository, Closeable {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    override val profileVersion: StateFlow<Int> = ProfileManager.profileVersion

    private val _closedLoopSettings = MutableStateFlow(readClosedLoopPrefs())
    override val closedLoopSettings: StateFlow<ClosedLoopFilterSettings> = _closedLoopSettings.asStateFlow()

    private val _fuelTrimSettings = MutableStateFlow(FuelTrimPreferences.load())
    override val fuelTrimSettings: StateFlow<FuelTrimSettings> = _fuelTrimSettings.asStateFlow()

    init {
        // Refresh cached settings whenever a configuration profile is applied
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            ProfileManager.profileVersion.collect {
                _closedLoopSettings.value = readClosedLoopPrefs()
                _fuelTrimSettings.value = FuelTrimPreferences.load()
            }
        }
    }

    override fun loadClosedLoopSettings(): ClosedLoopFilterSettings =
        readClosedLoopPrefs().also { _closedLoopSettings.value = it }

    override fun saveClosedLoopSettings(settings: ClosedLoopFilterSettings) {
        ClosedLoopFuelingLogPreferences.minThrottleAngle = settings.minThrottleAngle
        ClosedLoopFuelingLogPreferences.minRpm = settings.minRpm
        ClosedLoopFuelingLogPreferences.maxDerivative = settings.maxDerivative
        ClosedLoopFuelingLogPreferences.mlofsKgH = settings.mlofsKgH
        ClosedLoopFuelingLogPreferences.useRobustEstimator = settings.useRobustEstimator
        _closedLoopSettings.value = settings
    }

    override fun loadFuelTrimSettings(): FuelTrimSettings =
        FuelTrimPreferences.load().also { _fuelTrimSettings.value = it }

    override fun saveFuelTrimSettings(settings: FuelTrimSettings) {
        FuelTrimPreferences.save(settings)
        _fuelTrimSettings.value = settings
    }

    override fun close() {
        scope.cancel()
    }

    private fun readClosedLoopPrefs(): ClosedLoopFilterSettings = ClosedLoopFilterSettings(
        minThrottleAngle = ClosedLoopFuelingLogPreferences.minThrottleAngle,
        minRpm = ClosedLoopFuelingLogPreferences.minRpm,
        maxDerivative = ClosedLoopFuelingLogPreferences.maxDerivative,
        mlofsKgH = ClosedLoopFuelingLogPreferences.mlofsKgH,
        useRobustEstimator = ClosedLoopFuelingLogPreferences.useRobustEstimator
    )
}
