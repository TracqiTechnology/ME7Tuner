package ui.screens.simulator

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import data.logs.LogVerdicts
import data.logs.StoredLog
import data.model.EcuPlatform
import data.model.StabilityLevel
import data.parser.a2l.A2lCalibrationParser
import data.parser.bin.BinParser
import data.parser.kp.KpDefinitionAdapter
import data.parser.kp.KpHintParser
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import data.preferences.bin.BinFilePreferences
import data.preferences.platform.EcuPlatformPreference
import data.preferences.primaryfueling.PrimaryFuelingPreferences
import data.profile.ProfileManager
import data.project.CurrentProject
import data.project.draft.DraftState
import data.project.draft.Drafts
import domain.model.simulator.Me7Simulator
import domain.model.simulator.plant.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import ui.components.ChartSeries
import ui.components.LineChart
import ui.components.StabilityBadge
import ui.components.parseDecimalOrNull
import ui.components.tq.Kicker
import ui.screens.logs.LogTool
import ui.screens.logs.ToolLogsBar
import ui.screens.logs.rememberToolLogs
import ui.screens.projects.ProjectType
import ui.screens.projects.projectColors
import ui.theme.TqTheme
import java.io.File
import java.util.Locale
import kotlin.math.abs

/** Selectable BIN source for Base or Candidate comparison. */
private data class BinChoice(
    val id: String,
    val label: String,
    val file: File
)

