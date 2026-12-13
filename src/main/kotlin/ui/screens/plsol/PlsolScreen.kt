package ui.screens.plsol

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import data.contract.Me7LogFileContract
import data.contract.Med17LogFileContract
import data.model.EcuPlatform
import data.parser.me7log.Me7LogParser
import data.parser.med17log.Med17LogParser
import data.preferences.plsol.PlsolPreferences
import data.preferences.platform.EcuPlatformPreference
import data.profile.ProfileManager
import data.project.CurrentProject
import domain.model.me7.Hack5120Mode
import domain.model.optimizer.KfurlSolver
import domain.model.plsol.Airflow
import domain.model.plsol.Horsepower
import domain.model.plsol.Plsol
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ui.components.ChartSeries
import ui.components.ColumnParameterField
import ui.components.parseDecimalOrNull
import ui.components.LineChart
import ui.components.LocalFileChooser
import ui.screens.logs.LogTool
import ui.screens.logs.ToolLogsBar
import ui.screens.logs.rememberToolLogs
import ui.theme.ChartGreen
import ui.theme.ChartRed
import ui.theme.Primary
import java.io.File
import java.util.Locale

/**
 * Where the MED17 pbrints_w in use came from. SAVED is a non-default value kept from an earlier entry or log while the
 * current log has none; MISSING is the default (0), so nothing at all is in the curve.
 */
private enum class PbrintsSource { LOGGED, TYPED, SAVED, MISSING }

/** The source of a pbrints_w that is not in the current log: the default means none was ever given. */
private fun unloggedPbrintsSource(pbrints: Double) =
    if (pbrints == PlsolPreferences.DEFAULT_PBRINTS_HPA) PbrintsSource.MISSING else PbrintsSource.SAVED

/**
 * The note under the pbrints_w field and above the MED17 PLSOL chart when the value did not come from the log.
 * psrs_w = rlsol / fupsrls_w + pbrints_w (MED17 FR BGRLSOL Bild PSRS), so a missing pbrints_w lowers the whole curve
 * by its value; on stock 404E that is about 340 hPa at WOT.
 */
private fun pbrintsNote(source: PbrintsSource, pbrints: String): String {
    val used = pbrints.parseDecimalOrNull() ?: PlsolPreferences.DEFAULT_PBRINTS_HPA
    return when (source) {
        PbrintsSource.TYPED -> "pbrints_w entered by hand: using $used hPa"
        PbrintsSource.SAVED -> "pbrints_w is not in this log: using the saved $used hPa"
        else -> "pbrints_w is missing from the log: using $used hPa, so the curve reads low by about pbrints_w " +
            "(around 340 hPa at WOT on stock 404E). Log pbrints_w or enter it."
    }
}

