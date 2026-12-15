package data.adapter

import data.preferences.SharedAxisPreferences
import data.preferences.WorkspaceResult
import domain.math.map.Map3d
import domain.model.ldrpid.LdrpidOptimizerBridge
import domain.port.SharedAxisWorkspace
import domain.port.SharedWorkspaceValue
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * Production [SharedAxisWorkspace] adapter mapping [SharedAxisPreferences] / [WorkspaceResult]
 * into pure domain [SharedWorkspaceValue]s so presentation ViewModels stay decoupled from
 * `data.preferences.*`.
 */
class LegacySharedAxisWorkspace : SharedAxisWorkspace {

    override val kfmiopEditedYAxis: Flow<Array<Double>?> = SharedAxisPreferences.kfmiopEditedYAxis

    override val kfmirlEditedYAxis: Flow<Array<Double>?> = SharedAxisPreferences.kfmirlEditedYAxis

    override val kfmiopEditedXAxis: Flow<Array<Double>?> = SharedAxisPreferences.kfmiopEditedXAxis

    override val kfmiopCalculatedMap: Flow<SharedWorkspaceValue<Map3d>> =
        SharedAxisPreferences.kfmiopCalculatedMap.map { result ->
            when (result) {
                is WorkspaceResult.Available -> SharedWorkspaceValue.Available(result.value)
                is WorkspaceResult.Dropped -> SharedWorkspaceValue.Dropped(result.reason)
                WorkspaceResult.Empty -> SharedWorkspaceValue.Empty
            }
        }

    override fun setKfmiopEditedYAxis(axis: Array<Double>?) =
        SharedAxisPreferences.setKfmiopEditedYAxis(axis)

    override fun setKfmirlEditedYAxis(axis: Array<Double>?) =
        SharedAxisPreferences.setKfmirlEditedYAxis(axis)

    override fun setKfmiopEditedXAxis(axis: Array<Double>?) =
        SharedAxisPreferences.setKfmiopEditedXAxis(axis)

    override fun setKfmiopCalculatedMap(map: Map3d?) =
        SharedAxisPreferences.setKfmiopCalculatedMap(map)

    override fun exportLdrpidKfldrl(map: Map3d) = LdrpidOptimizerBridge.exportKfldrl(map)
    override fun exportLdrpidKfldimx(map: Map3d) = LdrpidOptimizerBridge.exportKfldimx(map)
    override fun importLdrpidKfldrl(): Map3d? = LdrpidOptimizerBridge.importKfldrl()
    override fun peekLdrpidKfldrl(): Map3d? = LdrpidOptimizerBridge.importKfldrl()
    override fun importLdrpidKfldimx(): Map3d? = LdrpidOptimizerBridge.importKfldimx()
    override fun peekLdrpidKfldimx(): Map3d? = LdrpidOptimizerBridge.importKfldimx()
    override fun clearLdrpidTransfer() = LdrpidOptimizerBridge.clear()
}