/**
 * Interactive closed-loop engine & ECU digital twin screen.
 *
 * Calibrates the car's physical turbo, VE/airflow, fueling, virtual dyno, and knock-retard
 * plant from the car's real logs, then simulates **Base vs Candidate/Draft BIN** at 50 Hz
 * before flashing.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SimulatorScreen() {
    val c = projectColors()
    val tq = TqTheme.colors

    val car by CurrentProject.car.collectAsState()
    val store by CurrentProject.store.collectAsState()
    val draftCar by Drafts.car.collectAsState()
    val draftVersion by Drafts.version.collectAsState()
    val activeBin by BinFilePreferences.file.collectAsState()
    val mapList by BinParser.mapList.collectAsState()
    val xdfDefs by XdfParser.tableDefinitions.collectAsState()
    val csvDefs by data.parser.csv.WinOlsCsvParser.definitions.collectAsState()
    val a2lDefs by A2lCalibrationParser.tableDefinitions.collectAsState()
    val kpDefs by KpHintParser.definitions.collectAsState()
    val profileVersion by ProfileManager.profileVersion.collectAsState()
    val toolLogs = rememberToolLogs(LogTool.SIMULATOR)

    val platform = car?.family ?: EcuPlatformPreference.platform
    val hack5120 = car?.hack5120 == true

    // Active TableDefinitions used to parse any revision BIN of this car (same merge order as BinParser)
    val activeDefinitions: List<TableDefinition> = remember(xdfDefs, csvDefs, a2lDefs, kpDefs) {
        BinParser.mergeDefinitions(xdfDefs, csvDefs, kpDefs, a2lDefs)
    }

    // Build list of selectable BIN revisions (all stored revisions + active Draft/Working BIN)
    val openDraft = remember(draftCar, draftVersion, activeBin) {
        draftCar?.let { (Drafts.stateOf(it) as? DraftState.Open)?.draft }
    }

    val binChoices: List<BinChoice> = remember(car, store, openDraft, activeBin, draftVersion) {
        val list = mutableListOf<BinChoice>()
        val openCar = car
        if (openCar != null) {
            if (openDraft != null && openDraft.binFile.isFile) {
                list += BinChoice(
                    id = "draft-${openDraft.number}",
                    label = "R${openDraft.number} DRAFT (from R${openDraft.parent})",
                    file = openDraft.binFile
                )
            }
            for (rev in openCar.revisions.sortedByDescending { it.number }) {
                val f = store.revisionBin(openCar.id, rev.number)
                if (f.isFile) {
                    val tag = if (rev.onTheCar) " · on car" else ""
                    val desc = rev.name.takeIf { it.isNotBlank() && !it.equals("R${rev.number}", ignoreCase = true) }
                        ?.let { " ($it)" } ?: ""
                    list += BinChoice(
                        id = "rev-${rev.number}",
                        label = "R${rev.number}$desc$tag",
                        file = f
                    )
                }
            }
        }
        if (activeBin.isFile && list.none { sameFile(it.file, activeBin) }) {
            list.add(0, BinChoice("active", activeBin.name, activeBin))
        }
        list
    }

    // Smart defaults: Candidate = Draft/Active BIN, Base = Draft's parent or onTheCar or R0
    val defaultCandidateId = remember(binChoices, openDraft, activeBin) {
        when {
            openDraft != null -> binChoices.firstOrNull { it.id == "draft-${openDraft.number}" }?.id
            activeBin.isFile -> binChoices.firstOrNull { sameFile(it.file, activeBin) }?.id
            else -> binChoices.firstOrNull()?.id
        } ?: ""
    }
    val defaultBaseId = remember(binChoices, openDraft, car, defaultCandidateId) {
        val openCar = car
        when {
            openDraft != null -> binChoices.firstOrNull { it.id == "rev-${openDraft.parent}" }?.id
            openCar != null -> {
                val onCar = openCar.revisions.firstOrNull { it.onTheCar }?.let { "rev-${it.number}" }
                if (onCar != null && onCar != defaultCandidateId && binChoices.any { it.id == onCar }) onCar
                else binChoices.lastOrNull()?.id // R0
            }
            else -> binChoices.lastOrNull()?.id
        } ?: defaultCandidateId
    }

    var selectedBaseId by remember(car?.id, defaultBaseId) { mutableStateOf(defaultBaseId) }
    var selectedCandidateId by remember(car?.id, defaultCandidateId) { mutableStateOf(defaultCandidateId) }

    val baseChoice = binChoices.firstOrNull { it.id == selectedBaseId } ?: binChoices.lastOrNull()
    val candChoice = binChoices.firstOrNull { it.id == selectedCandidateId } ?: binChoices.firstOrNull()

    // Resolve the logs that physically calibrate the Base BIN's engine plant:
    //  1) If the user explicitly customized logs via "Change logs", honor their selection.
    //  2) Otherwise prefer logs attached to the selected Base revision (the BIN that produced the pulls).
    //  3) Otherwise use ToolLogs' default revision logs if present.
    //  4) Otherwise fall back to the most recent revision <= Base (or latest overall) that has same-ECU logs,
    //     so comparing an unlogged candidate revision (e.g. R1 OTS Stage 2) against R0 calibrates automatically.
    val baseRevNumber = remember(baseChoice?.id) {
        baseChoice?.id?.removePrefix("rev-")?.toIntOrNull()
    }
    val effectiveLogs: List<StoredLog> = remember(toolLogs, baseRevNumber) {
        if (toolLogs == null) return@remember emptyList()
        if (toolLogs.customised) return@remember toolLogs.logs
        fun sameEcu(list: List<StoredLog>?): List<StoredLog> =
            list.orEmpty().filterNot { LogVerdicts.otherEcu(toolLogs.car, it.facts) }

        val fromBase = baseRevNumber?.let { sameEcu(toolLogs.available[it]) }.orEmpty()
        if (fromBase.isNotEmpty()) return@remember fromBase
        if (toolLogs.logs.isNotEmpty()) return@remember toolLogs.logs

        val candidates = toolLogs.available.entries
            .mapNotNull { (rev, list) -> sameEcu(list).takeIf { it.isNotEmpty() }?.let { rev to it } }
        val prior = baseRevNumber?.let { b ->
            candidates.filter { it.first <= b }.maxByOrNull { it.first }
        }
        (prior ?: candidates.maxByOrNull { it.first })?.second.orEmpty()
    }
    val fallbackLogRevisions: List<Int> = remember(toolLogs, effectiveLogs) {
        if (toolLogs == null || toolLogs.customised || toolLogs.logs.isNotEmpty() || effectiveLogs.isEmpty()) {
            emptyList()
        } else {
            effectiveLogs.map { it.revision }.distinct().sorted()
        }
    }

    // What-If controls
    var baroText by remember(car?.id) { mutableStateOf("") }
    var iatText by remember(car?.id) { mutableStateOf("") }
    var injRatioText by remember(car?.id) { mutableStateOf("1.00") }
    var targetLoadText by remember(car?.id) { mutableStateOf("") }
    var selectedGear by remember(car?.id) { mutableStateOf(3) }
    var ds1MapSwitchLabel by remember(car?.id) { mutableStateOf("Gasoline 0") }
    var selectedTab by remember { mutableStateOf(0) }

    // Async simulation state
    var isRunning by remember { mutableStateOf(false) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var comparison by remember { mutableStateOf<BinComparisonResult?>(null) }
    val loadRun = remember { longArrayOf(0L) }

    val logSignature = remember(toolLogs?.reloads, effectiveLogs) {
        "${toolLogs?.reloads ?: 0}#" + effectiveLogs.joinToString("|") { "${it.id}:${it.sha256}" }
    }
    val baseFileMod = baseChoice?.file?.lastModified() ?: 0L
    val candFileMod = candChoice?.file?.lastModified() ?: 0L

    LaunchedEffect(
        car?.id,
        platform,
        baseChoice?.id,
        baseFileMod,
        candChoice?.id,
        candFileMod,
        activeDefinitions.size,
        mapList.size,
        profileVersion,
        logSignature,
        baroText,
        iatText,
        injRatioText,
        targetLoadText,
        selectedGear,
        ds1MapSwitchLabel
    ) {
        val runId = ++loadRun[0]
        isRunning = true
        errorMessage = null
        try {
            val result = withContext(Dispatchers.IO) {
                val allProfiles = ProfileManager.defaultProfiles.value + ProfileManager.userProfiles.value
                val activeProfile = car?.profileName?.takeIf { it.isNotBlank() }?.let { name ->
                    allProfiles.firstOrNull { it.name == name }
                } ?: EcuCalibrationSnapshot.defaultProfileFor(platform)
                // Prefer the open car's profile displacement/cylinders so an ME7 global preference (2.7L/6-cyl)
                // never leaks into a MED17 RS3 (2.48L/5-cyl) or vice versa.
                val disp = activeProfile?.primaryFueling?.displacement?.takeIf { it in 0.5..10.0 }
                    ?: PrimaryFuelingPreferences.displacement.takeIf { it in 0.5..10.0 && car == null }
                    ?: if (platform == EcuPlatform.MED17) 2.48 else 2.7
                val cyl = activeProfile?.primaryFueling?.numCylinders?.takeIf { it in 2..16 }
                    ?: PrimaryFuelingPreferences.numCylinders.takeIf { it in 2..16 && car == null }
                    ?: if (platform == EcuPlatform.MED17) 5 else 6

                fun snapshotFor(choice: BinChoice?, fallbackLabel: String): EcuCalibrationSnapshot {
                    if (choice != null && choice.file.isFile && activeDefinitions.isNotEmpty()) {
                        if (activeBin.isFile && sameFile(choice.file, activeBin) && mapList.isNotEmpty()) {
                            return EcuCalibrationSnapshot.fromMapList(
                                mapList = mapList,
                                platform = platform,
                                label = choice.label,
                                binFile = choice.file,
                                profile = activeProfile ?: EcuCalibrationSnapshot.defaultProfileFor(platform),
                                displacementLiters = disp,
                                cylinders = cyl,
                                ds1MapSwitchLabel = ds1MapSwitchLabel,
                                hack5120 = hack5120
                            )
                        }
                        return EcuCalibrationSnapshot.fromBin(
                            binFile = choice.file,
                            definitions = activeDefinitions,
                            platform = platform,
                            label = choice.label,
                            profile = activeProfile ?: EcuCalibrationSnapshot.defaultProfileFor(platform),
                            displacementLiters = disp,
                            cylinders = cyl,
                            ds1MapSwitchLabel = ds1MapSwitchLabel,
                            hack5120 = hack5120
                        )
                    }
                    return EcuCalibrationSnapshot.fromMapList(
                        mapList = mapList,
                        platform = platform,
                        label = fallbackLabel,
                        binFile = activeBin.takeIf { it.isFile },
                        profile = activeProfile ?: EcuCalibrationSnapshot.defaultProfileFor(platform),
                        displacementLiters = disp,
                        cylinders = cyl,
                        ds1MapSwitchLabel = ds1MapSwitchLabel,
                        hack5120 = hack5120
                    )
                }

                val baseSnap = snapshotFor(baseChoice, "Base BIN")
                val candSnap = snapshotFor(candChoice, "Active BIN")

                val logFiles = effectiveLogs.map { it.file }
                val samples = if (logFiles.isNotEmpty()) {
                    PlantLogLoader.loadFiles(logFiles, platform, hack5120Fallback = hack5120)
                } else {
                    emptyList()
                }

                // If the base revision's logs ran 0% WGDC (e.g. a wastegate-spring tune with KFLDRL zeroed),
                // automatically scan prior same-ECU revisions of this car for active N75 WGDC logs so the
                // turbo boost-vs-WGDC curve is still calibrated from the car's real history.
                var supplementalTurboSamples: List<EngineLogSample> = emptyList()
                var supplementalTurboNote: String? = null
                if (toolLogs != null && !toolLogs.customised && samples.isNotEmpty()) {
                    val baseWotWgdc = samples.filter { it.isWot && it.wgdcPct.isFinite() }.map { it.wgdcPct }
                    val wgMin = baseWotWgdc.minOrNull() ?: 0.0
                    val wgMax = baseWotWgdc.maxOrNull() ?: 0.0
                    if (baseWotWgdc.isNotEmpty() && wgMax <= 15.0 && (wgMax - wgMin) < 5.0) {
                        val priorRevs = toolLogs.available.entries
                            .filter { (rev, list) -> rev != baseRevNumber && list.isNotEmpty() }
                            .sortedWith(
                                compareByDescending<Map.Entry<Int, List<StoredLog>>> { baseRevNumber != null && it.key < baseRevNumber }
                                    .thenByDescending { it.key }
                            )
                        val collected = mutableListOf<EngineLogSample>()
                        val usedRevs = mutableListOf<Int>()
                        var activeWotCount = 0
                        for ((rev, logs) in priorRevs) {
                            val sameEcuLogs = logs.filterNot { LogVerdicts.otherEcu(toolLogs.car, it.facts) }
                            val activeFiles = sameEcuLogs.map { it.file }.filter { PlantLogLoader.hasActiveWgdc(it) }
                            if (activeFiles.isEmpty()) continue
                            val loaded = PlantLogLoader.loadFiles(activeFiles.take(4), platform, hack5120Fallback = hack5120)
                            val wotWithWgdc = loaded.count { it.isWot && it.wgdcPct.isFinite() && it.wgdcPct > 20.0 }
                            if (wotWithWgdc >= 12) {
                                collected += loaded
                                usedRevs += rev
                                activeWotCount += wotWithWgdc
                            }
                            if (activeWotCount >= 220 || usedRevs.size >= 4) break
                        }
                        if (collected.isNotEmpty()) {
                            supplementalTurboSamples = collected
                            val revText = usedRevs.joinToString(", ") { "R$it" }
                            val baseLabel = baseRevNumber?.let { "R$it" } ?: "base"
                            supplementalTurboNote = "Turbo WGDC response calibrated from $revText ($baseLabel logs ran 0% WGDC)."
                        }
                    }
                }

                val plant = EnginePlantCalibrator.calibrate(
                    samples = samples,
                    baseCalibration = baseSnap,
                    supplementalTurboSamples = supplementalTurboSamples,
                    supplementalTurboSourceNote = supplementalTurboNote
                )
                val defaultCond = ClosedLoopEngineSimulator.defaultConditionsFor(plant)
                val baroVal = baroText.parseDecimalOrNull()?.takeIf { it in 650.0..1120.0 } ?: defaultCond.baroMbar
                val iatVal = iatText.parseDecimalOrNull()?.takeIf { it in -20.0..110.0 } ?: defaultCond.iatC
                val injRatio = injRatioText.parseDecimalOrNull()?.takeIf { it in 0.3..3.5 } ?: 1.0
                val targetLoadOverride = targetLoadText.parseDecimalOrNull()?.takeIf { it in 50.0..480.0 }

                val cond = defaultCond.copy(
                    baroMbar = baroVal,
                    iatC = iatVal,
                    gear = selectedGear,
                    hardwareInjectorFlowRatio = injRatio,
                    targetLoadOverridePct = targetLoadOverride
                )

                ClosedLoopEngineSimulator.compareBins(plant, baseSnap, candSnap, cond)
            }
            if (runId == loadRun[0]) {
                comparison = result
                isRunning = false
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (runId == loadRun[0]) {
                errorMessage = e.message ?: e::class.simpleName ?: "Simulation failed"
                isRunning = false
            }
        }
    }

    val scrollState = rememberScrollState()
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // ── Header + Plant Confidence ────────────────────────────────────
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        "Engine & ECU Simulator",
                        style = ProjectType.h1(),
                        color = c.text,
                        modifier = Modifier.testTag("sim-title")
                    )
                    StabilityBadge(StabilityLevel.BETA, compact = true)
                }
                Text(
                    "Beta · Log-calibrated closed-loop 50 Hz digital twin — approximate preview of Base vs Draft BIN changes; always verify with live logs after flashing.",
                    style = ProjectType.small(),
                    color = c.text2
                )
            }

            comparison?.plant?.summary?.let { sum ->
                PlantStatusBadge(sum, tq)
            }
        }

        // ── Calibration Logs Bar ─────────────────────────────────────────
        if (toolLogs != null) {
            val logFacts = comparison?.plant?.summary?.let { s ->
                if (s.totalSamples > 0) {
                    val srcPrefix = if (fallbackLogRevisions.isNotEmpty()) {
                        "Calibrated from ${fallbackLogRevisions.joinToString(", ") { "R$it" }} · "
                    } else ""
                    "$srcPrefix${s.wotPullCount} WOT pulls · ${s.wotSamples} WOT pts · ${s.fuelSamples} fuel pts"
                } else null
            }
            Surface(
                color = c.plate,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth().border(1.dp, c.border, RoundedCornerShape(10.dp))
            ) {
                Box(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                    ToolLogsBar(logs = toolLogs, facts = logFacts)
                }
            }
        }

        // ── Revision Comparison & What-If Strip ──────────────────────────
        Surface(
            color = c.plate,
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier.fillMaxWidth().border(1.dp, c.border, RoundedCornerShape(10.dp))
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    RevisionDropdown(
                        label = "BASE BIN (PLANT REFERENCE)",
                        choices = binChoices,
                        selected = baseChoice,
                        onSelect = { selectedBaseId = it.id },
                        tag = "sim-base-picker",
                        modifier = Modifier.weight(1f)
                    )
                    Text("→", style = ProjectType.title(), color = c.text2)
                    RevisionDropdown(
                        label = "CANDIDATE / DRAFT BIN",
                        choices = binChoices,
                        selected = candChoice,
                        onSelect = { selectedCandidateId = it.id },
                        tag = "sim-cand-picker",
                        modifier = Modifier.weight(1f)
                    )
                }

                HorizontalDivider(color = c.border)

                // What-If Conditions
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    itemVerticalAlignment = Alignment.CenterVertically
                ) {
                    val refBaro = comparison?.plant?.summary?.refBaroMbar ?: 1013.0
                    val refIat = comparison?.plant?.summary?.refIatC ?: 25.0
                    CompactParamField(
                        label = "Baro (mbar)",
                        value = baroText,
                        placeholder = fmt0(refBaro),
                        onValueChange = { baroText = it },
                        tag = "sim-baro-input",
                        modifier = Modifier.width(120.dp)
                    )
                    CompactParamField(
                        label = "IAT (°C)",
                        value = iatText,
                        placeholder = fmt0(refIat),
                        onValueChange = { iatText = it },
                        tag = "sim-iat-input",
                        modifier = Modifier.width(100.dp)
                    )
                    CompactParamField(
                        label = "Inj Flow Ratio",
                        value = injRatioText,
                        placeholder = "1.00",
                        onValueChange = { injRatioText = it },
                        tag = "sim-inj-ratio-input",
                        modifier = Modifier.width(120.dp)
                    )
                    CompactParamField(
                        label = "Target Load %",
                        value = targetLoadText,
                        placeholder = "From BIN",
                        onValueChange = { targetLoadText = it },
                        tag = "sim-target-load-input",
                        modifier = Modifier.width(125.dp)
                    )

                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Kicker("GEAR")
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            val gears = if (platform == EcuPlatform.MED17) listOf(2, 3, 4, 5, 6, 7) else listOf(2, 3, 4, 5, 6)
                            for (g in gears) {
                                val sel = selectedGear == g
                                Box(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .background(if (sel) tq.amber else tq.bg)
                                        .border(1.dp, if (sel) tq.amber else c.border, RoundedCornerShape(6.dp))
                                        .clickable { selectedGear = g }
                                        .padding(horizontal = 10.dp, vertical = 6.dp)
                                        .testTag("sim-gear-$g")
                                ) {
                                    Text(
                                        gearOrdinal(g),
                                        style = ProjectType.small().copy(fontWeight = FontWeight.SemiBold),
                                        color = if (sel) tq.onAccent else c.text2,
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                }
                            }
                        }
                    }

                    if (platform == EcuPlatform.MED17) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Kicker("DS1 MAP SWITCH")
                            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                for ((label, value) in listOf(
                                    "Gas 0" to "Gasoline 0",
                                    "Gas 1" to "Gasoline 1",
                                    "Gas 2" to "Gasoline 2",
                                    "Eth 0" to "Ethanol 0"
                                )) {
                                    val sel = ds1MapSwitchLabel == value
                                    Box(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(6.dp))
                                            .background(if (sel) tq.amber else tq.bg)
                                            .border(1.dp, if (sel) tq.amber else c.border, RoundedCornerShape(6.dp))
                                            .clickable { ds1MapSwitchLabel = value }
                                            .padding(horizontal = 8.dp, vertical = 6.dp)
                                            .testTag("sim-ds1-switch-${value.lowercase().replace(" ", "-")}")
                                    ) {
                                        Text(
                                            label,
                                            style = ProjectType.small().copy(fontWeight = FontWeight.SemiBold),
                                            color = if (sel) tq.onAccent else c.text2,
                                            maxLines = 1,
                                            softWrap = false
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        if (errorMessage != null) {
            Text(
                "Simulation error: $errorMessage",
                color = c.bad,
                style = ProjectType.body(),
                modifier = Modifier.testTag("sim-error")
            )
        }

        if (isRunning && comparison == null) {
            Box(Modifier.fillMaxWidth().height(200.dp), contentAlignment = Alignment.Center) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp, color = tq.amber)
                    Text("Calibrating engine plant and simulating 50 Hz WOT pull…", color = c.text2)
                }
            }
            return@Column
        }

        val cmp = comparison ?: return@Column

        // ── Changed Maps Bar ─────────────────────────────────────────────
        if (cmp.mapChanges.isNotEmpty()) {
            Surface(
                color = c.plate,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth().border(1.dp, c.border, RoundedCornerShape(10.dp)).testTag("sim-changed-maps")
            ) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Kicker("CALIBRATION DIFF (${cmp.mapChanges.size} MAP${if (cmp.mapChanges.size == 1) "" else "S"} CHANGED)")
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        for (chg in cmp.mapChanges) {
                            val sign = if (chg.maxSignedDelta >= 0) "+" else ""
                            val deltaStr = when {
                                abs(chg.maxSignedDelta) < 0.01 && chg.axesChanged -> "axes"
                                abs(chg.maxSignedDelta) < 1.0 -> String.format(Locale.ROOT, "%s%.3f%s", sign, chg.maxSignedDelta, chg.unit)
                                else -> String.format(Locale.ROOT, "%s%.1f%s", sign, chg.maxSignedDelta, chg.unit)
                            }
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(tq.violetFill)
                                    .border(1.dp, c.border, RoundedCornerShape(6.dp))
                                    .padding(horizontal = 8.dp, vertical = 4.dp)
                            ) {
                                Text(
                                    "${chg.mapName} ($deltaStr)",
                                    style = ProjectType.mono(),
                                    color = c.text
                                )
                            }
                        }
                    }
                }
            }
        }

        // ── Executive KPI Delta Strip ────────────────────────────────────
        val bm = cmp.baseResult.metrics
        val cm = cmp.candidateResult.metrics
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            KpiDeltaCard(
                title = "PEAK BOOST",
                value = "${fmt0(cm.peakBoostMbar)} mbar",
                sub = "${fmt1(cm.peakBoostPsi)} PSI (base ${fmt0(bm.peakBoostMbar)})",
                delta = fmtSigned(cm.peakBoostMbar - bm.peakBoostMbar, 0, " mbar"),
                deltaColor = if (abs(cm.peakBoostMbar - bm.peakBoostMbar) < 15.0) c.text2 else tq.amber,
                tag = "sim-kpi-boost",
                modifier = Modifier.weight(1f)
            )
            KpiDeltaCard(
                title = "PEAK LOAD",
                value = "${fmt1(cm.peakLoadPct)}%",
                sub = "Base ${fmt1(bm.peakLoadPct)}%",
                delta = fmtSigned(cm.peakLoadPct - bm.peakLoadPct, 1, "%"),
                deltaColor = if (cm.torqueCappedSteps > 0) c.bad else c.text2,
                tag = "sim-kpi-load",
                modifier = Modifier.weight(1f)
            )
            KpiDeltaCard(
                title = "VIRTUAL DYNO",
                value = "${fmt0(cm.peakPowerHp)} HP",
                sub = "${fmt0(cm.peakTorqueNm)} Nm · ${fmt2(cm.pullTimeSec)}s pull",
                delta = fmtSigned(cm.peakPowerHp - bm.peakPowerHp, 0, " HP"),
                deltaColor = when {
                    cm.peakPowerHp - bm.peakPowerHp >= 3.0 -> tq.lime
                    cm.peakPowerHp - bm.peakPowerHp <= -3.0 -> c.bad
                    else -> c.text2
                },
                tag = "sim-kpi-dyno",
                modifier = Modifier.weight(1f)
            )
            KpiDeltaCard(
                title = "FUELING (STFT)",
                value = fmtSigned(cm.meanStftPct, 1, "%"),
                sub = "Max |trim| ${fmt1(cm.maxAbsStftPct)}% · base ${fmtSigned(bm.meanStftPct, 1, "%")}",
                delta = if (cm.worstLeanLambdaError > 0.04) "LEAN +${fmt3(cm.worstLeanLambdaError)}λ" else "On target",
                deltaColor = when {
                    cm.worstLeanLambdaError > 0.04 || cm.maxAbsStftPct > 10.0 -> c.bad
                    abs(cm.meanStftPct) < abs(bm.meanStftPct) - 1.0 -> tq.lime
                    else -> tq.lime
                },
                tag = "sim-kpi-fuel",
                modifier = Modifier.weight(1f)
            )
            val highKr = cmp.knockAudit.count { it.level == KnockRiskLevel.HIGH }
            val modKr = cmp.knockAudit.count { it.level == KnockRiskLevel.MODERATE }
            KpiDeltaCard(
                title = "BOOST & KNOCK",
                value = if (highKr > 0) "$highKr HIGH KR" else "${fmt0(cm.maxOvershootMbar)} mbar OS",
                sub = "Chain: ${formatBottleneck(cm.dominantBottleneck)}",
                delta = if (highKr > 0) "$highKr high / $modKr mod cells" else "$modKr mod KR · ${cm.oscillationCount} osc",
                deltaColor = when {
                    highKr > 0 || cm.maxOvershootMbar > 150.0 -> c.bad
                    modKr > 0 || cm.maxOvershootMbar > 80.0 -> tq.amber
                    else -> tq.lime
                },
                tag = "sim-kpi-safety",
                modifier = Modifier.weight(1f)
            )
        }

        // ── Highlights / Warnings ────────────────────────────────────────
        val plantWarnings = cmp.plant.summary.warnings
        val plantNotes = cmp.plant.summary.notes
        if (cmp.highlights.isNotEmpty() || plantWarnings.isNotEmpty() || plantNotes.isNotEmpty()) {
            Surface(
                color = c.plate,
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier.fillMaxWidth().border(1.dp, c.border, RoundedCornerShape(10.dp)).testTag("sim-highlights")
            ) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Kicker("SIMULATION SUMMARY")
                    for (warn in plantWarnings) {
                        Text("⚠ $warn", style = ProjectType.body(), color = tq.amber)
                    }
                    for (note in plantNotes) {
                        Text("• $note", style = ProjectType.body(), color = Color(0xFF64B5F6))
                    }
                    for (line in cmp.highlights) {
                        val warnColor = when {
                            line.contains("warning", ignoreCase = true) || line.contains("cap detected", ignoreCase = true) -> c.bad
                            line.contains("improved", ignoreCase = true) -> tq.lime
                            else -> c.text
                        }
                        Text("• $line", style = ProjectType.body(), color = warnColor)
                    }
                }
            }
        }

        // ── 4 Analysis Tabs ──────────────────────────────────────────────
        val tabs = listOf("Boost & Load", "Fueling & Trims", "Virtual Dyno", "Timing & Knock Risk")
        PrimaryTabRow(
            selectedTabIndex = selectedTab.coerceIn(0, tabs.lastIndex),
            containerColor = c.plate,
            contentColor = tq.amber
        ) {
            tabs.forEachIndexed { idx, title ->
                Tab(
                    selected = selectedTab == idx,
                    onClick = { selectedTab = idx },
                    modifier = Modifier.testTag("sim-tab-$idx"),
                    text = {
                        Text(
                            title,
                            style = ProjectType.body().copy(
                                fontWeight = if (selectedTab == idx) FontWeight.SemiBold else FontWeight.Normal
                            ),
                            color = if (selectedTab == idx) tq.amber else c.text2
                        )
                    }
                )
            }
        }

        when (selectedTab) {
            0 -> BoostAndLoadTab(cmp)
            1 -> FuelingAndTrimsTab(cmp)
            2 -> VirtualDynoTab(cmp)
            3 -> TimingAndKnockTab(cmp)
        }
    }
}

// ── Tab 1: Boost & Load ──────────────────────────────────────────────────

@Composable
private fun BoostAndLoadTab(cmp: BinComparisonResult) {
    val c = projectColors()
    val tq = TqTheme.colors
    val base = cmp.baseResult.steps
    val cand = cmp.candidateResult.steps

    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        ChartCard("Relative Boost Pressure vs RPM (mbar)", Modifier.testTag("sim-chart-boost")) {
            LineChart(
                series = listOf(
                    ChartSeries(
                        name = "Base Boost (${cmp.baseResult.calibrationLabel})",
                        points = base.map { it.rpm to it.relativeBoostMbar },
                        color = Color(0xFF64B5F6),
                        dashed = true
                    ),
                    ChartSeries(
                        name = "Candidate Boost (${cmp.candidateResult.calibrationLabel})",
                        points = cand.map { it.rpm to it.relativeBoostMbar },
                        color = tq.amber,
                        strokeWidth = 2.6f
                    ),
                    ChartSeries(
                        name = "Candidate Target (plsol)",
                        points = cand.map { it.rpm to (it.plsolMbar - cmp.candidateResult.conditions.baroMbar).coerceAtLeast(0.0) },
                        color = tq.lime,
                        dashed = true
                    )
                ),
                xAxisLabel = "RPM",
                yAxisLabel = "Boost (mbar)"
            )
        }

        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            val wgdcTitle = if (cmp.plant.turbo.isExternalBoostControl) {
                "Wastegate Duty (0% — External/Fixed Boost) & KFLDIMX (%)"
            } else {
                "Wastegate Duty & KFLDIMX Limit (%)"
            }
            ChartCard(wgdcTitle, Modifier.weight(1f).testTag("sim-chart-wgdc")) {
                LineChart(
                    series = listOf(
                        ChartSeries("Base WGDC", base.map { it.rpm to it.wgdcPct }, Color(0xFF64B5F6), dashed = true),
                        ChartSeries("Candidate WGDC", cand.map { it.rpm to it.wgdcPct }, tq.amber, strokeWidth = 2.5f),
                        ChartSeries("KFLDIMX I-Limit", cand.map { it.rpm to it.kfldimxLimitPct }, c.bad, dashed = true)
                    ),
                    xAxisLabel = "RPM",
                    yAxisLabel = "WGDC %"
                )
            }
            ChartCard("Engine Load: Requested vs Actual (%)", Modifier.weight(1f).testTag("sim-chart-load")) {
                LineChart(
                    series = listOf(
                        ChartSeries("Base Actual Load", base.map { it.rpm to it.rlTruePct }, Color(0xFF64B5F6), dashed = true),
                        ChartSeries("Candidate Actual Load", cand.map { it.rpm to it.rlTruePct }, tq.amber, strokeWidth = 2.5f),
                        ChartSeries("Candidate rlsol", cand.map { it.rpm to it.rlsolPct }, tq.lime, dashed = true)
                    ),
                    xAxisLabel = "RPM",
                    yAxisLabel = "Load %"
                )
            }
        }

        val cm = cmp.candidateResult.metrics
        Surface(
            color = c.plate,
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier.fillMaxWidth().border(1.dp, c.border, RoundedCornerShape(10.dp))
        ) {
            Row(
                Modifier.padding(14.dp).fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text("Dominant Chain Bottleneck: ${formatBottleneck(cm.dominantBottleneck)}", style = ProjectType.body(), color = c.text)
                Text(
                    "Mean |Boost Error|: ${fmt0(cm.meanAbsBoostErrorMbar)} mbar · Max Overshoot: ${fmt0(cm.maxOvershootMbar)} mbar · I-Term Clamped: ${fmt0(cm.windupPctOfPull)}% · Oscillations: ${cm.oscillationCount}",
                    style = ProjectType.mono(),
                    color = c.text2
                )
            }
        }
    }
}

// ── Tab 2: Fueling & Trims ───────────────────────────────────────────────

@Composable
private fun FuelingAndTrimsTab(cmp: BinComparisonResult) {
    val c = projectColors()
    val tq = TqTheme.colors
    val base = cmp.baseResult.steps
    val cand = cmp.candidateResult.steps

    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        ChartCard("Predicted Short-Term Fuel Trim (STFT %) vs RPM", Modifier.testTag("sim-chart-stft")) {
            LineChart(
                series = listOf(
                    ChartSeries("0% Target", cand.map { it.rpm to 0.0 }, tq.lime, dashed = true),
                    ChartSeries("Base STFT %", base.map { it.rpm to it.predictedStftPct }, Color(0xFF64B5F6), dashed = true),
                    ChartSeries("Candidate STFT %", cand.map { it.rpm to it.predictedStftPct }, tq.amber, strokeWidth = 2.6f)
                ),
                xAxisLabel = "RPM",
                yAxisLabel = "STFT %"
            )
        }

        ChartCard("Predicted WOT Lambda (Actual vs Target lamsbg_w)", Modifier.testTag("sim-chart-lambda")) {
            LineChart(
                series = listOf(
                    ChartSeries("Target Lambda", cand.map { it.rpm to it.targetLambda }, tq.lime, dashed = true),
                    ChartSeries("Base Lambda", base.map { it.rpm to it.predictedLambda }, Color(0xFF64B5F6), dashed = true),
                    ChartSeries("Candidate Lambda", cand.map { it.rpm to it.predictedLambda }, tq.amber, strokeWidth = 2.6f)
                ),
                xAxisLabel = "RPM",
                yAxisLabel = "Lambda (λ)"
            )
        }
    }
}

// ── Tab 3: Virtual Dyno ──────────────────────────────────────────────────

@Composable
private fun VirtualDynoTab(cmp: BinComparisonResult) {
    val c = projectColors()
    val tq = TqTheme.colors
    val base = cmp.baseResult.steps
    val cand = cmp.candidateResult.steps
    val bm = cmp.baseResult.metrics
    val cm = cmp.candidateResult.metrics

    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        ChartCard("Virtual Dyno — Predicted Power (HP) & Torque (Nm) vs RPM", Modifier.testTag("sim-chart-dyno")) {
            LineChart(
                series = listOf(
                    ChartSeries("Base HP", base.map { it.rpm to it.powerHp }, Color(0xFF64B5F6), dashed = true),
                    ChartSeries("Candidate HP", cand.map { it.rpm to it.powerHp }, tq.amber, strokeWidth = 2.8f),
                    ChartSeries("Base Torque (Nm)", base.map { it.rpm to it.torqueNm }, Color(0xFF81C784), dashed = true),
                    ChartSeries("Candidate Torque (Nm)", cand.map { it.rpm to it.torqueNm }, tq.lime, strokeWidth = 2.4f)
                ),
                xAxisLabel = "RPM",
                yAxisLabel = "HP / Nm"
            )
        }

        Surface(
            color = c.plate,
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier.fillMaxWidth().border(1.dp, c.border, RoundedCornerShape(10.dp))
        ) {
            Row(
                Modifier.padding(14.dp).fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Kicker("BASE PULL (${gearOrdinal(cmp.baseResult.conditions.gear).uppercase(Locale.ROOT)} GEAR)")
                    Text(
                        "${fmt0(bm.peakPowerHp)} HP @ ${fmt0(bm.peakPowerRpm)} RPM · ${fmt0(bm.peakTorqueNm)} Nm @ ${fmt0(bm.peakTorqueRpm)} RPM · ${fmt2(bm.pullTimeSec)} s",
                        style = ProjectType.mono(),
                        color = c.text2
                    )
                }
                Column(verticalArrangement = Arrangement.spacedBy(4.dp), horizontalAlignment = Alignment.End) {
                    Kicker("CANDIDATE PULL (${gearOrdinal(cmp.candidateResult.conditions.gear).uppercase(Locale.ROOT)} GEAR)")
                    Text(
                        "${fmt0(cm.peakPowerHp)} HP @ ${fmt0(cm.peakPowerRpm)} RPM · ${fmt0(cm.peakTorqueNm)} Nm @ ${fmt0(cm.peakTorqueRpm)} RPM · ${fmt2(cm.pullTimeSec)} s (${fmtSigned(cm.pullTimeSec - bm.pullTimeSec, 2, "s")})",
                        style = ProjectType.mono(),
                        color = c.text
                    )
                }
            }
        }
    }
}

// ── Tab 4: Timing & Knock Risk ───────────────────────────────────────────

@Composable
private fun TimingAndKnockTab(cmp: BinComparisonResult) {
    val c = projectColors()
    val tq = TqTheme.colors
    val base = cmp.baseResult.steps
    val cand = cmp.candidateResult.steps

    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
        ChartCard("Ignition Advance vs RPM (°BTDC)", Modifier.testTag("sim-chart-timing")) {
            LineChart(
                series = listOf(
                    ChartSeries("KFZWOP (MBT Ref)", cand.map { it.rpm to it.optimalTimingDeg }, c.text3, dashed = true),
                    ChartSeries("Base KFZW", base.map { it.rpm to it.timingDeg }, Color(0xFF64B5F6), dashed = true),
                    ChartSeries("Candidate KFZW", cand.map { it.rpm to it.timingDeg }, tq.amber, strokeWidth = 2.6f)
                ),
                xAxisLabel = "RPM",
                yAxisLabel = "Timing (°BTDC)"
            )
        }

        Surface(
            color = c.plate,
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier.fillMaxWidth().border(1.dp, c.border, RoundedCornerShape(10.dp)).testTag("sim-knock-table")
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Kicker("KNOCK RISK AUDIT (KFZW DELTA VS LOGGED KNOCK RETARD)")
                if (cmp.knockAudit.isEmpty()) {
                    Text(
                        "No elevated knock-risk KFZW cells detected against the car's logged knock envelope.",
                        style = ProjectType.body(),
                        color = tq.lime
                    )
                } else {
                    Row(Modifier.fillMaxWidth().padding(bottom = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("RISK", style = ProjectType.mono(), color = c.text3, modifier = Modifier.width(86.dp))
                        Text("RPM", style = ProjectType.mono(), color = c.text3, modifier = Modifier.width(64.dp))
                        Text("LOAD", style = ProjectType.mono(), color = c.text3, modifier = Modifier.width(64.dp))
                        Text("TIMING", style = ProjectType.mono(), color = c.text3, modifier = Modifier.width(120.dp))
                        Text("LOG KR", style = ProjectType.mono(), color = c.text3, modifier = Modifier.width(68.dp))
                        Text("ASSESSMENT", style = ProjectType.mono(), color = c.text3, modifier = Modifier.weight(1f))
                    }
                    HorizontalDivider(color = c.border)
                    for (item in cmp.knockAudit.take(25)) {
                        val badgeColor = if (item.level == KnockRiskLevel.HIGH) c.bad else tq.amber
                        Row(
                            Modifier.fillMaxWidth().padding(vertical = 3.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                item.level.name,
                                style = ProjectType.mono().copy(fontWeight = FontWeight.Bold),
                                color = badgeColor,
                                modifier = Modifier.width(86.dp)
                            )
                            Text(fmt0(item.rpm), style = ProjectType.mono(), color = c.text, modifier = Modifier.width(64.dp))
                            Text("${fmt0(item.loadPct)}%", style = ProjectType.mono(), color = c.text, modifier = Modifier.width(64.dp))
                            Text(
                                "${fmt1(item.baseTimingDeg)}→${fmt1(item.draftTimingDeg)}° (${fmtSigned(item.timingDeltaDeg, 1, "°")})",
                                style = ProjectType.mono(),
                                color = c.text,
                                modifier = Modifier.width(120.dp)
                            )
                            Text(
                                "${fmt1(item.loggedMaxKrDeg)}°",
                                style = ProjectType.mono(),
                                color = if (item.loggedMaxKrDeg >= 1.5) c.bad else c.text2,
                                modifier = Modifier.width(68.dp)
                            )
                            Text(item.reason, style = ProjectType.small(), color = c.text2, modifier = Modifier.weight(1f))
                        }
                    }
                    if (cmp.knockAudit.size > 25) {
                        Text(
                            "Showing top 25 of ${cmp.knockAudit.size} flagged cells.",
                            style = ProjectType.small(),
                            color = c.text3
                        )
                    }
                }
            }
        }
    }
}

// ── Shared UI helpers ────────────────────────────────────────────────────

@Composable
private fun ChartCard(
    title: String,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit
) {
    val c = projectColors()
    Surface(
        color = c.plate,
        shape = RoundedCornerShape(10.dp),
        modifier = modifier.fillMaxWidth().border(1.dp, c.border, RoundedCornerShape(10.dp))
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, style = ProjectType.title(), color = c.text)
            Box(Modifier.fillMaxWidth().height(250.dp)) {
                content()
            }
        }
    }
}

@Composable
private fun PlantStatusBadge(summary: PlantCalibrationSummary, tq: ui.theme.TqColors) {
    val c = projectColors()
    val dotColor = when {
        summary.wotSamples >= 150 && summary.boostRmseMbar.isFinite() && summary.boostRmseMbar <= 150.0 -> tq.lime
        summary.wotSamples >= 40 -> tq.amber
        else -> c.text3
    }
    val rmseStr = if (summary.boostRmseMbar.isFinite()) " · Boost RMSE ${fmt0(summary.boostRmseMbar)} mbar" else ""
    val loadStr = if (summary.loadRmsePct.isFinite()) " · Load RMSE ${fmt1(summary.loadRmsePct)}%" else ""
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(c.plate)
            .border(1.dp, dotColor.copy(alpha = 0.5f), RoundedCornerShape(8.dp))
            .padding(horizontal = 12.dp, vertical = 8.dp)
            .testTag("sim-plant-status")
    ) {
        Text(
            "Plant Fit: ${summary.confidenceLabel}$rmseStr$loadStr",
            style = ProjectType.mono(),
            color = dotColor
        )
    }
}

@Composable
private fun KpiDeltaCard(
    title: String,
    value: String,
    sub: String,
    delta: String,
    deltaColor: Color,
    tag: String,
    modifier: Modifier = Modifier
) {
    val c = projectColors()
    Surface(
        color = c.plate,
        shape = RoundedCornerShape(10.dp),
        modifier = modifier.border(1.dp, c.border, RoundedCornerShape(10.dp)).testTag(tag)
    ) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Kicker(title)
            Text(
                value,
                style = ProjectType.title().copy(fontWeight = FontWeight.Bold),
                color = c.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(delta, style = ProjectType.mono().copy(fontWeight = FontWeight.SemiBold), color = deltaColor, maxLines = 1)
            Text(sub, style = ProjectType.small(), color = c.text3, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun RevisionDropdown(
    label: String,
    choices: List<BinChoice>,
    selected: BinChoice?,
    onSelect: (BinChoice) -> Unit,
    tag: String,
    modifier: Modifier = Modifier
) {
    val c = projectColors()
    var expanded by remember { mutableStateOf(false) }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Kicker(label)
        Box {
            OutlinedButton(
                onClick = { if (choices.isNotEmpty()) expanded = true },
                modifier = Modifier.fillMaxWidth().testTag(tag),
                shape = RoundedCornerShape(8.dp)
            ) {
                Text(
                    selected?.label ?: "No BIN loaded",
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    color = c.text,
                    modifier = Modifier.weight(1f)
                )
                Text("▾", color = c.text2)
            }
            DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
                for (choice in choices) {
                    DropdownMenuItem(
                        text = { Text(choice.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        onClick = {
                            onSelect(choice)
                            expanded = false
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun CompactParamField(
    label: String,
    value: String,
    placeholder: String,
    onValueChange: (String) -> Unit,
    tag: String,
    modifier: Modifier = Modifier
) {
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label, maxLines = 1) },
        placeholder = { Text(placeholder, maxLines = 1) },
        singleLine = true,
        modifier = modifier.testTag(tag),
        textStyle = ProjectType.mono()
    )
}

private fun sameFile(a: File, b: File): Boolean =
    runCatching { a.canonicalFile == b.canonicalFile }.getOrDefault(a.absolutePath == b.absolutePath)

private fun formatBottleneck(src: Me7Simulator.ErrorSource): String = when (src) {
    Me7Simulator.ErrorSource.TORQUE_CAPPED -> "Torque capped (KFMIOP/KFMIRL)"
    Me7Simulator.ErrorSource.PSSOL_WRONG -> "VE forward error (PLSOL)"
    Me7Simulator.ErrorSource.BOOST_SHORTFALL -> "Boost shortfall (KFLDRL/KFLDIMX)"
    Me7Simulator.ErrorSource.VE_MISMATCH -> "VE mismatch (KFPBRK)"
    Me7Simulator.ErrorSource.ON_TARGET -> "On target"
}

private fun fmt0(v: Double): String = if (v.isFinite()) String.format(Locale.ROOT, "%.0f", v) else "—"
private fun fmt1(v: Double): String = if (v.isFinite()) String.format(Locale.ROOT, "%.1f", v) else "—"
private fun fmt2(v: Double): String = if (v.isFinite()) String.format(Locale.ROOT, "%.2f", v) else "—"
private fun fmt3(v: Double): String = if (v.isFinite()) String.format(Locale.ROOT, "%.3f", v) else "—"
private fun fmtSigned(v: Double, decimals: Int, suffix: String = ""): String {
    if (!v.isFinite()) return "—"
    val sign = if (v >= 0.0) "+" else ""
    return String.format(Locale.ROOT, "%s%.${decimals}f%s", sign, v, suffix)
}

private fun gearOrdinal(gear: Int): String = when (gear) {
    1 -> "1st"
    2 -> "2nd"
    3 -> "3rd"
    else -> "${gear}th"
}
