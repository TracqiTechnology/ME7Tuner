package data.preferences.closedloopfueling

import java.util.prefs.Preferences

object ClosedLoopFuelingLogPreferences {
    private val prefs = Preferences.userNodeForPackage(ClosedLoopFuelingLogPreferences::class.java)

    var minThrottleAngle: Double
        get() = prefs.get("min_throttle_angle_preference", "0").toDouble()
        set(value) = prefs.put("min_throttle_angle_preference", value.toString())

    var minRpm: Double
        get() = prefs.get("min_rpm_preference", "0").toDouble()
        set(value) = prefs.put("min_rpm_preference", value.toString())

    var maxDerivative: Double
        get() = prefs.get("max_derivative_preference", "50").toDouble()
        set(value) = prefs.put("max_derivative_preference", value.toString())

    var lastDirectory: String
        get() = prefs.get("last_directory_preference", "")
        set(value) = prefs.put("last_directory_preference", value)

    /** Bosch HFM5 MLOFS offset (kg/h). Leave 0.0 when the XDF formula already subtracts -200; set 200.0 for raw 0.1*X XDFs. */
    var mlofsKgH: Double
        get() = prefs.get("mlofs_kgh_preference", "0.0").toDoubleOrNull() ?: 0.0
        set(value) = prefs.put("mlofs_kgh_preference", value.toString())

    /** Use robust median estimator + linear sparse-gap fill (without voltage-ratio distortion). */
    var useRobustEstimator: Boolean
        get() = prefs.getBoolean("use_robust_estimator_preference", false)
        set(value) = prefs.putBoolean("use_robust_estimator_preference", value)
}
