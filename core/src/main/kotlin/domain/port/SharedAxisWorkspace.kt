package domain.port

import domain.math.map.Map3d
import kotlinx.coroutines.flow.Flow

/**
 * Pure domain representation of a cross-screen shared workspace value (e.g. a calculated
 * KFMIOP map offered to KFMIRL without an intervening BIN write/reload).
 */
sealed interface SharedWorkspaceValue<out T> {
    data class Available<T>(val value: T) : SharedWorkspaceValue<T>
    data class Dropped(val reason: String) : SharedWorkspaceValue<Nothing>
    data object Empty : SharedWorkspaceValue<Nothing>
}

/**
 * Car-scoped domain port for cross-screen axis, calculated-map, and LDRPID -> Optimizer
 * transfer synchronization (`KFMIOP` <-> `KFMIRL`, `KFMIOP` -> `KFZW`/`KFZWOP`,
 * `LDRPID` -> `Optimizer`).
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

    /** Stage calculated LDRPID KFLDRL / KFLDIMX maps for one-shot import in the Optimizer. */
    fun exportLdrpidKfldrl(map: Map3d) {}
    fun exportLdrpidKfldimx(map: Map3d) {}
    fun importLdrpidKfldrl(): Map3d? = null
    fun peekLdrpidKfldrl(): Map3d? = null
    fun importLdrpidKfldimx(): Map3d? = null
    fun peekLdrpidKfldimx(): Map3d? = null
    fun clearLdrpidTransfer() {}
}
