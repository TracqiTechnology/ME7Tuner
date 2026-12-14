package ui.screens.mlhfm

import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.mlhfm.MlhfmCurve
import domain.port.CalibrationMapSlot
import domain.session.CarSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.Closeable

/**
 * Immutable UI state rendered by [MlhfmScreen].
 *
 * Mapped from [CarSession.calibration] so the Composable never accesses
 * `BinParser` or `MlhfmPreferences` directly.
 */
data class MlhfmUiState(
    val selectedMapLabel: String? = null,
    val selectedMap: Map3d? = null,
    val chartPoints: List<Pair<Double, Double>> = emptyList(),
    val statusText: String = "No Definition Selected"
)

/**
 * Pure domain-to-UI mapper for the read-only Base MLHFM viewer.
 */
object MlhfmUiMapper {
    fun map(selected: Pair<TableDefinition, Map3d>?): MlhfmUiState {
        if (selected == null) {
            return MlhfmUiState()
        }
        val (def, map3d) = selected
        val label = "${def.tableName} ${def.tableDescription}"
        val curve = runCatching { MlhfmCurve.toColumn(map3d) }
        val points = curve.getOrNull()?.let { col ->
            val voltage = col.yAxis
            val kghr = col.zAxis
            if (voltage.isEmpty() || kghr.isEmpty()) {
                emptyList()
            } else {
                voltage.indices.mapNotNull { i ->
                    if (i < kghr.size && kghr[i].isNotEmpty()) {
                        Pair(voltage[i], kghr[i][0])
                    } else null
                }
            }
        }.orEmpty()

        val statusText = curve.exceptionOrNull()?.message ?: label
        return MlhfmUiState(
            selectedMapLabel = label,
            selectedMap = map3d,
            chartPoints = points,
            statusText = statusText
        )
    }
}

/**
 * Presentation ViewModel for [MlhfmScreen], scoped to [CarSession].
 */
class MlhfmViewModel(
    private val session: CarSession
) : Closeable {
    private val viewModelScope = CoroutineScope(
        SupervisorJob(session.scope.coroutineContext[Job]) + session.dispatchers.default
    )

    private val _uiState = MutableStateFlow(MlhfmUiMapper.map(session.calibration.findMap(CalibrationMapSlot.MLHFM)))
    val uiState: StateFlow<MlhfmUiState> = _uiState.asStateFlow()

    init {
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.calibration.state.collect {
                _uiState.value = MlhfmUiMapper.map(session.calibration.findMap(CalibrationMapSlot.MLHFM))
            }
        }
    }

    override fun close() {
        viewModelScope.cancel()
    }
}
