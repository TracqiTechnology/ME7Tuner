package ui.screens.dualinjection

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import di.rememberDualInjectionViewModel
import domain.port.BinWriteOutcome
import kotlinx.coroutines.delay
import ui.components.BinWriteStatus
import ui.components.rememberWriteTarget
import java.io.File

/**
 * MED17-only screen for dual injection (port + direct) calibration.
 *
 * Three tabs:
 * 1. Port Injector Scaling — KRKTE_PFI ratio calculator + TVUB_PFI dead time
 * 2. Direct Injector Scaling — KRKTE_GDI ratio calculator
 * 3. Split Calculator — port vs DI fuel share at given load/RPM
 */
@Composable
fun DualInjectionScreen(
    initialTab: Int = 0,
    initialKrktePfi: String? = null,
    initialKrkteGdi: String? = null,
    preloadedPfiLogFile: File? = null,
    viewModel: DualInjectionViewModel? = null
) {
    val vm = viewModel ?: rememberDualInjectionViewModel()
    val state by vm.uiState.collectAsState()
    val writeTarget = rememberWriteTarget()

    var selectedTab by remember { mutableStateOf(initialTab) }
    val tabTitles = listOf("Port Injector", "Direct Injector", "Split Calculator")

    // Compose-clock 3-second auto-dismiss for write-success banners
    LaunchedEffect(state.port.writeOutcome) {
        if (state.port.writeOutcome is BinWriteOutcome.Success) { delay(3000); vm.clearPortWriteSuccess() }
    }
    LaunchedEffect(state.port.ds1WriteOutcome) {
        if (state.port.ds1WriteOutcome is BinWriteOutcome.Success) { delay(3000); vm.clearPortDs1WriteSuccess() }
    }
    LaunchedEffect(state.port.tvubWriteOutcome) {
        if (state.port.tvubWriteOutcome is BinWriteOutcome.Success) { delay(3000); vm.clearPortTvubWriteSuccess() }
    }
    LaunchedEffect(state.direct.writeOutcome) {
        if (state.direct.writeOutcome is BinWriteOutcome.Success) { delay(3000); vm.clearDirectWriteSuccess() }
    }
    LaunchedEffect(state.direct.ds1WriteOutcome) {
        if (state.direct.ds1WriteOutcome is BinWriteOutcome.Success) { delay(3000); vm.clearDirectDs1WriteSuccess() }
    }
    LaunchedEffect(state.split.splitWriteOutcome) {
        if (state.split.splitWriteOutcome is BinWriteOutcome.Success) { delay(3000); vm.clearSplitWriteSuccess() }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        PrimaryTabRow(selectedTabIndex = selectedTab) {
            tabTitles.forEachIndexed { index, title ->
                Tab(
                    selected = selectedTab == index,
                    onClick = { selectedTab = index },
                    text = { Text(title) }
                )
            }
        }

        when (selectedTab) {
            0 -> PortInjectorTab(state = state, writeTarget = writeTarget, vm = vm)
            1 -> DirectInjectorTab(state = state, writeTarget = writeTarget, vm = vm)
            2 -> SplitCalculatorTab(
                state = state,
                writeTarget = writeTarget,
                initialKrktePfi = initialKrktePfi,
                initialKrkteGdi = initialKrkteGdi,
                preloadedPfiLogFile = preloadedPfiLogFile,
                vm = vm
            )
        }
    }

    state.pendingWrite?.let { pending ->
        AlertDialog(
            onDismissRequest = { vm.dismissWrite() },
            title = { Text(pending.title) },
            text = { Text(pending.message) },
            confirmButton = {
                TextButton(
                    modifier = Modifier.testTag("write-confirm-yes"),
                    onClick = { vm.confirmWrite() }
                ) { Text("Yes") }
            },
            dismissButton = {
                TextButton(onClick = { vm.dismissWrite() }) { Text("No") }
            }
        )
    }
}

internal fun BinWriteOutcome?.toWriteStatus(): BinWriteStatus = when (this) {
    null -> BinWriteStatus.Idle
    is BinWriteOutcome.Success -> BinWriteStatus.Success
    is BinWriteOutcome.Error -> BinWriteStatus.Error(message)
}

