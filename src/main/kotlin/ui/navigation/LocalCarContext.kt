package ui.navigation

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import data.preferences.platform.EcuPlatformPreference
import data.project.CarContext
import data.project.CurrentProject
import ecu.api.EcuModule

/**
 * Scoped [CarContext] provided by [MxTApp] for the currently open car.
 *
 * When a screen is composed standalone (e.g., in an isolated Compose UI unit test without
 * [MxTApp]), [currentCarContext] falls back reactively to [CurrentProject.car] and
 * [EcuPlatformPreference].
 */
val LocalCarContext = compositionLocalOf<CarContext?> { null }

/** Returns the active car-scoped [CarContext], preferring [LocalCarContext] over global fallbacks. */
@Composable
fun currentCarContext(): CarContext {
    LocalCarContext.current?.let { return it }
    val car by CurrentProject.car.collectAsState()
    // Outside MxTApp (standalone Compose screen tests), honor EcuPlatformPreference.platform
    // directly while still subscribing to platformFlow for recomposition.
    EcuPlatformPreference.platformFlow.collectAsState().value
    val prefPlatform = EcuPlatformPreference.platform
    return remember(car, prefPlatform) { CarContext.forPlatform(prefPlatform, car) }
}

/** Convenience accessor for the active car's [EcuModule]. */
@Composable
fun currentEcuModule(): EcuModule = currentCarContext().module
