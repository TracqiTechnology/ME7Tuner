package ui.screens.mlhfm

import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import di.rememberMlhfmViewModel
import ui.components.ChartSeries
import ui.components.LineChart
import ui.components.MapTable
import ui.theme.TqTheme

@Composable
fun MlhfmScreen(viewModel: MlhfmViewModel? = null) {
    val vm = viewModel ?: rememberMlhfmViewModel()
    val state by vm.uiState.collectAsState()
    val tq = TqTheme.colors

    val chartSeries = remember(state.chartPoints, tq.violet) {
        if (state.chartPoints.isEmpty()) {
            emptyList()
        } else {
            listOf(
                ChartSeries(
                    name = "MLHFM",
                    points = state.chartPoints,
                    color = tq.violet
                )
            )
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // Main content: chart + map table side by side
        Row(
            modifier = Modifier.weight(1f).fillMaxWidth()
        ) {
            // Chart
            Box(modifier = Modifier.weight(1f).fillMaxHeight().padding(8.dp)) {
                LineChart(
                    series = chartSeries,
                    title = "Base MLHFM",
                    xAxisLabel = "Voltage",
                    yAxisLabel = "kg/hr"
                )
            }

            // Map table on the right
            val selectedMap = state.selectedMap
            if (selectedMap != null) {
                Box(
                    modifier = Modifier
                        .width(160.dp)
                        .fillMaxHeight()
                        .padding(8.dp)
                ) {
                    MapTable(
                        map = selectedMap,
                        editable = false
                    )
                }
            }
        }

        // Status bar at bottom
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(8.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = state.statusText,
                style = MaterialTheme.typography.bodyMedium
            )
        }
    }
}
