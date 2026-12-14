package data.preferences.openloopfueling

import java.util.prefs.Preferences

object OpenLoopFuelingLogFilterPreferences {
    private val prefs = Preferences.userNodeForPackage(OpenLoopFuelingLogFilterPreferences::class.java)

    var minThrottleAngle: Double
        get() = prefs.get("min_throttle_angle_preference", "80").toDouble()
        set(value) = prefs.put("min_throttle_angle_preference", value.toString())

    var minRpm: Double
        get() = prefs.get("min_rpm_preference", "2000").toDouble()
        set(value) = prefs.put("min_rpm_preference", value.toString())

    var minMe7Points: Int
        get() = prefs.get("min_me7_points_preference", "75").toInt()
        set(value) = prefs.put("min_me7_points_preference", value.toString())

    var minAfrPoints: Int
        get() = prefs.get("min_afr_points_preference", "150").toInt()
        set(value) = prefs.put("min_afr_points_preference", value.toString())

    var maxAfr: Double
        get() = prefs.get("max_afr_preference", "16").toDouble()
        set(value) = prefs.put("max_afr_preference", value.toString())

    var fuelInjectorSize: Double
        get() = prefs.get("open_loop_fuel_injector_size_preference", "349").toDouble()
        set(value) = prefs.put("open_loop_fuel_injector_size_preference", value.toString())

    var gasolineGramsPerCubicCentimeter: Double
        get() = prefs.get("fuel_density_open_loop_preference", "0.7").toDouble()
        set(value) = prefs.put("fuel_density_open_loop_preference", value.toString())

    var numFuelInjectors: Double
        get() = prefs.get("num_fuel_injectors_open_loop_preference", "6").toDouble()
        set(value) = prefs.put("num_fuel_injectors_open_loop_preference", value.toString())

    /** Stoichiometric AFR for fuel being logged (14.7 gasoline, ~9.765 E85). */
    var stoichAfr: Double
        get() = prefs.get("open_loop_stoich_afr_preference", "14.7").toDoubleOrNull() ?: 14.7
        set(value) = prefs.put("open_loop_stoich_afr_preference", value.toString())

    /** Exhaust gas transport delay (ms) between ECU sample and wideband sensor reading. */
    var transportLagMs: Double
        get() = prefs.get("open_loop_transport_lag_ms_preference", "0.0").toDoubleOrNull() ?: 0.0
        set(value) = prefs.put("open_loop_transport_lag_ms_preference", value.toString())

    /** Bosch HFM5 MLOFS offset (kg/h) when XDF does not already subtract 200 kg/h. */
    var mlofsKgH: Double
        get() = prefs.get("open_loop_mlofs_kgh_preference", "0.0").toDoubleOrNull() ?: 0.0
        set(value) = prefs.put("open_loop_mlofs_kgh_preference", value.toString())

    /** Wideband ME7.5 mode: allow WOT pulls with B_lr=1 using embedded lamsoni_w directly. */
    var widebandMe75Mode: Boolean
        get() = prefs.getBoolean("open_loop_wideband_me75_preference", false)
        set(value) = prefs.putBoolean("open_loop_wideband_me75_preference", value)

    /** Clean nearest-bin binning + median estimator (prevents double-binning and NaN endpoint poisoning). */
    var cleanBinning: Boolean
        get() = prefs.getBoolean("open_loop_clean_binning_preference", false)
        set(value) = prefs.putBoolean("open_loop_clean_binning_preference", value)

    /** Injector dead time TVUB (ms) subtracted from ti_b1 when estimating fuel-based airflow. */
    var tvubDeadTimeMs: Double
        get() = prefs.get("open_loop_tvub_dead_time_ms_preference", "0.0").toDoubleOrNull() ?: 0.0
        set(value) = prefs.put("open_loop_tvub_dead_time_ms_preference", value.toString())
}
