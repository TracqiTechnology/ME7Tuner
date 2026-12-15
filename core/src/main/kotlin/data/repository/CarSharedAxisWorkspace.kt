package data.repository

import domain.math.map.Map3d
import domain.port.SharedAxisWorkspace
import domain.port.SharedWorkspaceValue
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Pure car-scoped in-memory [SharedAxisWorkspace].
 *
 * Scoped to one `CarScope`: automatically torn down when the car closes or switches, eliminating
 * both `SharedAxisPreferences` and `LdrpidOptimizerBridge` global singletons.
 */
class CarSharedAxisWorkspace : SharedAxisWorkspace {

    private val _kfmiopEditedYAxis = MutableStateFlow<Array<Double>?>(null)
    override val kfmiopEditedYAxis: Flow<Array<Double>?> = _kfmiopEditedYAxis.asStateFlow()

    private val _kfmirlEditedYAxis = MutableStateFlow<Array<Double>?>(null)
    override val kfmirlEditedYAxis: Flow<Array<Double>?> = _kfmirlEditedYAxis.asStateFlow()

    private val _kfmiopEditedXAxis = MutableStateFlow<Array<Double>?>(null)
    override val kfmiopEditedXAxis: Flow<Array<Double>?> = _kfmiopEditedXAxis.asStateFlow()

    private val _kfmiopCalculatedMap = MutableStateFlow<SharedWorkspaceValue<Map3d>>(SharedWorkspaceValue.Empty)
    override val kfmiopCalculatedMap: Flow<SharedWorkspaceValue<Map3d>> = _kfmiopCalculatedMap.asStateFlow()

    @Volatile private var exportedKfldrl: Map3d? = null
    @Volatile private var exportedKfldimx: Map3d? = null

    override fun setKfmiopEditedYAxis(axis: Array<Double>?) {
        _kfmiopEditedYAxis.value = axis?.copyOf()
    }

    override fun setKfmirlEditedYAxis(axis: Array<Double>?) {
        _kfmirlEditedYAxis.value = axis?.copyOf()
    }

    override fun setKfmiopEditedXAxis(axis: Array<Double>?) {
        _kfmiopEditedXAxis.value = axis?.copyOf()
    }

    override fun setKfmiopCalculatedMap(map: Map3d?) {
        _kfmiopCalculatedMap.value = if (map == null) {
            SharedWorkspaceValue.Empty
        } else {
            SharedWorkspaceValue.Available(Map3d(map))
        }
    }

    override fun exportLdrpidKfldrl(map: Map3d) {
        exportedKfldrl = Map3d(map)
    }

    override fun exportLdrpidKfldimx(map: Map3d) {
        exportedKfldimx = Map3d(map)
    }

    override fun importLdrpidKfldrl(): Map3d? {
        val v = exportedKfldrl
        exportedKfldrl = null
        return v
    }

    override fun peekLdrpidKfldrl(): Map3d? = exportedKfldrl

    override fun importLdrpidKfldimx(): Map3d? {
        val v = exportedKfldimx
        exportedKfldimx = null
        return v
    }

    override fun peekLdrpidKfldimx(): Map3d? = exportedKfldimx

    override fun clearLdrpidTransfer() {
        exportedKfldrl = null
        exportedKfldimx = null
    }
}