@Composable
fun PlsolScreen(initialTab: Int = 0) {
    val profileVersion by ProfileManager.profileVersion.collectAsState()
    var barometricPressure by remember(profileVersion) { mutableStateOf(PlsolPreferences.barometricPressure.toString()) }
    var intakeAirTemp by remember(profileVersion) { mutableStateOf(PlsolPreferences.intakeAirTemperature.toString()) }
    var kfurl by remember(profileVersion) { mutableStateOf(PlsolPreferences.kfurl.toString()) }
    // MED17 only: pbrints_w (hPa), the residual-gas partial pressure psrs_w adds; 0 until a log or the user sets it.
    var pbrints by remember(profileVersion) { mutableStateOf(PlsolPreferences.pbrints.toString()) }
    // Where the pbrints_w in use came from: only a logged or a typed value is real; otherwise the curve is missing it.
    // The value is persisted, so a returning screen starts from it: a saved non-default value is not a missing one.
    var pbrintsSource by remember(profileVersion) { mutableStateOf(unloggedPbrintsSource(PlsolPreferences.pbrints)) }
    var displacement by remember(profileVersion) { mutableStateOf(PlsolPreferences.displacement.toString()) }
    var maxRpm by remember(profileVersion) { mutableStateOf(PlsolPreferences.rpm.toString()) }

    var selectedTab by remember { mutableStateOf(initialTab) }
    val tabTitles = listOf("Load", "Airflow", "Power")
    val isMed17 = remember(profileVersion) { EcuPlatformPreference.platform == EcuPlatform.MED17 }
    val openCar by CurrentProject.car.collectAsState()
    val hack5120 = !isMed17 && openCar?.hack5120 == true
    var showMbar by remember { mutableStateOf(false) }
    var showMed17Guide by remember { mutableStateOf(false) }

    // Log overlay state
    var loggedPoints by remember { mutableStateOf<List<Pair<Double, Double>>>(emptyList()) }
    var loggedPointsMbar by remember { mutableStateOf<List<Pair<Double, Double>>>(emptyList()) }
    var progressValue by remember { mutableStateOf(0) }
    var progressMax by remember { mutableStateOf(1) }
    var showProgress by remember { mutableStateOf(false) }
    var logDirName by remember { mutableStateOf("No Directory Selected") }
    // Why the last logs gave nothing (a log lacks a column), or null.
    var logProblem by remember { mutableStateOf<String?>(null) }
    var parseDiagnostics by remember { mutableStateOf<Med17LogParser.ParseDiagnostics?>(null) }

    val scope = rememberCoroutineScope()

    // Calculate all chart data
    val chartData by remember(barometricPressure, intakeAirTemp, kfurl, pbrints, displacement, maxRpm, isMed17) {
        derivedStateOf {
            val pu = barometricPressure.parseDecimalOrNull()?.takeIf { it > 0.0 } ?: PlsolPreferences.barometricPressure
            val tans = intakeAirTemp.parseDecimalOrNull()?.takeIf { it > -273.0 } ?: PlsolPreferences.intakeAirTemperature
            val kfurlVal = kfurl.parseDecimalOrNull()?.takeIf { it > 0.0 } ?: PlsolPreferences.kfurl
            val pbrintsVal = pbrints.parseDecimalOrNull() ?: PlsolPreferences.pbrints
            val dispVal = displacement.parseDecimalOrNull()?.takeIf { it > 0.0 } ?: PlsolPreferences.displacement
            val rpmVal = maxRpm.toIntOrNull()?.takeIf { it > 0 } ?: PlsolPreferences.rpm

            // MED17: psrs_w = rlsol / fupsrls_w + pbrints_w (MED17 FR BGRLSOL Bild PSRS), the fields hold the logged
            // values themselves. ME7: the KFURL slope, scaled by ftbr, with pirg, fpbrkds and vpsspls.
            val plsol = if (isMed17) Plsol.med17(kfurlVal, pbrintsVal)
            else Plsol(pu, tans, kfurlVal)

            // Pressure/Load chart: both PSI and mbar absolute
            val absolutePointsPsi = plsol.points.map { p -> Pair(p.x, p.y * 0.0145038) }
            val relativePointsPsi = plsol.points.map { p -> Pair(p.x, (p.y - pu) * 0.0145038) }
            val absolutePointsMbar = plsol.points.map { p -> Pair(p.x, p.y) }
            val relativePointsMbar = plsol.points.map { p -> Pair(p.x, p.y - pu) }

            // Airflow chart
            val airflow = Airflow(plsol.points, dispVal, rpmVal)
            val airflowPoints = airflow.points.map { p -> Pair(p.x, p.y) }

            // Horsepower chart
            val horsepower = Horsepower(airflow.points)
            val horsepowerPoints = horsepower.points.map { p -> Pair(p.x, p.y) }

            PlsolChartData(absolutePointsPsi, relativePointsPsi, absolutePointsMbar, relativePointsMbar, airflowPoints, horsepowerPoints)
        }
    }

    // Generation token so stale Dispatchers.IO parses never overwrite a newer revision or 0-log clear.
    val loadRun = remember { longArrayOf(0L) }

    // Reads exactly [files] (a directory's logs, or the revision's chosen logs) and overlays their WOT points.
    fun loadLogFiles(files: List<java.io.File>, label: String) {
        val runId = ++loadRun[0]
        logDirName = label
        logProblem = null
        showProgress = true
        progressValue = 0
        scope.launch {
            try {
            withContext(Dispatchers.IO) {
                val loadValues: List<Double>
                val pressureValues: List<Double>
                val baroValues: List<Double>
                val throttleValues: List<Double>
                var fupsrlsValues: List<Double> = emptyList()
                var pbrintsValues: List<Double> = emptyList()
                var intakeTempValues: List<Double> = emptyList()
                var problem: String? = null
                var diagnostics: Med17LogParser.ParseDiagnostics? = null

                if (isMed17) {
                    val validFiles = mutableListOf<java.io.File>()
                    val skipped = mutableListOf<Pair<String, String>>()
                    for (file in files) {
                        try {
                            Med17LogParser().parseLogFile(Med17LogParser.LogType.PLSOL, file)
                            validFiles.add(file)
                        } catch (e: Exception) {
                            skipped.add(file.name to (e.message ?: e::class.simpleName ?: "unreadable"))
                        }
                    }
                    if (validFiles.isEmpty()) {
                        problem = "No usable log data in $label: " +
                            skipped.joinToString("; ") { "${it.first}: ${it.second}" }
                        loadValues = emptyList()
                        pressureValues = emptyList()
                        baroValues = emptyList()
                        throttleValues = emptyList()
                    } else {
                        val parser = Med17LogParser()
                        val values = parser.parseLogFiles(
                            Med17LogParser.LogType.PLSOL, validFiles
                        ) { value, max ->
                            scope.launch(Dispatchers.Main) {
                                if (runId != loadRun[0]) return@launch
                                progressValue = value
                                progressMax = max
                            }
                        }
                        diagnostics = parser.lastDiagnostics
                        if (skipped.isNotEmpty()) {
                            problem = "Skipped ${skipped.size} incomplete log(s): " +
                                skipped.joinToString("; ") { "${it.first} (${it.second})" }
                        }
                        loadValues = values[Med17LogFileContract.Header.ENGINE_LOAD_HEADER] ?: emptyList()
                        pressureValues = values[Med17LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER] ?: emptyList()
                        baroValues = values[Med17LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER] ?: emptyList()
                        throttleValues = values[Med17LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER] ?: emptyList()
                        fupsrlsValues = values[Med17LogFileContract.Header.FUPSRLS_HEADER] ?: emptyList()
                        pbrintsValues = values[Med17LogFileContract.Header.PBRINTS_HEADER] ?: emptyList()
                        intakeTempValues = values[Med17LogFileContract.Header.INTAKE_TEMPERATURE_HEADER] ?: emptyList()
                    }
                } else {
                    val parser = Me7LogParser()
                    val values = parser.parseLogFiles(
                        Me7LogParser.LogType.PLSOL, files
                    ) { value, max ->
                        scope.launch(Dispatchers.Main) {
                            if (runId != loadRun[0]) return@launch
                            progressValue = value
                            progressMax = max
                        }
                    }
                    loadValues = values[Me7LogFileContract.Header.ENGINE_LOAD_HEADER] ?: emptyList()
                    pressureValues = values[Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER] ?: emptyList()
                    baroValues = values[Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER] ?: emptyList()
                    throttleValues = values[Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER] ?: emptyList()
                    // #180: a log the parser skipped for a missing column is a refusal to say, not a log of no WOT rows.
                    if (values[Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER].isNullOrEmpty()) {
                        problem = Me7LogParser.noUsableDataReason(label, parser.filesWithoutColumns)
                    }
                }

                // WOT filter: keep rows where throttle > 90%
                val wotPoints = mutableListOf<Pair<Double, Double>>()
                val wotPointsMbar = mutableListOf<Pair<Double, Double>>()
                val wotLoads = mutableListOf<Double>()
                val wotPressures = mutableListOf<Double>()
                val wotBaros = mutableListOf<Double>()
                val wotFupsrls = mutableListOf<Double>()
                val wotPbrints = mutableListOf<Double>()
                val wotIntakeTemps = mutableListOf<Double>()
                // In ME7 5120-hack mode, raw logged pressures (pvdks_w, pus_w) may be halved; scale to physical hPa.
                val baroHint5120 = !isMed17 && Hack5120Mode.detectHintFromBaro(baroValues) != null
                val pressureScale = if (!isMed17 && (hack5120 || baroHint5120) && (baroValues.isEmpty() || baroHint5120)) 2.0 else 1.0
                for (i in loadValues.indices) {
                    if (i < throttleValues.size && throttleValues[i].isFinite() && throttleValues[i] > 90.0) {
                        val load = loadValues[i]
                        if (load.isFinite() && i < pressureValues.size && pressureValues[i].isFinite()) {
                            val physPressure = pressureValues[i] * pressureScale
                            val pressurePsi = physPressure * 0.0145038
                            wotPoints.add(Pair(load, pressurePsi))
                            wotPointsMbar.add(Pair(load, physPressure))
                            wotLoads.add(load)
                            wotPressures.add(physPressure)
                        }
                        if (i < baroValues.size && baroValues[i].isFinite()) {
                            wotBaros.add(baroValues[i] * pressureScale)
                        }
                        if (i < fupsrlsValues.size && fupsrlsValues[i].isFinite()) {
                            wotFupsrls.add(fupsrlsValues[i])
                        }
                        if (i < pbrintsValues.size && pbrintsValues[i].isFinite()) {
                            wotPbrints.add(pbrintsValues[i])
                        }
                        if (i < intakeTempValues.size && intakeTempValues[i].isFinite()) {
                            wotIntakeTemps.add(intakeTempValues[i])
                        }
                    }
                }

                withContext(Dispatchers.Main) {
                    if (runId != loadRun[0]) return@withContext
                    parseDiagnostics = diagnostics
                    logProblem = problem
                    loggedPoints = wotPoints
                    loggedPointsMbar = wotPointsMbar
                    showProgress = false

                    // Auto-fill baro from mean of logged values. Like a typed value, each
                    // auto-filled one is saved, so it is still there on return. They are
                    // written with a decimal point, which is what the fields read.
                    if (wotBaros.isNotEmpty()) {
                        val meanBaro = wotBaros.average()
                        if (meanBaro.isFinite()) {
                            barometricPressure = "%.1f".format(Locale.ROOT, meanBaro)
                            PlsolPreferences.barometricPressure = barometricPressure.toDouble()
                        }
                    }

                    // Auto-fill intake temp from log data
                    if (wotIntakeTemps.isNotEmpty()) {
                        val meanTemp = wotIntakeTemps.average()
                        if (meanTemp.isFinite()) {
                            intakeAirTemp = "%.1f".format(Locale.ROOT, meanTemp)
                            PlsolPreferences.intakeAirTemperature = intakeAirTemp.toDouble()
                        }
                    }

                    // Auto-fill kfurl from log data
                    val logKfurl = if (isMed17 && wotFupsrls.isNotEmpty()) {
                        wotFupsrls.average()
                    } else if (!isMed17 && wotLoads.isNotEmpty()) {
                        KfurlSolver.solveFromActuals(wotLoads, wotPressures, wotBaros)
                    } else {
                        null
                    }
                    if (logKfurl != null && logKfurl.isFinite() && logKfurl > 0.0) {
                        kfurl = "%.4f".format(Locale.ROOT, logKfurl)
                        PlsolPreferences.kfurl = kfurl.toDouble()
                    }

                    // MED17: auto-fill pbrints_w from the WOT mean. A log without it leaves the field as it was
                    // (0 by default) and the note under the field says so.
                    if (isMed17) {
                        if (wotPbrints.isNotEmpty()) {
                            val meanPbrints = wotPbrints.average()
                            if (meanPbrints.isFinite()) {
                                pbrints = "%.1f".format(Locale.ROOT, meanPbrints)
                                PlsolPreferences.pbrints = pbrints.toDouble()
                                pbrintsSource = PbrintsSource.LOGGED
                            }
                        } else if (pbrintsSource != PbrintsSource.TYPED) {
                            pbrintsSource = unloggedPbrintsSource(
                                pbrints.parseDecimalOrNull() ?: PlsolPreferences.DEFAULT_PBRINTS_HPA
                            )
                        }
                    }
                }
            }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    if (runId == loadRun[0]) {
                        logProblem = e.message ?: e::class.simpleName ?: "Failed to read logs"
                        showProgress = false
                    }
                }
            } finally {
                withContext(Dispatchers.Main) {
                    if (runId == loadRun[0]) showProgress = false
                }
            }
        }
    }

    // The open car's logs: its revision's logs are read as soon as the tab opens (or 5120 mode changes).
    val toolLogs = rememberToolLogs(LogTool.PLSOL)
    val logSignature = toolLogs?.signature
    LaunchedEffect(logSignature, hack5120) {
        val logs = toolLogs ?: return@LaunchedEffect
        if (logs.logs.isEmpty()) {
            loadRun[0]++
            loggedPoints = emptyList()
            loggedPointsMbar = emptyList()
            logProblem = null
            parseDiagnostics = null
            logDirName = "No Directory Selected"
            showProgress = false
            return@LaunchedEffect
        }
        loadLogFiles(logs.files, logs.label)
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // Log loading row
        Surface(
            tonalElevation = 1.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                toolLogs?.let { ToolLogsBar(it) }
                if (hack5120) {
                    Surface(
                        color = MaterialTheme.colorScheme.secondaryContainer,
                        shape = MaterialTheme.shapes.extraSmall,
                        modifier = Modifier.testTag("plsol-5120-badge")
                    ) {
                        Text(
                            text = "5120 Mode (2× pressure scaling)",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                        )
                    }
                }
                if (showProgress) {
                    LinearProgressIndicator(
                        progress = { if (progressMax > 0) progressValue.toFloat() / progressMax.toFloat() else 0f },
                        modifier = Modifier.width(200.dp).height(6.dp)
                    )
                }
                parseDiagnostics?.let { diag ->
                    if (diag.missingHeaders.isNotEmpty()) {
                        Spacer(modifier = Modifier.width(12.dp))
                        Text(
                            text = "⚠ ${diag.missingHeaders.size} missing header(s)",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }
            }
        }

        logProblem?.let {
            Text(
                it,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp).testTag("plsol-log-problem")
            )
        }

        // Missing header diagnostics detail
        parseDiagnostics?.let { diag ->
            if (diag.missingHeaders.isNotEmpty()) {
                Surface(tonalElevation = 2.dp, modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
                        Text("Log Header Diagnostics", style = MaterialTheme.typography.labelMedium)
                        Text(
                            "Matched: ${diag.matchedHeaders.size} | Missing: ${diag.missingHeaders.size} | Rows: ${diag.totalRows}",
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

        // Charts area with tabs
        Column(modifier = Modifier.weight(1f)) {
            Surface(
                color = MaterialTheme.colorScheme.surface,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    PrimaryScrollableTabRow(
                        selectedTabIndex = selectedTab,
                        containerColor = androidx.compose.ui.graphics.Color.Transparent,
                        modifier = Modifier.weight(1f)
                    ) {
                        tabTitles.forEachIndexed { index, title ->
                            Tab(
                                selected = selectedTab == index,
                                onClick = { selectedTab = index },
                                text = { Text(title) }
                            )
                        }
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(horizontal = 12.dp)
                    ) {
                        if (isMed17) {
                            FilterChip(
                                selected = showMed17Guide,
                                onClick = { showMed17Guide = !showMed17Guide },
                                label = { Text(if (showMed17Guide) "Hide Guide" else "MED17 Guide") },
                                modifier = Modifier.padding(end = 8.dp).testTag("plsol-med17-guide-toggle")
                            )
                        }
                        Text(
                            text = if (showMbar) "mbar" else "PSI",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Switch(
                            checked = showMbar,
                            onCheckedChange = { showMbar = it }
                        )
                    }
                }
            }
            if (isMed17 && showMed17Guide) {
                Surface(
                    tonalElevation = 1.dp,
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp)
                        .testTag("plsol-med17-guide-body")
                ) {
                    Text(
                        "MED17 PLSOL Guide: On MED17, the ECU computes target manifold pressure via " +
                            "psrs_w = rl / fupsrls_w + pbrints_w. Use this tab to verify your car's logged VE slope " +
                            "(fupsrls_w) and residual gas pressure (pbrints_w) against actual psrg_w boost — the logged " +
                            "values automatically feed KFLMIOP's MED17 PLSOL pressure model.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.padding(10.dp)
                    )
                }
            }

            Box(modifier = Modifier.fillMaxSize().padding(8.dp)) {
                when (selectedTab) {
                    0 -> {
                        val absPoints = if (showMbar) chartData.absolutePointsMbar else chartData.absolutePoints
                        val relPoints = if (showMbar) chartData.relativePointsMbar else chartData.relativePoints
                        val unitLabel = if (showMbar) "mbar" else "PSI"
                        val series = mutableListOf(
                            ChartSeries(
                                name = "Requested Absolute",
                                points = absPoints,
                                color = Primary
                            ),
                            ChartSeries(
                                name = "Requested Relative (Boost)",
                                points = relPoints,
                                color = ChartRed
                            )
                        )
                        val activeLogPoints = if (showMbar) loggedPointsMbar else loggedPoints
                        if (activeLogPoints.isNotEmpty()) {
                            series.add(
                                ChartSeries(
                                    name = "Logged (WOT)",
                                    points = activeLogPoints,
                                    color = ChartGreen,
                                    showLine = false,
                                    showPoints = true
                                )
                            )
                        }
                        Column(modifier = Modifier.fillMaxSize()) {
                            if (isMed17 && pbrintsSource != PbrintsSource.LOGGED) {
                                Text(
                                    text = pbrintsNote(pbrintsSource, pbrints),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.error.takeIf { pbrintsSource == PbrintsSource.MISSING }
                                        ?: MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(bottom = 4.dp).testTag("plsol-pbrints-chart-note")
                                )
                            }
                            LineChart(
                                series = series,
                                title = "PLSOL",
                                xAxisLabel = "Requested Load",
                                yAxisLabel = unitLabel,
                                modifier = Modifier.fillMaxWidth().weight(1f)
                            )
                        }
                    }
                    1 -> {
                        LineChart(
                            series = listOf(
                                ChartSeries(
                                    name = "Airflow",
                                    points = chartData.airflowPoints,
                                    color = Primary
                                )
                            ),
                            title = "Airflow",
                            xAxisLabel = "Requested Load",
                            yAxisLabel = "g/sec"
                        )
                    }
                    2 -> {
                        LineChart(
                            series = listOf(
                                ChartSeries(
                                    name = "Horsepower",
                                    points = chartData.horsepowerPoints,
                                    color = Primary
                                )
                            ),
                            title = "Horsepower",
                            xAxisLabel = "Requested Load",
                            yAxisLabel = "bhp"
                        )
                    }
                }
            }
        }

        // Constants panel at bottom
        Surface(
            tonalElevation = 1.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    ColumnParameterField(
                        label = "Barometric Pressure",
                        value = barometricPressure,
                        unit = "mbar",
                        tooltip = "Ambient atmospheric pressure. Standard sea level = 1013 mbar. Used as the base reference for all boost/load calculations.",
                        onValueChange = {
                            barometricPressure = it
                            it.parseDecimalOrNull()?.takeIf { v -> v > 0.0 }?.let { v ->
                                PlsolPreferences.barometricPressure = v
                            }
                        },
                        modifier = Modifier.weight(1f)
                    )
                    ColumnParameterField(
                        label = "Intake Air Temperature",
                        value = intakeAirTemp,
                        unit = "C",
                        tooltip = if (isMed17)
                            "Logged charge air temperature (°C) for reference. On MED17, fupsrls_w already incorporates intake air temperature; the psrs_w curve uses fupsrls_w and pbrints_w directly."
                        else
                            "Charge air temperature entering the manifold (°C). Affects air density and VE calculations. Typical ambient = 20°C.",
                        onValueChange = {
                            intakeAirTemp = it
                            it.parseDecimalOrNull()?.takeIf { v -> v > -273.0 }?.let { v ->
                                PlsolPreferences.intakeAirTemperature = v
                            }
                        },
                        modifier = Modifier.weight(1f)
                    )
                    ColumnParameterField(
                        label = if (isMed17) "fupsrls_w (≈KFURL)" else "KFURL",
                        value = kfurl,
                        unit = "%/hPa",
                        tooltip = if (isMed17)
                            "MED17 pressure→load conversion slope fupsrls_w (%/hPa, temperature-compensated). Computed and adapted at runtime; auto-filled from WOT log mean."
                        else
                            "Volumetric Efficiency slope constant from the KFURL map (%/hPa). Scales how much load (%) the ECU calculates per hPa of manifold pressure.",
                        onValueChange = {
                            kfurl = it
                            it.parseDecimalOrNull()?.takeIf { v -> v > 0.0 }?.let { v ->
                                PlsolPreferences.kfurl = v
                            }
                        },
                        modifier = Modifier.weight(1f)
                    )
                    if (isMed17) {
                        ColumnParameterField(
                            label = "pbrints_w",
                            value = pbrints,
                            unit = "hPa",
                            tooltip = "MED17 target residual-gas partial pressure (BGLWM pbrints_w). The MED17 setpoint is psrs_w = rlsol / fupsrls_w + pbrints_w (BGRLSOL, Bild PSRS), so this offsets the whole curve. Filled from the WOT mean of the logged pbrints_w.",
                            onValueChange = {
                                pbrints = it
                                pbrintsSource = PbrintsSource.TYPED
                                it.parseDecimalOrNull()?.let { v ->
                                    PlsolPreferences.pbrints = v
                                }
                            },
                            modifier = Modifier.weight(1f)
                        )
                    }
                    ColumnParameterField(
                        label = "Displacement",
                        value = displacement,
                        unit = "L",
                        tooltip = "Engine total swept displacement in litres. Used to compute theoretical airflow and horsepower estimates.",
                        onValueChange = {
                            displacement = it
                            it.parseDecimalOrNull()?.takeIf { v -> v > 0.0 }?.let { v ->
                                PlsolPreferences.displacement = v
                            }
                        },
                        modifier = Modifier.weight(1f)
                    )
                    ColumnParameterField(
                        label = "RPM",
                        value = maxRpm,
                        unit = "",
                        tooltip = "Maximum RPM used as the upper limit for the airflow and horsepower chart simulations.",
                        onValueChange = {
                            maxRpm = it
                            it.toIntOrNull()?.takeIf { v -> v > 0 }?.let { v ->
                                PlsolPreferences.rpm = v
                            }
                        },
                        modifier = Modifier.weight(1f)
                    )
                }
                if (isMed17 && pbrintsSource != PbrintsSource.LOGGED) {
                    Text(
                        text = pbrintsNote(pbrintsSource, pbrints),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("plsol-pbrints-note")
                    )
                }
            }
        }
    }
}

// ColumnParameterField used here is defined in ui.components.InfoTooltip

private data class PlsolChartData(
    val absolutePoints: List<Pair<Double, Double>>,
    val relativePoints: List<Pair<Double, Double>>,
    val absolutePointsMbar: List<Pair<Double, Double>>,
    val relativePointsMbar: List<Pair<Double, Double>>,
    val airflowPoints: List<Pair<Double, Double>>,
    val horsepowerPoints: List<Pair<Double, Double>>
)
