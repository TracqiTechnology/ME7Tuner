package domain.port

import domain.math.map.Map3d
import kotlinx.coroutines.flow.Flow

/**
 * Pure domain representation of a cross-screen shared workspace value (e.g. a calculated
 * KFMIOP map offered to KFMIRL without an intervening BIN write/reload).
 *
 * Mapped at the data adapter boundary from legacy `SharedAxisPreferences` / `WorkspaceResult`
 * so domain and presentation layers remain decoupled from persistence internals.
 */
sealed interface SharedWorkspaceValue<out T> {
    data class Available<T>(val value: T) : SharedWorkspaceValue<T>
    data class Dropped(val reason: String) : SharedWorkspaceValue<Nothing>
    data object Empty : SharedWorkspaceValue<Nothing>
}

/**
 * Domain port for cross-screen axis and calculated-map synchronization
 * (`KFMIOP` ↔ `KFMIRL`, `KFMIOP` → `KFZW`/`KFZWOP`).
 */
interface SharedAxisWorkspace {
    val kfmiopEditedYAxis: Flow<Array<Double>?>
    val kfmirlEditedYAxis: Flow<Array<Double>?>
    val kfmiopEditedXAxis: Flow<Array<Double>?>
    val kfmiopCalculatedMap: Flow<SharedWorkspaceValue<Map3d>>

    fun setKfmiopEditedYAxis(axis: Array<Double>?)
    fun setKfmirlEditedYAxis(axis: Array<Double>?)
    fun setKfmiopEditedXAxis(axis: Array<Double>?)
    fun setKfmiopCalculatedMap(map: Map3d?)
}
