package domain.port

import domain.model.fueltrim.FuelTrimSettings
import kotlinx.coroutines.flow.StateFlow

/**
 * Immutable domain value object for Closed-Loop MLHFM filter parameters, decoupled from
 * `java.util.prefs.Preferences`.
 */
data class ClosedLoopFilterSettings(
    val minThrottleAngle: Double = 0.0,
    val minRpm: Double = 0.0,
    val maxDerivative: Double = 50.0,
    val mlofsKgH: Double = 0.0,
    val useRobustEstimator: Boolean = false
)

/**
 * Domain port for per-car calibration settings and active profile updates.
 */
interface CarSettingsRepository {
    val profileVersion: StateFlow<Int>
    val closedLoopSettings: StateFlow<ClosedLoopFilterSettings>
    val fuelTrimSettings: StateFlow<FuelTrimSettings>

    fun loadClosedLoopSettings(): ClosedLoopFilterSettings
    fun saveClosedLoopSettings(settings: ClosedLoopFilterSettings)

    fun loadFuelTrimSettings(): FuelTrimSettings
    fun saveFuelTrimSettings(settings: FuelTrimSettings)
}
