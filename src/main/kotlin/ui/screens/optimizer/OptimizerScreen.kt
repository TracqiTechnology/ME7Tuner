package ui.screens.optimizer

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.TrendingUp
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import data.parser.xdf.TableDefinition
import di.rememberOptimizerViewModel
import domain.math.map.Map3d
import domain.model.ldrpid.KfldimxAxisConflict
import domain.model.ldrpid.scaledKfldimx
import domain.model.optimizer.*
import domain.model.simulator.Me7Simulator
import domain.port.BinWriteOutcome
import ui.components.BinWriteStatus
import ui.components.ChartSeries
import ui.components.LineChart
import ui.components.LocalFileChooser
import ui.components.MapTable
import ui.components.ParameterField
import ui.components.PidGainOptimizationCard
import ui.components.WriteStatusLine
import ui.components.WriteTargetNote
import ui.components.isWritable
import ui.components.rememberWriteTarget
import ui.components.tq.TqOutlineButton
import ui.components.tq.TqPrimaryButton
import ui.components.tq.TqSegmented
import ui.components.writeLabel
import ui.screens.logs.LogTool
import ui.screens.logs.ToolLogsBar
import ui.screens.logs.rememberToolLogs
import ui.theme.TqTheme
import ui.theme.*
import java.io.File

// ── Reusable icon-aware composables ──────────────────────────────────

/**
 * Section header combining a Material icon with a title.
 * Replaces the emoji-prefix pattern (e.g. "🎯 Title") throughout the UI.
 */
@Composable
private fun IconSectionTitle(
    icon: ImageVector,
    title: String,
    modifier: Modifier = Modifier,
    tint: Color = MaterialTheme.colorScheme.primary,
    style: androidx.compose.ui.text.TextStyle = MaterialTheme.typography.titleMedium
) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = modifier) {
        Icon(imageVector = icon, contentDescription = null, tint = tint, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(6.dp))
        Text(title, style = style)
    }
}

/** Sub-section header with icon — replaces "📊 Sub-title" patterns. */
@Composable
private fun IconSubTitle(
    icon: ImageVector,
    title: String,
    modifier: Modifier = Modifier,
    tint: Color = MaterialTheme.colorScheme.secondary,
    style: androidx.compose.ui.text.TextStyle = MaterialTheme.typography.titleSmall
) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = modifier) {
        Icon(imageVector = icon, contentDescription = null, tint = tint, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(4.dp))
        Text(title, style = style)
    }
}

/**
 * Status dot (check/cancel icon) — replaces 🟢 / 🔴 emoji circles.
 * Uses CheckCircle for OK, Cancel for error.
 */
@Composable
private fun StatusDot(ok: Boolean, modifier: Modifier = Modifier, size: Dp = 16.dp) {
    Icon(
        imageVector = if (ok) Icons.Filled.CheckCircle else Icons.Filled.Cancel,
        contentDescription = if (ok) "OK" else "Error",
        tint = if (ok) TqTheme.colors.ok else TqTheme.colors.bad,
        modifier = modifier.size(size)
    )
}

/**
 * 4-level quality indicator — replaces 🟢 / 🟡 / 🟠 / 🔴 in pull quality contexts.
 * level: 0=good, 1=noisy, 2=short, 3=incomplete
 */
@Composable
private fun QualityDot(level: Int, modifier: Modifier = Modifier, size: Dp = 14.dp) {
    val (icon, color) = when (level) {
        0 -> Icons.Filled.CheckCircle to TqTheme.colors.ok
        1 -> Icons.Filled.Warning to TqTheme.colors.chart[8]
        2 -> Icons.Filled.RemoveCircle to TqTheme.colors.chart[0]
        else -> Icons.Filled.Cancel to TqTheme.colors.bad
    }
    Icon(imageVector = icon, contentDescription = null, tint = color, modifier = modifier.size(size))
}

/** Confidence indicator — replaces 🟢/🟡/🟠/⚪ in per-RPM table confidence columns. */
@Composable
private fun ConfidenceDot(confidence: MapDelta.Confidence, modifier: Modifier = Modifier) {
    val (icon, color) = when (confidence) {
        MapDelta.Confidence.HIGH -> Icons.Filled.CheckCircle to TqTheme.colors.ok
        MapDelta.Confidence.MEDIUM -> Icons.Filled.Warning to TqTheme.colors.chart[8]
        MapDelta.Confidence.LOW -> Icons.Filled.RemoveCircle to TqTheme.colors.chart[0]
        MapDelta.Confidence.NONE -> Icons.Filled.RadioButtonUnchecked to MaterialTheme.colorScheme.outline
    }
    Icon(imageVector = icon, contentDescription = null, tint = color, modifier = modifier.size(14.dp))
}

/** Inline icon + text row for recommendation / info lines. */
@Composable
private fun IconTextRow(
    icon: ImageVector,
    text: String,
    modifier: Modifier = Modifier,
    tint: Color = MaterialTheme.colorScheme.secondary,
    style: androidx.compose.ui.text.TextStyle = MaterialTheme.typography.bodySmall
) {
    Row(verticalAlignment = Alignment.Top, modifier = modifier.padding(vertical = 1.dp)) {
        Icon(imageVector = icon, contentDescription = null, tint = tint,
            modifier = Modifier.size(14.dp).padding(top = 1.dp))
        Spacer(Modifier.width(4.dp))
        Text(text, style = style)
    }
}


/**
 * Renders a domain-layer message string with the appropriate leading Material icon
 * based on a semantic tag prefix (WARNING:, ERROR:, INFO:, OK:, BOOST:, VE:).
 * Strips the prefix from the displayed text.
 */
@Composable
internal fun TaggedMessageRow(
    message: String,
    modifier: Modifier = Modifier,
    style: androidx.compose.ui.text.TextStyle = MaterialTheme.typography.bodyMedium,
    textColor: Color = MaterialTheme.colorScheme.onSurface
) {
    val (icon, tint, displayText) = when {
        message.startsWith("ERROR:") ->
            Triple(Icons.Filled.Cancel, TqTheme.colors.bad, message.removePrefix("ERROR:").trim())
        message.startsWith("WARNING:") ->
            Triple(Icons.Filled.Warning, TqTheme.colors.chart[0], message.removePrefix("WARNING:").trim())
        message.startsWith("INFO:") ->
            Triple(Icons.Filled.Info, MaterialTheme.colorScheme.primary, message.removePrefix("INFO:").trim())
        message.startsWith("OK:") ->
            Triple(Icons.Filled.CheckCircle, TqTheme.colors.ok, message.removePrefix("OK:").trim())
        message.startsWith("BOOST:") ->
            Triple(Icons.Filled.Bolt, MaterialTheme.colorScheme.secondary, message.removePrefix("BOOST:").trim())
        message.startsWith("VE:") ->
            Triple(Icons.Filled.BarChart, MaterialTheme.colorScheme.secondary, message.removePrefix("VE:").trim())
        else ->
            Triple(Icons.Filled.Info, MaterialTheme.colorScheme.secondary, message)
    }
    Row(verticalAlignment = Alignment.Top, modifier = modifier) {
        Icon(imageVector = icon, contentDescription = null, tint = tint,
            modifier = Modifier.size(16.dp).padding(top = 2.dp))
        Spacer(Modifier.width(6.dp))
        Text(displayText, style = style, color = textColor)
    }
}

/** "2 logs with WOT rows · 1488 WOT rows · 1021–6498 rpm", from the loaded data. */
private fun optimizerSubtitle(r: OptimizerCalculator.OptimizerResult): String {
    val rpms = r.wotEntries.map { it.rpm }
    val logs = r.logSummaries.size.takeIf { it > 0 }?.let { "$it ${if (it == 1) "log" else "logs"} with WOT rows · " }.orEmpty()
    return "$logs${r.wotEntries.size} WOT rows · ${rpms.min().toInt()}–${rpms.max().toInt()} rpm"
}

