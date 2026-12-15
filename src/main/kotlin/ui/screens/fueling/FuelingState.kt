package ui.screens.fueling

import androidx.compose.runtime.*
import data.parser.xdf.TableDefinition
import di.rememberCalibrationRepository
import domain.math.map.Map3d
import domain.port.CalibrationMapSlot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Resolve the exact MLHFM selection again when either the BIN or map assignment changes. */
@Composable
internal fun rememberMlhfmMap(): State<Pair<TableDefinition, Map3d>?> {
    val calibration = rememberCalibrationRepository()
    val calState by calibration.state.collectAsState()
    return remember(calibration, calState) {
        derivedStateOf { calibration.findMap(CalibrationMapSlot.MLHFM) }
    }
}

/** Invalidate edited results immediately and cancel old work when any input changes. */
@Composable
internal fun <T> rememberFuelingCalculation(
    vararg inputs: Any?,
    calculate: suspend () -> T?
): MutableState<T?> {
    val result = remember(*inputs) { mutableStateOf<T?>(null) }
    LaunchedEffect(result) {
        result.value = withContext(Dispatchers.Default) { calculate() }
    }
    return result
}