@Composable
fun OptimizerScreen() {
    val vm = rememberOptimizerViewModel()
    val state by vm.uiState.collectAsState()
    val scrollState = rememberScrollState()

    val toolLogs = rememberToolLogs(LogTool.OPTIMIZER)
    val toolLogsInput = remember(toolLogs?.signature, toolLogs?.files, toolLogs?.label) {
        toolLogs?.let { OptimizerToolLogsInput(it.signature, it.files, it.label) }
    }
    LaunchedEffect(toolLogsInput) {
        vm.onToolLogsChanged(toolLogsInput)
    }

    // A tab opens at its top, also when "Open map →" was clicked far down the Signal chain tab.
    LaunchedEffect(state.selectedTab) { scrollState.scrollTo(0) }

    val result = state.result
    val isAdaptiveVe = state.isAdaptiveVe
    val hasKfpbrk = state.hasKfpbrk

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(8.dp)
    ) {
        // ── Title ─────────────────────────────────────────────────────
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
            modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Optimizer", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.testTag("opt-title"))
                result?.takeIf { it.wotEntries.isNotEmpty() }?.let { r ->
                    Text(
                        optimizerSubtitle(r),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("opt-subtitle")
                    )
                }
            }
            TqOutlineButton(
                text = if (state.showSettings) "Hide settings" else "Settings",
                onClick = vm::toggleSettings,
                modifier = Modifier.testTag("opt-settings")
            )
        }

        // ── Parameters row ────────────────────────────────────────────
        if (state.showSettings) Card(modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
            Column(modifier = Modifier.padding(12.dp)) {
                Text("Optimizer Parameters", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(8.dp))
                Row(
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    ParameterField(
                        value = state.toleranceMbarText,
                        onValueChange = vm::onToleranceMbarChanged,
                        label = "MAP Tolerance (mbar)",
                        tooltip = "Maximum allowed deviation between requested boost pressure (pssol) and actual boost pressure (pvdks_w). " +
                            "Log entries within this tolerance are considered \"on-target\" and used for boost control and KFPBRK suggestions. " +
                            "Typical values: 20\u201350 mbar. Lower = stricter matching, fewer data points.",
                        modifier = Modifier.weight(1f)
                    )
                    ParameterField(
                        value = state.ldrxnTargetText,
                        onValueChange = vm::onLdrxnTargetChanged,
                        label = if (isAdaptiveVe) "Target Load (%)" else "LDRXN Target (%)",
                        tooltip = if (isAdaptiveVe) {
                            "Target peak specified engine load (%) for MED17 torque-capping detection. " +
                                "Used to flag samples where rlsol_w falls below target due to torque/load limiters (KFMIOP/KFMIRL, KLMDMXNMOT, or DS1 limits)."
                        } else {
                            "The maximum specified engine load (LDRXN) your tune is targeting. " +
                                "Used by the Intervention Watchdog to detect if rlsol is being capped below this value by torque limiters (KFMIOP/KFMIZUFIL). " +
                                "Set this to match your KFMIRL maximum load axis value."
                        },
                        modifier = Modifier.weight(1f)
                    )
                    ParameterField(
                        value = state.kfldimxOverheadText,
                        onValueChange = vm::onKfldimxOverheadChanged,
                        label = "KFLDIMX Overhead (%)",
                        tooltip = "Percentage headroom added on top of the logged steady-state duty to derive KFLDIMX (the PID I-regulator limit). " +
                            "This gives the PID controller room to make corrections without winding up. " +
                            "Typical values: 5\u201310%. Higher = more PID authority, but risk of overshoot.",
                        modifier = Modifier.weight(1f)
                    )
                    ParameterField(
                        value = state.minThrottleAngleText,
                        onValueChange = vm::onMinThrottleAngleChanged,
                        label = "Min Throttle Angle",
                        tooltip = "Minimum throttle plate angle (wdkba) to qualify a log entry as Wide-Open Throttle (WOT). " +
                            "Only log rows above this threshold are used for analysis. " +
                            "Typical value: 80\u00B0. Lower values include partial-throttle data which may skew results.",
                        modifier = Modifier.weight(1f)
                    )
                    if (!isAdaptiveVe) {
                        ParameterField(
                            value = state.kfurlText,
                            onValueChange = vm::onKfurlChanged,
                            label = if (state.autoKfurl != null) "KFURL (Auto)" else "KFURL",
                            tooltip = "Slope of the rl(ps) characteristic — the VE constant used in the PLSOL/RLSOL " +
                                "pressure\u2194load conversion. This is the single most important constant for simulation accuracy. " +
                                (if (state.autoKfurl != null) "Auto-read from BIN: ${String.format(java.util.Locale.ROOT, "%.4f", state.autoKfurl)}. " else "") +
                                "Default: 0.106. The KFURL Solver can find the optimal value from your log data.",
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Checkbox(
                        checked = state.invertThroughKfldrl,
                        onCheckedChange = vm::onInvertThroughKfldrlChanged,
                        modifier = Modifier.testTag("opt-invert-kfldrl")
                    )
                    Text(
                        "Invert KFLDIMX through KFLDRL⁻¹ (pre-linearization PID I-limit per Bosch LDRPID)",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
        }

        // ── Load buttons ──────────────────────────────────────────────
        Row(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)
        ) {
            if (toolLogs != null) {
                val wot = result?.wotEntries.orEmpty()
                ToolLogsBar(
                    toolLogs,
                    facts = wot.takeIf { it.isNotEmpty() }?.let { w ->
                        "%,d WOT rows \u00B7 %,d\u2013%,d rpm".format(java.util.Locale.ROOT, w.size, w.minOf { it.rpm }.toInt(), w.maxOf { it.rpm }.toInt())
                    },
                    modifier = Modifier.weight(1f)
                )
            }

            state.parseDiagnostics?.let { diag ->
                if (diag.missingHeaders.isNotEmpty()) {
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        "⚠ ${diag.missingHeaders.size} missing header(s)",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }

            if (state.showProgress) {
                CircularProgressIndicator(modifier = Modifier.size(24.dp))
            }
        }

        state.logProblem?.let {
            Text(
                it,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(bottom = 8.dp).testTag("opt-log-problem")
            )
        }

        // ── Log header diagnostics (MED17 only) ──────────────────────
        state.parseDiagnostics?.let { diag ->
            if (diag.missingHeaders.isNotEmpty()) {
                Card(modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text("Log Header Diagnostics", style = MaterialTheme.typography.labelMedium)
                        Text(
                            "Matched: ${diag.matchedHeaderCount} | Missing: ${diag.missingHeaders.size} | Rows: ${diag.totalRows}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            "Missing: ${diag.missingHeaders.joinToString(", ")}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }
        }

        // ── Status summary ────────────────────────────────────────────
        result?.let { r ->
            Card(modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
                Column(modifier = Modifier.padding(12.dp)) {
                    Text(
                        "Analysis: ${r.wotEntries.size} WOT data points",
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.testTag("opt-analysis-summary")
                    )
                    r.boostChannel?.let {
                        Text(it, style = MaterialTheme.typography.bodySmall, modifier = Modifier.testTag("opt-boost-channel"))
                    }
                    if (r.wotEntries.isEmpty()) {
                        val headerList = if (isAdaptiveVe) {
                            "nmot_w, rl_w, rlsol_w (or rlmds_w), pvdg1_w (or psrg_w), pvds_w, pu_w, tvldste_w (or ldtvm_w), wdkba"
                        } else {
                            "nmot, rl_w, rlsol_w, pvdks_w, pssol_w, pus_w, ldtvm, wdkba"
                        }
                        Text(
                            "No WOT data found. Ensure your log contains the required headers " +
                                "($headerList) " +
                                "and that throttle angle exceeds the minimum threshold.",
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }
        }

        // KFURL: said above every tab, as what depends on it is left out of all of them.
        if (result != null && state.kfurlDefinedTwice) {
            OptNotice(KFURL_MUST_BE_ASSIGNED, Modifier.testTag("opt-kfurl-twice"))
            Spacer(Modifier.height(8.dp))
        }

        // ── Tabbed results ────────────────────────────────────────────
        if (result != null && result.wotEntries.isNotEmpty()) {
            OptTabStrip(state.tabTitles, state.selectedTab, onSelect = vm::selectTab)

            Spacer(Modifier.height(8.dp))

            val twice = state.kfurlDefinedTwice
            when (state.selectedTab) {
                0 -> SignalChainTab(
                    result = result,
                    platform = state.platform,
                    hasVeTab = hasKfpbrk,
                    onOpenTab = vm::openTabByTitle,
                    kfurlDefinedTwice = twice,
                    unassigned = state.unassignedMaps,
                    logsPresent = state.logsPresent,
                    kfldimxConflicts = state.kfldimxConflicts,
                    onWriteChanges = vm::writeSelectedChanges
                )
                1 -> OverviewTab(result, isAdaptiveVe)
                2 -> BoostControlTab(
                    result = result,
                    kfldrlPair = state.kfldrlPair,
                    kfldimxPair = state.kfldimxPair,
                    kfldimxConflicts = state.kfldimxConflicts,
                    kfldimxAxisChoice = state.kfldimxAxisChoice,
                    onKfldimxAxisChoice = vm::onKfldimxAxisChoiceChanged,
                    boostControlMode = state.boostControlMode,
                    onBoostControlModeChange = vm::onBoostControlModeChanged,
                    kfldrq0Pair = state.kfldrq0Pair,
                    kfldrq1Pair = state.kfldrq1Pair,
                    kfldrq2Pair = state.kfldrq2Pair,
                    importedKfldrl = state.importedKfldrl,
                    kfldrlWriteStatus = state.kfldrlWriteStatus,
                    kfldimxWriteStatus = state.kfldimxWriteStatus,
                    onImportFromLdrpid = vm::importKfldrlFromLdrpid,
                    onWriteKfldrl = vm::writeSuggestedKfldrl,
                    onWriteKfldimx = vm::writeSuggestedKfldimx,
                    onWritePidGains = vm::writePidGainsBatch
                )
                3 -> if (hasKfpbrk) VeModelTab(
                    result = result,
                    kfpbrkPair = state.kfpbrkPair,
                    kfpbrknwPair = state.kfpbrknwPair,
                    kfurlDefinedTwice = twice,
                    kfpbrkWriteStatus = state.kfpbrkWriteStatus,
                    onWriteKfpbrk = vm::writeSuggestedKfpbrk
                ) else CalibrationTab(result, state.kfpbrkPair, state.kfmirlPair)
                4 -> if (hasKfpbrk) CalibrationTab(result, state.kfpbrkPair, state.kfmirlPair) else PredictionTab(result, isAdaptiveVe)
                5 -> if (hasKfpbrk) PredictionTab(result, isAdaptiveVe) else PullsTab(result)
                6 -> if (hasKfpbrk) PullsTab(result) else ExportTab(
                    exportStatus = state.exportStatus,
                    onExportXdfPatch = vm::exportXdfPatch,
                    onExportHtmlReport = vm::exportHtmlReport
                )
                7 -> if (hasKfpbrk) ExportTab(
                    exportStatus = state.exportStatus,
                    onExportXdfPatch = vm::exportXdfPatch,
                    onExportHtmlReport = vm::exportHtmlReport
                )
            }
        } else {
            // No logs yet, or none with WOT rows: the chain's shape and why it has no numbers.
            SignalChainTab(
                result = result,
                platform = state.platform,
                hasVeTab = hasKfpbrk,
                onOpenTab = {},
                kfurlDefinedTwice = state.kfurlDefinedTwice,
                unassigned = if (result == null) state.blockingMaps else state.unassignedMaps,
                logsPresent = state.logsPresent,
                isLoading = state.showProgress,
                kfldimxConflicts = state.kfldimxConflicts,
                onWriteChanges = vm::writeSelectedChanges
            )
        }
    }
}

// ── Tab: Boost Control ────────────────────────────────────────────────

/**
 * Returns a cellColorProvider lambda that maps [MapDelta.Confidence] to a tinted background color.
 */
private fun confidenceColorProvider(mapDelta: MapDelta?, tq: TqColors): ((Int, Int) -> Color?)? {
    if (mapDelta == null) return null
    return { rowIdx, colIdx ->
        when (mapDelta.cellConfidence(rowIdx, colIdx)) {
            MapDelta.Confidence.HIGH -> tq.lime.copy(alpha = 0.125f)
            MapDelta.Confidence.MEDIUM -> tq.blue.copy(alpha = 0.125f)
            MapDelta.Confidence.LOW -> tq.chart[8].copy(alpha = 0.125f)
            MapDelta.Confidence.NONE -> null
        }
    }
}

/**
 * Formats a coverage summary string for a [MapDelta].
 */
private fun coverageSummary(mapDelta: MapDelta): String {
    val pct = "%.0f".format(java.util.Locale.ROOT, mapDelta.coverage * 100)
    val avg = "%.1f".format(java.util.Locale.ROOT, mapDelta.avgSamplesPerModifiedCell)
    return "Coverage: $pct% (${mapDelta.cellsWithData}/${mapDelta.totalCells} cells) | Avg samples: $avg/cell"
}

@Composable
private fun ConfidenceLegend() {
    Row(
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.padding(top = 8.dp)
    ) {
        LegendItem(color = TqTheme.colors.lime.copy(alpha = 0.125f).compositeOver(Color.Black), label = "High (>20)")
        LegendItem(color = TqTheme.colors.blue.copy(alpha = 0.125f).compositeOver(Color.Black), label = "Medium (5–20)")
        LegendItem(color = TqTheme.colors.chart[8].copy(alpha = 0.125f).compositeOver(Color.Black), label = "Low (1–4)")
        LegendItem(color = TqTheme.colors.ink.copy(alpha = 0.18f).compositeOver(TqTheme.colors.plate2), label = "Interpolated (0)")
    }
}

@Composable
private fun LegendItem(color: Color, label: String) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(12.dp)
                .background(color, RoundedCornerShape(2.dp))
        )
        Text(label, style = MaterialTheme.typography.labelSmall)
    }
}

@Composable
private fun BoostControlTab(
    result: OptimizerCalculator.OptimizerResult,
    kfldrlPair: Pair<TableDefinition, Map3d>?,
    kfldimxPair: Pair<TableDefinition, Map3d>?,
    kfldimxConflicts: List<KfldimxAxisConflict> = emptyList(),
    kfldimxAxisChoice: Int = 0,
    onKfldimxAxisChoice: (Int) -> Unit = {},
    boostControlMode: OptimizerCalculator.BoostControlMode = OptimizerCalculator.BoostControlMode.AUTO,
    onBoostControlModeChange: (OptimizerCalculator.BoostControlMode) -> Unit = {},
    kfldrq0Pair: Pair<TableDefinition, Map3d>? = null,
    kfldrq1Pair: Pair<TableDefinition, Map3d>? = null,
    kfldrq2Pair: Pair<TableDefinition, Map3d>? = null,
    importedKfldrl: Map3d? = null,
    kfldrlWriteStatus: BinWriteStatus = BinWriteStatus.Idle,
    kfldimxWriteStatus: BinWriteStatus = BinWriteStatus.Idle,
    onImportFromLdrpid: () -> Unit = {},
    onWriteKfldrl: (Map3d) -> Unit = {},
    onWriteKfldimx: (Map3d) -> Unit = {},
    onWritePidGains: (List<Pair<TableDefinition, Map3d>>) -> BinWriteOutcome = { BinWriteOutcome.Error("Not wired") }
) {
    val tq = TqTheme.colors
    // #317: KFLDIMX on the scale this result was binned on, which is the scale it is written on
    val kfldimxScaled = kfldimxPair?.let { scaledKfldimx(it, result.kfldimxAxis) }
    val writeTarget = rememberWriteTarget()
    val kfldrlDelta = result.suggestedMaps.kfldrl
    val kfldimxDelta = result.suggestedMaps.kfldimx

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        BoostControlModeBar(
            selected = boostControlMode,
            detected = result.detectedBoostControlMode,
            effective = result.boostControlMode,
            onSelect = onBoostControlModeChange
        )
        Spacer(Modifier.height(10.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // Current KFLDRL
            Column(
                modifier = Modifier.weight(1f),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text("Current KFLDRL", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(bottom = 8.dp))
                if (kfldrlPair != null) {
                    Box(modifier = Modifier.heightIn(max = 400.dp)) {
                        MapTable(map = kfldrlPair.second, editable = false, testTagPrefix = "opt-kfldrl-current")
                    }
                } else {
                    Text("KFLDRL not configured", style = MaterialTheme.typography.bodySmall)
                }
            }

            // Suggested KFLDRL
            Column(
                modifier = Modifier.weight(1f),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                val refusal = result.kfldrlRefusal
                if (refusal == null) {
                    Text("Suggested KFLDRL", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(bottom = 8.dp))
                }
                val suggestedKfldrl = result.suggestedKfldrl
                if (refusal != null) {
                    Text(refusal, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("opt-kfldrl-refusal"))
                    Spacer(Modifier.height(8.dp))
                    TqOutlineButton(text = "Import from LDRPID", onClick = onImportFromLdrpid)
                } else if (suggestedKfldrl != null) {
                    Box(modifier = Modifier.heightIn(max = 400.dp)) {
                        MapTable(
                            map = suggestedKfldrl,
                            editable = false,
                            cellColorProvider = confidenceColorProvider(kfldrlDelta, tq),
                            testTagPrefix = "opt-kfldrl-suggested"
                        )
                    }
                    if (kfldrlDelta != null) {
                        Text(
                            coverageSummary(kfldrlDelta),
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(top = 4.dp)
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TqPrimaryButton(
                            text = writeTarget.writeLabel("KFLDRL"),
                            modifier = Modifier.testTag("opt-kfldrl-write"),
                            enabled = writeTarget.isWritable,
                            onClick = { onWriteKfldrl(suggestedKfldrl) }
                        )
                        TqOutlineButton(text = "Import from LDRPID", onClick = onImportFromLdrpid)
                    }
                    WriteStatusLine(kfldrlWriteStatus, Modifier.testTag("opt-kfldrl-write-status"))
                    WriteTargetNote(writeTarget)
                } else {
                    Text("No suggestion (KFLDRL not configured)", style = MaterialTheme.typography.bodySmall)
                }
            }
        }

        // Imported LDRPID comparison
        if (importedKfldrl != null) {
            Spacer(Modifier.height(8.dp))
            Surface(
                shape = MaterialTheme.shapes.small,
                tonalElevation = 1.dp,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        "LDRPID-Computed KFLDRL (comparison baseline)",
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.padding(bottom = 8.dp)
                    )
                    Box(modifier = Modifier.heightIn(max = 300.dp)) {
                        MapTable(map = importedKfldrl!!, editable = false)
                    }
                }
            }
        }

        Spacer(Modifier.height(16.dp))

        if (kfldimxConflicts.isNotEmpty()) {
            KfldimxAxisChoice(kfldimxConflicts, kfldimxAxisChoice, onKfldimxAxisChoice)
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // Current KFLDIMX
            Column(
                modifier = Modifier.weight(1f),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text("Current KFLDIMX", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(bottom = 8.dp))
                if (kfldimxScaled != null) {
                    Box(modifier = Modifier.heightIn(max = 400.dp)) {
                        MapTable(map = kfldimxScaled.second, editable = false, testTagPrefix = "opt-kfldimx-current")
                    }
                } else {
                    Text("KFLDIMX not configured", style = MaterialTheme.typography.bodySmall)
                }
            }

            // Suggested KFLDIMX
            Column(
                modifier = Modifier.weight(1f),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text("Suggested KFLDIMX", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(bottom = 8.dp))
                val suggestedKfldimx = result.suggestedKfldimx
                val kfldimxNote = result.kfldimxNote
                if (suggestedKfldimx != null) {
                    Box(modifier = Modifier.heightIn(max = 400.dp)) {
                        MapTable(
                            map = suggestedKfldimx,
                            editable = false,
                            cellColorProvider = confidenceColorProvider(kfldimxDelta, tq),
                            testTagPrefix = "opt-kfldimx-suggested"
                        )
                    }
                    if (kfldimxDelta != null) {
                        Text(
                            coverageSummary(kfldimxDelta),
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(top = 4.dp)
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    TqPrimaryButton(
                        text = writeTarget.writeLabel("KFLDIMX"),
                        modifier = Modifier.testTag("opt-kfldimx-write"),
                        enabled = writeTarget.isWritable,
                        onClick = { onWriteKfldimx(suggestedKfldimx) }
                    )
                    kfldimxConflicts.forEach { conflict ->
                        Text(
                            conflict.writeWarning(writesOther = result.kfldimxAxis == conflict),
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(top = 4.dp).testTag("opt-kfldimx-axis-warning")
                        )
                    }
                    WriteStatusLine(kfldimxWriteStatus, Modifier.testTag("opt-kfldimx-write-status"))
                    WriteTargetNote(writeTarget)
                } else if (kfldimxNote != null) {
                    Text(
                        kfldimxNote,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.testTag("opt-kfldimx-note")
                    )
                } else {
                    Text("No suggestion (KFLDIMX not configured)", style = MaterialTheme.typography.bodySmall)
                }
            }
        }

        // Confidence legend
        ConfidenceLegend()

        // Closed-loop PID gain optimization (KFLDRQ0 P / KFLDRQ1 I / KFLDRQ2 D)
        PidGainOptimizationCard(
            pidOpt = result.pidOptimization,
            kfldrq0Pair = kfldrq0Pair,
            kfldrq1Pair = kfldrq1Pair,
            kfldrq2Pair = kfldrq2Pair,
            writeTarget = writeTarget,
            onWriteBatch = onWritePidGains,
            testTagPrefix = "opt-pid-opt"
        )
    }
}

@Composable
private fun BoostControlModeBar(
    selected: OptimizerCalculator.BoostControlMode,
    detected: OptimizerCalculator.BoostControlMode,
    effective: OptimizerCalculator.BoostControlMode,
    onSelect: (OptimizerCalculator.BoostControlMode) -> Unit
) {
    val modes = listOf(
        OptimizerCalculator.BoostControlMode.AUTO,
        OptimizerCalculator.BoostControlMode.FEED_FORWARD_PRECONTROL,
        OptimizerCalculator.BoostControlMode.BOSCH_LINEARIZED_PID
    )
    val detectedLabel = if (detected == OptimizerCalculator.BoostControlMode.FEED_FORWARD_PRECONTROL) {
        "Feed-Forward"
    } else {
        "Bosch PID"
    }
    val explanation = when (effective) {
        OptimizerCalculator.BoostControlMode.FEED_FORWARD_PRECONTROL ->
            "Feed-Forward Pre-Control (repurposed KFLDIMX boost→duty map): KFLDRL(nmot, ldtvr_w) is optimized via KFLDIMX(plsolr_w) → ldtvr_w."
        else ->
            "Bosch Linearized PID (RPM-varying KFLDIMX): KFLDIMX is tuned from steady-state tracking; use LDRPID for KFLDRL duty sweeps, or switch to Feed-Forward if repurposing KFLDRL."
    }
    Surface(
        shape = MaterialTheme.shapes.small,
        tonalElevation = 1.dp,
        modifier = Modifier.fillMaxWidth().testTag("opt-boost-mode-bar")
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Boost Control Strategy", style = MaterialTheme.typography.labelMedium)
                TqSegmented(
                    options = modes,
                    selected = selected,
                    onSelect = onSelect,
                    label = { mode ->
                        when (mode) {
                            OptimizerCalculator.BoostControlMode.AUTO -> "Auto ($detectedLabel)"
                            OptimizerCalculator.BoostControlMode.FEED_FORWARD_PRECONTROL -> "Feed-Forward (KFLDRL)"
                            OptimizerCalculator.BoostControlMode.BOSCH_LINEARIZED_PID -> "Bosch PID (KFLDIMX)"
                        }
                    },
                    optionTag = { mode -> "opt-boost-mode-${mode.name.lowercase(java.util.Locale.ROOT)}" },
                    modifier = Modifier.testTag("opt-boost-mode")
                )
            }
            Spacer(Modifier.height(4.dp))
            Text(
                explanation,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("opt-boost-mode-explanation")
            )
        }
    }
}

/**
 * #317: what the definitions say about KFLDIMX's load axis when another definition reads its words at another
 * scale, and the tuner's choice of the reading the analysis bins by and the write stores the breakpoints on.
 */
@Composable
private fun KfldimxAxisChoice(
    conflicts: List<KfldimxAxisConflict>,
    choice: Int,
    onChoice: (Int) -> Unit
) {
    val options = listOf("KFLDIMX's own axis") + conflicts.map { "'${it.other.tableName}'" }
    Surface(
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.errorContainer,
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp).testTag("opt-kfldimx-axis-notice")
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            for (conflict in conflicts) {
                Text(
                    conflict.notice,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer
                )
            }
            Spacer(Modifier.height(8.dp))
            Text(
                "Read the load axis as",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onErrorContainer
            )
            TqSegmented(
                options = options.indices.toList(),
                selected = choice,
                onSelect = onChoice,
                label = { options[it] },
                optionTag = { "opt-kfldimx-axis-choice-$it" },
                modifier = Modifier.testTag("opt-kfldimx-axis-choice")
            )
        }
    }
}

// ── Tab: VE Model ─────────────────────────────────────────────────────

@Composable
private fun VeModelTab(
    result: OptimizerCalculator.OptimizerResult,
    kfpbrkPair: Pair<TableDefinition, Map3d>?,
    kfpbrknwPair: Pair<TableDefinition, Map3d>?,
    kfurlDefinedTwice: Boolean = false,
    kfpbrkWriteStatus: BinWriteStatus = BinWriteStatus.Idle,
    onWriteKfpbrk: (Map3d) -> Unit = {}
) {
    val writeTarget = rememberWriteTarget()
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            "VE Model Corrections (KFPBRK)",
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(bottom = 4.dp)
        )
        Text(
            "These corrections assume boost is on-target (Phase 1 complete). " +
                "The suggested KFPBRK values are the original map cells multiplied by " +
                "the average (requestedLoad / actualLoad) ratio at each RPM breakpoint.",
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.padding(bottom = 8.dp)
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // Current KFPBRK
            Column(
                modifier = Modifier.weight(1f),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text("Current KFPBRK", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(bottom = 8.dp))
                if (kfpbrkPair != null) {
                    Box(modifier = Modifier.heightIn(max = 400.dp)) {
                        MapTable(map = kfpbrkPair.second, editable = false, testTagPrefix = "opt-kfpbrk-current")
                    }
                } else {
                    Text("KFPBRK is not assigned in Setup", style = MaterialTheme.typography.bodySmall)
                }
            }

            // Suggested KFPBRK
            Column(
                modifier = Modifier.weight(1f),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text("Suggested KFPBRK", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(bottom = 8.dp))
                val suggestedKfpbrk = result.kfpbrkMultipliers
                if (suggestedKfpbrk != null) {
                    Box(modifier = Modifier.heightIn(max = 400.dp)) {
                        MapTable(map = suggestedKfpbrk, editable = false, testTagPrefix = "opt-kfpbrk-suggested")
                    }
                    Spacer(Modifier.height(8.dp))
                    TqPrimaryButton(
                        text = writeTarget.writeLabel("KFPBRK"),
                        modifier = Modifier.testTag("opt-kfpbrk-write"),
                        enabled = writeTarget.isWritable,
                        onClick = { onWriteKfpbrk(suggestedKfpbrk) }
                    )
                    WriteStatusLine(kfpbrkWriteStatus, Modifier.testTag("opt-kfpbrk-write-status"))
                    WriteTargetNote(writeTarget)
                } else if (kfurlDefinedTwice) {
                    Text(
                        "No VE corrections: $KFURL_MUST_BE_ASSIGNED",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.testTag("opt-kfpbrk-suggested-reason")
                    )
                } else {
                    Text(
                        "No VE corrections available. Either KFPBRK is not assigned in Setup " +
                            "or there is insufficient data where boost was on-target.",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
        }

        Spacer(Modifier.height(16.dp))

        // KFPBRKNW section (informational)
        if (kfpbrknwPair != null) {
            Text(
                "KFPBRKNW (Variable Cam Timing Active)",
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.padding(bottom = 4.dp)
            )
            Text(
                "KFPBRKNW corrections require cam state (nw_w) in the log. " +
                    "Currently the optimizer applies corrections to KFPBRK only. " +
                    "If your vehicle has active variable cam timing, the same ratio " +
                    "approach can be applied manually to KFPBRKNW.",
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(bottom = 8.dp)
            )
            Box(modifier = Modifier.heightIn(max = 400.dp)) {
                MapTable(map = kfpbrknwPair.second, editable = false)
            }
        }
    }
}

// ── Tab: Overview (Dashboard) ──────────────────────────────────────────

@Composable
private fun OverviewTab(result: OptimizerCalculator.OptimizerResult, usesAdaptiveVe: Boolean = false) {
    Column(modifier = Modifier.fillMaxWidth()) {
        val diag = result.chainDiagnosis
        val entries = result.wotEntries

        // ── Dominant issue ───────────────────────────────────────
        // The per-link counts and the order to fix are on the Signal chain tab.
        Card(modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("Diagnosis", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(8.dp))
                val (dominantIcon, dominantTint, dominantLabel) = when (diag.dominantError) {
                    Me7Simulator.ErrorSource.TORQUE_CAPPED ->
                        Triple(Icons.Filled.Warning, MaterialTheme.colorScheme.error, "TORQUE_CAPPED — increase KFMIOP/KFMIRL")
                    Me7Simulator.ErrorSource.PSSOL_WRONG ->
                        Triple(Icons.Filled.Warning, MaterialTheme.colorScheme.error, "PSSOL_WRONG — check KFURL value")
                    Me7Simulator.ErrorSource.BOOST_SHORTFALL ->
                        Triple(Icons.Filled.Warning, MaterialTheme.colorScheme.error, if (result.suggestedMaps.kfldrl != null) "BOOST_SHORTFALL — apply KFLDRL corrections"
                            else "BOOST_SHORTFALL — check boost control and hardware")
                    Me7Simulator.ErrorSource.VE_MISMATCH ->
                        Triple(Icons.Filled.Warning, MaterialTheme.colorScheme.error, "VE_MISMATCH — apply KFPBRK corrections")
                    Me7Simulator.ErrorSource.ON_TARGET ->
                        Triple(Icons.Filled.CheckCircle, TqTheme.colors.ok, "ON TARGET")
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(imageVector = dominantIcon, contentDescription = null, tint = dominantTint,
                        modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Dominant Issue: $dominantLabel",
                        style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold)
                }

                // DS1 torque bypass info note for adaptive-VE / MED17
                if (usesAdaptiveVe && diag.torqueCappedPercent < 5.0) {
                    Spacer(Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Filled.Info,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(14.dp)
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(
                            "DS1 typically reduces KFMIOP/KFMIRL to scalar values, bypassing the torque model. " +
                                "Low torque capping is expected when using DS1.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }

        // ── Mechanical Limits ────────────────────────────────────
        Card(modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("Mechanical Limits", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(8.dp))
                val limits = result.mechanicalLimits
                if (!usesAdaptiveVe) {
                    MechLimitRow("MAF Sensor", !limits.mafMaxed, if (limits.mafMaxValue > 0) "${String.format(java.util.Locale.ROOT, "%.0f", limits.mafMaxValue)} g/s peak" else "N/A")
                    MechLimitRow("MAF Voltage", !limits.mafVoltageMaxed,
                        if (limits.mafMaxVoltage > 0) "${String.format(java.util.Locale.ROOT, "%.2f", limits.mafMaxVoltage)} V peak (5V = clipped)" else "N/A (log uhfm_w)")
                }
                MechLimitRow("Injectors", !limits.injectorMaxed, if (limits.injectorMaxDutyCycle > 0) "${String.format(java.util.Locale.ROOT, "%.0f", limits.injectorMaxDutyCycle * 100)}% max DC" else "N/A")
                MechLimitRow("Turbo", !limits.turboMaxed, if (limits.turboMaxWgdc > 0) "${String.format(java.util.Locale.ROOT, "%.0f", limits.turboMaxWgdc)}% max WGDC" else "N/A")
                MechLimitRow("MAP Sensor", !limits.mapSensorMaxed,
                    if (limits.mapSensorMaxValue > 0) "${String.format(java.util.Locale.ROOT, "%.0f", limits.mapSensorMaxValue)} mbar peak (${limits.mapSensorType})" else "N/A")
                // v4: Throttle body check
                result.throttleCheck?.let { tc ->
                    MechLimitRow("Throttle Body", !tc.restricted,
                        if (tc.restricted) "${String.format(java.util.Locale.ROOT, "%.0f", tc.avgPressureDeficit)} mbar deficit" else "OK")
                }

                // Sensor saturation details
                if (limits.sensorSaturationWarnings.isNotEmpty()) {
                    Spacer(Modifier.height(12.dp))
                    IconSubTitle(
                        Icons.Filled.Bolt,
                        "Sensor Saturation",
                        tint = MaterialTheme.colorScheme.error
                    )
                    Spacer(Modifier.height(4.dp))
                    for (sat in limits.sensorSaturationWarnings) {
                        val rpmDetail = if (sat.affectedRpmRanges.isNotEmpty()) {
                            " (${sat.affectedRpmRanges.joinToString(", ") {
                                "${it.first.toInt()}–${it.second.toInt()} RPM"
                            }})"
                        } else ""
                        Text(
                            "• ${sat.sensorName}: ${String.format(java.util.Locale.ROOT, "%.1f", sat.maxValue)} ${sat.unit} — " +
                                "${String.format(java.util.Locale.ROOT, "%.0f", sat.plateauPercent)}% at ceiling$rpmDetail",
                            style = MaterialTheme.typography.bodySmall
                        )
                        Text(
                            "  → ${sat.recommendation}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                // Data reliability warning
                if (limits.dataReliabilityCompromised) {
                    Spacer(Modifier.height(12.dp))
                    Text(limits.dataReliabilityDetail,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error)
                }
            }
        }

        // ── MED17 Unified Fueling, PFI & Rail Health ─────────────
        if (usesAdaptiveVe) {
            result.med17FuelingHealth?.let { fh ->
                Card(modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp).testTag("opt-med17-fueling-health")) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        IconSectionTitle(Icons.Filled.LocalGasStation, "MED17 Fueling, PFI & Rail Health")
                        val chips = buildList {
                            fh.activeMapSwitch?.let { add("Map Switch $it") }
                            fh.ethanolPercent?.let { add("E%.1f%%".format(java.util.Locale.ROOT, it)) }
                            fh.maxDiOnTimeMs?.let { add("Max DI %.2f ms".format(java.util.Locale.ROOT, it)) }
                            fh.meanWotPfiSharePct?.let { add("Mean WOT PFI %.1f%%".format(java.util.Locale.ROOT, it)) }
                            fh.meanWotStftPct?.let { add("WOT STFT %+.1f%%".format(java.util.Locale.ROOT, it)) }
                            fh.meanWotLambdaError?.let { add("Δλ %+.3f".format(java.util.Locale.ROOT, it)) }
                            fh.minHpfpBar?.let { minBar ->
                                val droopTxt = fh.hpfpDroopPct?.let { " (%.1f%% droop)".format(java.util.Locale.ROOT, it) } ?: ""
                                add("Min HPFP %.0f bar%s".format(java.util.Locale.ROOT, minBar, droopTxt))
                            }
                        }
                        if (chips.isNotEmpty()) {
                            Text(
                                chips.joinToString("  ·  "),
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                modifier = Modifier.testTag("opt-med17-fueling-metrics")
                            )
                        }
                        if (fh.alerts.isEmpty()) {
                            Text(
                                "DI on-time, HPFP rail pressure, and WOT fuel trims look healthy.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else {
                            fh.alerts.forEach { alert ->
                                Text(
                                    "⚠ $alert",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error
                                )
                            }
                        }
                    }
                }
            }
        }

        // ── v4: Environmental Conditions ─────────────────────────
        result.environmental?.let { env ->
            if (env.altitudeDeviation || env.tempDeviation) {
                Card(modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        IconSectionTitle(Icons.Filled.Public, "Environmental Conditions")
                        Spacer(Modifier.height(8.dp))
                        Text("Avg Barometric Pressure: ${String.format(java.util.Locale.ROOT, "%.0f", env.avgBaroPressure)} mbar")
                        Text("Estimated Altitude: ${String.format(java.util.Locale.ROOT, "%.0f", env.estimatedAltitudeM)}m / ${String.format(java.util.Locale.ROOT, "%.0f", env.estimatedAltitudeM * 3.281)}ft")
                    }
                }
            }
        }

        // ── v4: Transient Events ─────────────────────────────────
        result.transients?.let { trans ->
            if (trans.events.isNotEmpty()) {
                Card(modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        IconSectionTitle(Icons.Filled.Bolt, "Transient Events")
                        Spacer(Modifier.height(8.dp))
                        if (trans.overboostEvents > 0) {
                            Text("Overboost: ${trans.overboostEvents} event(s), ${trans.overboostSampleCount} samples")
                        }
                        if (trans.knockEvents > 0) {
                            Text("Knock Reduction: ${trans.knockEvents} event(s), ${trans.knockSampleCount} samples",
                                color = MaterialTheme.colorScheme.error)
                        }
                        for (rec in trans.recommendations) {
                            Spacer(Modifier.height(4.dp))
                            IconTextRow(Icons.Filled.Lightbulb, rec,
                                tint = MaterialTheme.colorScheme.secondary)
                        }
                    }
                }
            }
        }

        // ── v4: Safety Mode Summary ──────────────────────────────
        result.safetyModes?.let { safety ->
            if (safety.excludedSamples.isNotEmpty()) {
                Card(modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        IconSectionTitle(Icons.Filled.Security, "Safety Mode Events")
                        Spacer(Modifier.height(8.dp))
                        Text("${safety.excludedSamples.size} samples excluded from calibration:")
                        if (safety.overloadCount > 0) Text("  • Overload (DPUPS): ${safety.overloadCount} samples")
                        if (safety.fallbackCount > 0) Text("  • Fallback (B_lds): ${safety.fallbackCount} samples")
                        if (safety.regulationErrorCount > 0) Text("  • Regulation Error: ${safety.regulationErrorCount} samples")
                    }
                }
            }
        }

        // ── v4: KFURL Solver ─────────────────────────────────────
        result.kfurlSolverResult?.let { solver ->
            if (solver.errorReductionPercent > 5) {
                Card(modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        IconSectionTitle(Icons.Filled.Build, "KFURL Solver")
                        Spacer(Modifier.height(8.dp))
                        Text("Optimal KFURL (scalar): ${String.format(java.util.Locale.ROOT, "%.4f", solver.optimalKfurl)}")
                        Text("pssol RMSE: ${String.format(java.util.Locale.ROOT, "%.1f", solver.rmse)} mbar")
                        Text("Error reduction vs current: ${String.format(java.util.Locale.ROOT, "%.0f", solver.errorReductionPercent)}%")

                        // Finding 2: Show per-RPM KFURL values if available
                        solver.perRpmKfurl?.let { perRpm ->
                            if (perRpm.improvementPercent > 2) {
                                Spacer(Modifier.height(12.dp))
                                IconSubTitle(Icons.Filled.BarChart, "RPM-Dependent KFURL (Kennlinie)",
                                    modifier = Modifier.padding(top = 12.dp))
                                Text(
                                    "Per-RPM solving improves RMSE by additional ${String.format(java.util.Locale.ROOT, "%.1f", perRpm.improvementPercent)}% " +
                                        "(${String.format(java.util.Locale.ROOT, "%.1f", perRpm.scalarRmse)} → ${String.format(java.util.Locale.ROOT, "%.1f", perRpm.perRpmRmse)} mbar)",
                                    style = MaterialTheme.typography.bodySmall
                                )
                                Spacer(Modifier.height(4.dp))
                                for ((rpm, kfurl) in perRpm.rpmValues) {
                                    Text(
                                        "  ${rpm.toInt()} RPM → ${String.format(java.util.Locale.ROOT, "%.4f", kfurl)}",
                                        style = MaterialTheme.typography.bodySmall,
                                        fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // ── v4: Convergence Summary ──────────────────────────────
        result.convergenceHistory?.let { conv ->
            Card(modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
                Column(modifier = Modifier.padding(16.dp)) {
                    IconSectionTitle(Icons.Filled.Refresh, "Iterative Convergence")
                    Spacer(Modifier.height(8.dp))
                    val (convOk, convLabel) = when {
                        conv.converged -> true to "Converged in ${conv.iterationsToConverge} iterations"
                        conv.diverged -> false to "Diverged after ${conv.iterationsToConverge} iterations"
                        else -> false to "Did not converge (${conv.steps.size} iterations)"
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        StatusDot(convOk, size = 18.dp)
                        Spacer(Modifier.width(6.dp))
                        Text(convLabel, fontWeight = FontWeight.Bold)
                    }
                    Text("Final error: ${String.format(java.util.Locale.ROOT, "%.2f", conv.finalError)}")
                    if (conv.steps.size >= 2) {
                        val firstError = conv.steps.first().totalError
                        val improvement = firstError - conv.steps.last().totalError
                        val pctText = if (firstError > 0.0 && improvement.isFinite()) {
                            " (${String.format(java.util.Locale.ROOT, "%.0f", improvement / firstError * 100)}%)"
                        } else ""
                        Text("Total improvement: ${String.format(java.util.Locale.ROOT, "%.2f", improvement)}$pctText")
                    }
                }
            }
        }

        // ── Recommendations ──────────────────────────────────────
        if (diag.recommendations.isNotEmpty()) {
            Card(modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
                Column(modifier = Modifier.padding(16.dp)) {
                    IconSectionTitle(Icons.Filled.Lightbulb, "Recommended Actions")
                    Spacer(Modifier.height(8.dp))
                    diag.recommendations.forEachIndexed { _, rec ->
                        if (rec.isBlank()) {
                            Spacer(Modifier.height(4.dp))
                        } else {
                            TaggedMessageRow(rec, modifier = Modifier.padding(bottom = 6.dp))
                        }
                    }
                }
            }
        }

        // ── Log Summary ──────────────────────────────────────────
        if (entries.isNotEmpty()) {
            Card(modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("Log Summary", style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(8.dp))
                    val rpmRange = "${entries.minOf { it.rpm }.toInt()} – ${entries.maxOf { it.rpm }.toInt()}"
                    val avgPressureError = entries.map { it.requestedMap - it.actualMap }.average()
                    Text("WOT Samples: ${entries.size}")
                    Text("RPM Range: $rpmRange")
                    Text("Avg Pressure Error: ${String.format(java.util.Locale.ROOT, "%+.0f", avgPressureError)} mbar")
                    Text("Avg WGDC: ${String.format(java.util.Locale.ROOT, "%.1f", entries.map { it.wgdc }.average())}%")

                    // Show suggested map summary
                    val sm = result.suggestedMaps
                    Spacer(Modifier.height(8.dp))
                    Text("Suggested Corrections:", style = MaterialTheme.typography.titleSmall)
                    sm.kfmiop?.let { Text("  KFMIOP: ${it.cellsModified} cells modified (torque cap fix)") }
                    sm.kfmirl?.let { Text("  KFMIRL: ${it.cellsModified} cells modified (inverse of KFMIOP)") }
                    sm.kfpbrk?.let { Text("  KFPBRK: ${it.cellsModified} cells modified (avg Δ ${String.format(java.util.Locale.ROOT, "%+.1f", it.avgAbsoluteDelta)})") }
                    sm.kfldrl?.let { Text("  KFLDRL: ${it.cellsModified} cells modified (avg Δ ${String.format(java.util.Locale.ROOT, "%+.1f", it.avgAbsoluteDelta)}% WGDC)") }
                    sm.kfldimx?.let { Text("  KFLDIMX: ${it.cellsModified} cells modified") }

                    // Per-log summary table (when loading a directory)
                    if (result.logSummaries.isNotEmpty()) {
                        Spacer(Modifier.height(12.dp))
                        Text("Per-Log Breakdown (${result.logSummaries.size} files):", style = MaterialTheme.typography.titleSmall)
                        Spacer(Modifier.height(4.dp))
                        Row(modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                            Text("File", fontWeight = FontWeight.Bold, modifier = Modifier.weight(2f), style = MaterialTheme.typography.bodySmall)
                            Text("WOT", fontWeight = FontWeight.Bold, modifier = Modifier.width(50.dp), style = MaterialTheme.typography.bodySmall)
                            Text("RPM Range", fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                            Text("Avg ΔP", fontWeight = FontWeight.Bold, modifier = Modifier.width(70.dp), style = MaterialTheme.typography.bodySmall)
                        }
                        HorizontalDivider()
                        for (ls in result.logSummaries) {
                            Row(modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                                Text(ls.fileName, modifier = Modifier.weight(2f), style = MaterialTheme.typography.bodySmall)
                                Text(ls.wotSampleCount.toString(), modifier = Modifier.width(50.dp), style = MaterialTheme.typography.bodySmall)
                                Text(ls.rpmRange, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                                Text("${String.format(java.util.Locale.ROOT, "%+.0f", ls.avgPressureError)} mbar", modifier = Modifier.width(70.dp), style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            }
        }

        // ── Warnings ─────────────────────────────────────────────
        if (result.warnings.isNotEmpty()) {
            result.warnings.forEachIndexed { index, warning ->
                Card(
                    modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text("Warning ${index + 1}", style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onErrorContainer)
                        Spacer(Modifier.height(4.dp))
                        TaggedMessageRow(warning,
                            style = MaterialTheme.typography.bodyMedium,
                            textColor = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.testTag("opt-warning-$index"))
                    }
                }
            }
        }
    }
}

@Composable
private fun MechLimitRow(name: String, ok: Boolean, detail: String) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        StatusDot(ok, size = 14.dp)
        Spacer(Modifier.width(8.dp))
        Text("$name:", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium,
            modifier = Modifier.width(116.dp))
        Text(
            if (ok) "OK" else "MAXED",
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Bold,
            color = if (ok) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error,
            modifier = Modifier.width(60.dp)
        )
        Text(detail, style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun PidIndicator(label: String, triggered: Boolean, detail: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        StatusDot(!triggered, size = 20.dp)
        Spacer(Modifier.height(2.dp))
        Text(label, style = MaterialTheme.typography.labelSmall)
        Text(detail, style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

// ── Tab: Per-Link Analysis ────────────────────────────────────────────

/**
 * What sits under a selected link's chart on the Signal chain tab: the per-RPM breakpoint table and
 * the link's secondary charts (what the Per-Link tab showed besides the requested-vs-actual chart).
 */
@Composable
internal fun LinkDetails(link: SignalChain.LinkId, result: OptimizerCalculator.OptimizerResult) {
    when (link) {
        SignalChain.LinkId.BOOST -> PerLinkBoostContent(result)
        SignalChain.LinkId.VE -> PerLinkVeContent(result)
        SignalChain.LinkId.TORQUE -> PerLinkTorqueContent(result)
        SignalChain.LinkId.PLSOL -> PerLinkPlsolContent(result)
    }
}

@Composable
private fun PerLinkBoostContent(result: OptimizerCalculator.OptimizerResult) {
    Column(modifier = Modifier.fillMaxWidth()) {
        // Boost error chart
        Box(modifier = Modifier.fillMaxWidth().height(250.dp)) {
            LineChart(
                series = listOf(ChartSeries("Boost Error (mbar)", result.pressureErrors, ChartOrange, showPoints = true, showLine = false)),
                title = "Boost Error vs RPM", xAxisLabel = "RPM", yAxisLabel = "Error (mbar)"
            )
        }
        Spacer(Modifier.height(12.dp))

        // RPM breakpoint table
        PerRpmTable(
            result.perRpmAnalysis["Link 3"], "RPM", "Avg Deficit (mbar)", "Max Deficit",
            "WGDC Correction".takeIf { result.kfldrlRefusal == null }, "%"
        )

        // ── v4: PID Dynamics ──────────────────────────────────
        result.pidSimulation?.let { pidSim ->
            Spacer(Modifier.height(16.dp))
            Card(modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
                Column(modifier = Modifier.padding(16.dp)) {
                        IconSectionTitle(Icons.Filled.Tune, "PID Dynamics Analysis")
                    Spacer(Modifier.height(8.dp))

                    val diag = pidSim.diagnosis
                    // Status indicators
                    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        PidIndicator("Oscillation", diag.oscillationDetected, "${diag.oscillationCount} reversals")
                        PidIndicator("I-Term Windup", diag.windupDetected, "${String.format(java.util.Locale.ROOT, "%.0f", diag.windupDurationMs)}ms")
                        PidIndicator("Slow Convergence", diag.slowConvergence, "${String.format(java.util.Locale.ROOT, "%.0f", diag.convergenceTimeMs)}ms")
                        PidIndicator("Overshoot", diag.overshootDetected, "${String.format(java.util.Locale.ROOT, "%.0f", diag.overshootMagnitude)} mbar")
                    }

                    Text("Avg |lde|: ${String.format(java.util.Locale.ROOT, "%.0f", diag.avgAbsLde)} mbar",
                        style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 4.dp))

                    // PID recommendations
                    if (diag.recommendations.isNotEmpty()) {
                        Spacer(Modifier.height(8.dp))
                        Text("Recommendations:", style = MaterialTheme.typography.titleSmall)
                        for (rec in diag.recommendations) {
                            Text("• $rec", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(start = 8.dp, top = 2.dp))
                        }
                    }

                    // P/I/D contribution chart
                    if (pidSim.states.isNotEmpty()) {
                        Spacer(Modifier.height(12.dp))
                        val pSeries = pidSim.states.map { Pair(it.timeMs, it.ldptv) }
                        val iSeries = pidSim.states.map { Pair(it.timeMs, it.lditv) }
                        val dSeries = pidSim.states.map { Pair(it.timeMs, it.ldrdtv) }
                        Box(modifier = Modifier.fillMaxWidth().height(200.dp)) {
                            LineChart(
                                series = listOf(
                                    ChartSeries("P-Term", pSeries, ChartRed),
                                    ChartSeries("I-Term", iSeries, ChartGreen),
                                    ChartSeries("D-Term", dSeries, ChartBlue)
                                ),
                                title = "PID Contributions (% duty)",
                                xAxisLabel = "Time (ms)", yAxisLabel = "Duty %"
                            )
                        }

                        // Control deviation chart
                        Spacer(Modifier.height(12.dp))
                        val ldeSeries = pidSim.states.map { Pair(it.timeMs, it.lde) }
                        Box(modifier = Modifier.fillMaxWidth().height(200.dp)) {
                            LineChart(
                                series = listOf(ChartSeries("Control Deviation (lde)", ldeSeries, ChartOrange)),
                                title = "Control Deviation (plsol − pvdks)",
                                xAxisLabel = "Time (ms)", yAxisLabel = "lde (mbar)"
                            )
                        }

                        // Actual vs PID WGDC chart
                        Spacer(Modifier.height(12.dp))
                        val pidWgdc = pidSim.states.map { Pair(it.timeMs, it.ldtv) }
                        val actualWgdc = pidSim.states.map { Pair(it.timeMs, it.actualWgdc) }
                        Box(modifier = Modifier.fillMaxWidth().height(200.dp)) {
                            LineChart(
                                series = listOf(
                                    ChartSeries("PID Simulated", pidWgdc, ChartBlue),
                                    ChartSeries("Actual WGDC", actualWgdc, ChartRed, showPoints = true, showLine = false)
                                ),
                                title = "Simulated vs Actual WGDC",
                                xAxisLabel = "Time (ms)", yAxisLabel = "WGDC %"
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PerLinkVeContent(result: OptimizerCalculator.OptimizerResult) {
    Column(modifier = Modifier.fillMaxWidth()) {
        // KFPBRK correction factor chart
        val corrPoints = result.simulationResults
            .filter { it.kfpbrkCorrectionFactor.isFinite() && it.kfpbrkCorrectionFactor > 0 }
            .map { Pair(it.rpm, it.kfpbrkCorrectionFactor) }
        if (corrPoints.isNotEmpty()) {
            Box(modifier = Modifier.fillMaxWidth().height(300.dp)) {
                LineChart(
                    series = listOf(ChartSeries("KFPBRK Correction", corrPoints, ChartMagenta, showPoints = true, showLine = false)),
                    title = "VE Correction Factor by RPM (1.0 = perfect)", xAxisLabel = "RPM", yAxisLabel = "Correction Factor"
                )
            }
        }
        Spacer(Modifier.height(12.dp))

        PerRpmTable(result.perRpmAnalysis["Link 4"], "RPM", "Avg VE Error (%)", "Max Error", "Correction Factor", "×")
    }
}

@Composable
private fun PerLinkTorqueContent(result: OptimizerCalculator.OptimizerResult) {
    Column(modifier = Modifier.fillMaxWidth()) {
        PerRpmTable(result.perRpmAnalysis["Link 1"], "RPM", "Avg Headroom (%)", "Max Headroom", "% Capped", "%")
    }
}

@Composable
private fun PerLinkPlsolContent(result: OptimizerCalculator.OptimizerResult) {
    Column(modifier = Modifier.fillMaxWidth()) {
        PerRpmTable(result.perRpmAnalysis["Link 2"], "RPM", "Avg pssol Error (mbar)", "Max Error", "Correction (mbar)", "mbar")
    }
}

@Composable
internal fun PerRpmTable(
    analysis: List<RpmBreakpointAnalysis>?,
    col1: String, col2: String, col3: String, col4: String?, unit: String
) {
    if (analysis.isNullOrEmpty()) {
        Text("No per-RPM data available.", style = MaterialTheme.typography.bodySmall)
        return
    }

    Card(modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
        Column(modifier = Modifier.padding(12.dp)) {
            Text("Per-RPM Breakpoint Analysis", style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.height(8.dp))

            // Header row
            Row(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                Text(col1, fontWeight = FontWeight.Bold, modifier = Modifier.width(70.dp), style = MaterialTheme.typography.bodySmall)
                Text("Samples", fontWeight = FontWeight.Bold, modifier = Modifier.width(70.dp), style = MaterialTheme.typography.bodySmall)
                Text(col2, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                Text(col3, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                if (col4 != null) {
                    Text(col4, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                }
                Text("Conf.", fontWeight = FontWeight.Bold, modifier = Modifier.width(50.dp), style = MaterialTheme.typography.bodySmall)
            }
            HorizontalDivider()

            for (row in analysis) {
                Row(modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
                    Text(row.rpm.toInt().toString(), modifier = Modifier.width(70.dp), style = MaterialTheme.typography.bodySmall)
                    Text(row.sampleCount.toString(), modifier = Modifier.width(70.dp), style = MaterialTheme.typography.bodySmall)
                    Text(String.format(java.util.Locale.ROOT, "%.1f", row.avgError), modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                    Text(String.format(java.util.Locale.ROOT, "%.1f", row.maxError), modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                    if (col4 != null) {
                        Text(String.format(java.util.Locale.ROOT, "%.2f", row.correction), modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                    }
                    Box(modifier = Modifier.width(50.dp), contentAlignment = Alignment.CenterStart) {
                        ConfidenceDot(row.confidence)
                    }
                }
            }
        }
    }
}

// ── Tab: Calibration (Before / After / Delta) ─────────────────────────

@Composable
private fun CalibrationTab(
    result: OptimizerCalculator.OptimizerResult,
    kfpbrkPair: Pair<data.parser.xdf.TableDefinition, domain.math.map.Map3d>? = null,
    kfmirlPair: Pair<data.parser.xdf.TableDefinition, domain.math.map.Map3d>? = null
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        val sm = result.suggestedMaps

        if (sm.kfldrl == null && sm.kfpbrk == null && sm.kfldimx == null && sm.kfmiop == null) {
            Card(modifier = Modifier.fillMaxWidth().padding(8.dp)) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("No map corrections available.", style = MaterialTheme.typography.titleMedium)
                    Text("Assign the boost control maps in Setup.", style = MaterialTheme.typography.bodyMedium)
                }
            }
            return
        }

        sm.kfmiop?.let { MapDeltaCard(it, "Link 1: Torque Structure") }
        sm.kfmiop?.let { Spacer(Modifier.height(16.dp)) }
        sm.kfmirl?.let { MapDeltaCard(it, "Link 1: Torque Structure (Inverse)") }
        sm.kfmirl?.let { Spacer(Modifier.height(16.dp)) }
        sm.kfpbrk?.let { MapDeltaCard(it, "Link 2+4: VE Correction") }
        Spacer(Modifier.height(16.dp))
        sm.kfldrl?.let { MapDeltaCard(it, "Link 3: Boost Feedforward") }
        Spacer(Modifier.height(16.dp))
        sm.kfldimx?.let { MapDeltaCard(it, "Link 3: PID I-Term Limiter") }
    }
}

@Composable
private fun MapDeltaCard(delta: MapDelta, chainLink: String) {
    val tag = "opt-cal-${delta.mapName.lowercase()}"
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text("${delta.mapName} — $chainLink", style = MaterialTheme.typography.titleMedium)

            // Confidence summary
            Row(modifier = Modifier.padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Text("Cells modified: ${delta.cellsModified}/${delta.totalCells}", style = MaterialTheme.typography.bodySmall)
                Text("Coverage: ${String.format(java.util.Locale.ROOT, "%.0f", delta.coverage * 100)}%", style = MaterialTheme.typography.bodySmall)
                Text("Avg samples/cell: ${String.format(java.util.Locale.ROOT, "%.1f", delta.avgSamplesPerModifiedCell)}", style = MaterialTheme.typography.bodySmall)
            }

            // Current map
            Text("Current ${delta.mapName}", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 8.dp, bottom = 4.dp))
            Box(modifier = Modifier.heightIn(max = 350.dp)) {
                MapTable(map = delta.current, editable = false, testTagPrefix = "$tag-current")
            }

            // Suggested map
            Text("Suggested ${delta.mapName}", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 12.dp, bottom = 4.dp))
            Box(modifier = Modifier.heightIn(max = 350.dp)) {
                MapTable(map = delta.suggested, editable = false, testTagPrefix = "$tag-suggested")
            }

            // Delta map
            Text("Delta (Suggested − Current)", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 12.dp, bottom = 4.dp))
            Box(modifier = Modifier.heightIn(max = 350.dp)) {
                MapTable(map = delta.delta, editable = false, testTagPrefix = "$tag-delta")
            }

            // Delta percent map
            Text("Delta % Change", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 12.dp, bottom = 4.dp))
            Box(modifier = Modifier.heightIn(max = 350.dp)) {
                MapTable(map = delta.deltaPercent, editable = false, testTagPrefix = "$tag-deltapct")
            }
        }
    }
}

// ── Tab: Prediction ───────────────────────────────────────────────────

@Composable
private fun PredictionTab(result: OptimizerCalculator.OptimizerResult, usesAdaptiveVe: Boolean = false) {
    Column(modifier = Modifier.fillMaxWidth()) {
        val pred = result.prediction

        if (pred == null) {
            Card(modifier = Modifier.fillMaxWidth().padding(8.dp)) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("No prediction data available.", style = MaterialTheme.typography.titleMedium)
                    Text(
                        if (result.kfldrlRefusal != null && usesAdaptiveVe)
                            "Boost is predicted only from a KFLDRL correction, and none is offered (see Boost Control)."
                        else if (usesAdaptiveVe) "Ensure KFLDRL is configured and WOT log data has been loaded."
                        else "Ensure map corrections have been computed (KFLDRL and/or KFPBRK configured).",
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            }
            return
        }

        // ── Convergence Summary ─────────────────────────────────
        Card(modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
            Column(modifier = Modifier.padding(16.dp)) {
                    IconSectionTitle(Icons.AutoMirrored.Filled.TrendingUp, "Predicted Convergence")
                Text(
                    "Estimated ${String.format(java.util.Locale.ROOT, "%.0f", pred.convergenceImprovement)}% improvement in overall error",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(vertical = 8.dp)
                )

                // Comparison table
                Row(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                    Text("", modifier = Modifier.weight(1.5f), style = MaterialTheme.typography.bodySmall)
                    Text("Current", fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                    Text("Predicted", fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                    Text("Change", fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                }
                HorizontalDivider()
                if (!usesAdaptiveVe) {
                    PredictionRow("Avg Load Deficit", pred.currentAvgLoadDeficit, pred.predictedAvgLoadDeficit, "%")
                }
                PredictionRow("Avg Pressure Error", pred.currentAvgPressureError, pred.predictedAvgPressureError, " mbar")
            }
        }

        // ── Predicted Chain Health ───────────────────────────────
        Card(modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("Predicted Chain Health (after corrections)", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(8.dp))
                val predDiag = pred.predictedChainHealth
                ChainLinkBar("Link 1: LDRXN → rlsol", 100.0 - predDiag.torqueCappedPercent)
                if (!usesAdaptiveVe) {
                    ChainLinkBar("Link 2: rlsol → pssol", 100.0 - predDiag.pssolErrorPercent)
                }
                ChainLinkBar("Link 3: pssol → pvdks", 100.0 - predDiag.boostShortfallPercent)
                if (!usesAdaptiveVe) {
                    ChainLinkBar("Link 4: pvdks → rl_w", 100.0 - predDiag.veMismatchPercent)
                }
            }
        }

        // ── Pressure overlay chart ──────────────────────────────
        if (pred.predictedPressureSeries.isNotEmpty()) {
            Text("Pressure: Current vs Predicted vs Target", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(bottom = 4.dp))
            val requestedP = result.wotEntries.map { Pair(it.rpm, it.requestedMap) }
            val actualP = result.wotEntries.map { Pair(it.rpm, it.actualMap) }

            Box(modifier = Modifier.fillMaxWidth().height(300.dp)) {
                LineChart(
                    series = listOf(
                        ChartSeries("pssol Target", requestedP, Primary, showPoints = false, showLine = true, strokeWidth = 1.5f),
                        ChartSeries("Current pvdks", actualP, ChartRed, showPoints = true, showLine = false),
                        ChartSeries("Predicted pvdks", pred.predictedPressureSeries, ChartCyan, showPoints = true, showLine = false)
                    ),
                    title = "Boost Pressure: Current → Predicted",
                    xAxisLabel = "RPM", yAxisLabel = "Pressure (mbar)"
                )
            }
            Spacer(Modifier.height(16.dp))
        }

        // ── Load overlay chart ──────────────────────────────────
        if (pred.predictedLoadSeries.isNotEmpty()) {
            Text("Load: Current vs Predicted vs LDRXN", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(bottom = 4.dp))
            val ldrxn = if (result.simulationResults.isNotEmpty()) result.simulationResults[0].ldrxnTarget else 191.0
            val ldrxnLine = result.wotEntries.map { Pair(it.rpm, ldrxn) }
            val actualL = result.wotEntries.map { Pair(it.rpm, it.actualLoad) }

            Box(modifier = Modifier.fillMaxWidth().height(300.dp)) {
                LineChart(
                    series = listOf(
                        ChartSeries("LDRXN Target", ldrxnLine, ChartOrange, showPoints = false, showLine = true, strokeWidth = 1.5f),
                        ChartSeries("Current rl_w", actualL, ChartRed, showPoints = true, showLine = false),
                        ChartSeries("Predicted rl_w", pred.predictedLoadSeries, ChartCyan, showPoints = true, showLine = false)
                    ),
                    title = "Engine Load: Current → Predicted",
                    xAxisLabel = "RPM", yAxisLabel = "Load (%)"
                )
            }
        }
    }
}

@Composable
private fun PredictionRow(label: String, current: Double, predicted: Double, unit: String) {
    val change = predicted - current
    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
        Text(label, modifier = Modifier.weight(1.5f), style = MaterialTheme.typography.bodySmall)
        Text("${String.format(java.util.Locale.ROOT, "%.1f", current)}$unit", modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
        Text("${String.format(java.util.Locale.ROOT, "%.1f", predicted)}$unit", modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
        Text(
            "${String.format(java.util.Locale.ROOT, "%+.1f", change)}$unit",
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Bold
        )
    }
}

// ── Tab: Export ────────────────────────────────────────────────────────

// ── Tab: Pulls (v4) ───────────────────────────────────────────────────

@Composable
private fun PullsTab(result: OptimizerCalculator.OptimizerResult) {
    Column(modifier = Modifier.fillMaxWidth()) {
        val pulls = result.pulls
        val consistency = result.pullConsistency

        if (pulls.isEmpty()) {
            Card(modifier = Modifier.fillMaxWidth().padding(8.dp)) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("No WOT pulls detected.", style = MaterialTheme.typography.titleMedium)
                    Text("WOT pulls require ≥10 samples with RPM span >800.", style = MaterialTheme.typography.bodyMedium)
                }
            }
            return
        }

        // ── Pull summary ──────────────────────────────────────
        Card(modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("${pulls.size} WOT Pull(s) Detected", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(8.dp))

                val good = pulls.count { it.quality == PullSegmenter.PullQuality.GOOD }
                val noisy = pulls.count { it.quality == PullSegmenter.PullQuality.NOISY }
                val short = pulls.count { it.quality == PullSegmenter.PullQuality.SHORT }
                val incomplete = pulls.count { it.quality == PullSegmenter.PullQuality.INCOMPLETE }
                Row(horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    QualityDot(0); Text("Good: $good", style = MaterialTheme.typography.bodySmall)
                    QualityDot(1); Text("Noisy: $noisy", style = MaterialTheme.typography.bodySmall)
                    QualityDot(2); Text("Short: $short", style = MaterialTheme.typography.bodySmall)
                    QualityDot(3); Text("Incomplete: $incomplete", style = MaterialTheme.typography.bodySmall)
                }
            }
        }

        // ── Per-pull cards ────────────────────────────────────
        for (pull in pulls) {
            val qualityLevel = when (pull.quality) {
                PullSegmenter.PullQuality.GOOD -> 0
                PullSegmenter.PullQuality.NOISY -> 1
                PullSegmenter.PullQuality.SHORT -> 2
                PullSegmenter.PullQuality.INCOMPLETE -> 3
            }

            Card(modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            QualityDot(qualityLevel)
                            Spacer(Modifier.width(6.dp))
                            Text("Pull ${pull.pullIndex + 1}", style = MaterialTheme.typography.titleSmall)
                        }
                        Text("${pull.sampleCount} samples",
                            style = MaterialTheme.typography.bodySmall)
                    }
                    Spacer(Modifier.height(4.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(24.dp)
                    ) {
                        Column {
                            Text("RPM: ${String.format(java.util.Locale.ROOT, "%.0f", pull.rpmStart)} → ${String.format(java.util.Locale.ROOT, "%.0f", pull.rpmEnd)}",
                                style = MaterialTheme.typography.bodySmall)
                        }
                        Column {
                            Text("Avg ΔP: ${String.format(java.util.Locale.ROOT, "%+.0f", pull.avgPressureError)} mbar",
                                style = MaterialTheme.typography.bodySmall)
                        }
                        Column {
                            Text("Avg Load Deficit: ${String.format(java.util.Locale.ROOT, "%+.1f", pull.avgLoadDeficit)}%",
                                style = MaterialTheme.typography.bodySmall)
                        }
                    }

                    // Dominant error breakdown
                    Spacer(Modifier.height(4.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        pull.dominantErrors.forEach { (source, pct) ->
                            if (pct > 5.0) {
                                Text("${source.take(12)}: ${String.format(java.util.Locale.ROOT, "%.0f", pct)}%",
                                    style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }

                    // Consistency warning if any
                    consistency[pull.pullIndex]?.let { note ->
                        Spacer(Modifier.height(4.dp))
                        IconTextRow(Icons.Filled.Warning, note,
                            tint = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }

        // ── Convergence chart ─────────────────────────────────
        result.convergenceHistory?.let { conv ->
            Spacer(Modifier.height(16.dp))
            Card(modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("Iterative Convergence History", style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(8.dp))

                    if (conv.steps.isNotEmpty()) {
                        val convergenceSeries = conv.steps.map { Pair(it.iteration.toDouble(), it.totalError) }
                        LineChart(
                            series = listOf(ChartSeries("Total Error", convergenceSeries, ChartRed)),
                            xAxisLabel = "Iteration",
                            yAxisLabel = "Error",
                            modifier = Modifier.fillMaxWidth().height(200.dp)
                        )

                        Spacer(Modifier.height(8.dp))
                        // Convergence table
                        Row(modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                            Text("Iter", fontWeight = FontWeight.Bold, modifier = Modifier.width(40.dp), style = MaterialTheme.typography.bodySmall)
                            Text("Total Error", fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                            Text("ΔP Error", fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                            Text("Load Deficit", fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                            Text("Cells", fontWeight = FontWeight.Bold, modifier = Modifier.width(50.dp), style = MaterialTheme.typography.bodySmall)
                        }
                        HorizontalDivider()
                        for (step in conv.steps) {
                            Row(modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                                Text("${step.iteration}", modifier = Modifier.width(40.dp), style = MaterialTheme.typography.bodySmall)
                                Text(String.format(java.util.Locale.ROOT, "%.2f", step.totalError), modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                                Text(String.format(java.util.Locale.ROOT, "%.1f", step.avgPressureError), modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                                Text(String.format(java.util.Locale.ROOT, "%.1f", step.avgLoadDeficit), modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                                Text("${step.cellsModified}", modifier = Modifier.width(50.dp), style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            }
        }

        // ── KFURL Sensitivity ─────────────────────────────────
        result.kfurlSolverResult?.let { solver ->
            if (solver.sensitivityCurve.isNotEmpty()) {
                Spacer(Modifier.height(16.dp))
                Card(modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text("KFURL Sensitivity", style = MaterialTheme.typography.titleMedium)
                        Spacer(Modifier.height(8.dp))
                        Text("Optimal: ${String.format(java.util.Locale.ROOT, "%.4f", solver.optimalKfurl)} (RMSE: ${String.format(java.util.Locale.ROOT, "%.1f", solver.rmse)} mbar)")
                        Spacer(Modifier.height(8.dp))
                        LineChart(
                            series = listOf(ChartSeries("RMSE vs KFURL", solver.sensitivityCurve, ChartBlue)),
                            xAxisLabel = "KFURL",
                            yAxisLabel = "RMSE (mbar)",
                            modifier = Modifier.fillMaxWidth().height(200.dp)
                        )
                    }
                }
            }
        }
    }
}

// ── Tab: Export ───────────────────────────────────────────────────────

@Composable
private fun ExportTab(
    exportStatus: String,
    onExportXdfPatch: (File) -> Unit,
    onExportHtmlReport: (File) -> Unit
) {
    val fileChooser = LocalFileChooser.current
    Column(modifier = Modifier.fillMaxWidth()) {
        // The BIN write is on the Signal chain tab ("Changes for draft"); this tab keeps the reports.

        // ── v4: Export Options ────────────────────────────────
        Card(modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
            Column(modifier = Modifier.padding(16.dp)) {
                IconSectionTitle(Icons.Filled.Description, "Export Reports")
                Spacer(Modifier.height(12.dp))

                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    // XDF Patch Export
                    TqOutlineButton(text = "Export XDF Patch", onClick = {
                        fileChooser.save("Save XDF Patch", "MxT_corrections.xdf")?.let(onExportXdfPatch)
                    })

                    // HTML Report Export
                    TqOutlineButton(text = "Export HTML Report", onClick = {
                        fileChooser.save("Save HTML Report", "MxT_report.html")?.let(onExportHtmlReport)
                    })
                }

                if (exportStatus.isNotEmpty()) {
                    TaggedMessageRow(exportStatus, modifier = Modifier.padding(top = 8.dp).testTag("opt-export-reports-status"))
                }
            }
        }
    }
}

// ── Chain Health Bar ──────────────────────────────────────────────────

@Composable
private fun ChainLinkBar(label: String, okPercent: Double) {
    val clamped = okPercent.coerceIn(0.0, 100.0)
    val barColor = when {
        clamped >= 90 -> ChartGreen
        clamped >= 70 -> ChartOrange
        else -> ChartRed
    }
    val needsFix = clamped < 80

    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)
    ) {
        Text(
            label,
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.width(260.dp)
        )
        Box(
            modifier = Modifier
                .weight(1f)
                .height(16.dp)
                .background(MaterialTheme.colorScheme.surfaceVariant, shape = RoundedCornerShape(4.dp))
        ) {
            Box(
                modifier = Modifier
                    .fillMaxHeight()
                    .fillMaxWidth(fraction = (clamped / 100.0).toFloat())
                    .background(barColor, shape = RoundedCornerShape(4.dp))
            )
        }
        Text(
            "${String.format(java.util.Locale.ROOT, "%.0f", clamped)}% OK${if (needsFix) " ← FIX" else ""}",
            style = MaterialTheme.typography.bodySmall,
            modifier = Modifier.width(90.dp).padding(start = 8.dp),
            fontWeight = if (needsFix) FontWeight.Bold else FontWeight.Normal
        )
    }
}


// ParameterField lives in ui.components.InfoTooltip — imported above.
