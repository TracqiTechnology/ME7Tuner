package ui.screens.openloop

import data.contract.AfrLogFileContract
import data.contract.Me7LogFileContract
import data.parser.xdf.TableDefinition
import domain.math.CurveFitter
import domain.math.map.Map3d
import domain.model.airflow.AirflowEstimation
import domain.model.airflow.AirflowEstimationManager
import domain.model.mlhfm.MlhfmCurve
import domain.model.mlhfm.MlhfmFitter
import domain.model.openloopfueling.correction.OpenLoopMlhfmCorrection
import domain.model.openloopfueling.correction.OpenLoopMlhfmCorrectionManager
import domain.model.openloopfueling.util.AfrLogUtil
import domain.model.openloopfueling.util.Me7LogUtil
import domain.port.AfrLogOutcome
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot
import domain.port.OpenLoopFilterSettings
import domain.port.OpenLoopLogOutcome
import domain.session.CarSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File

/** Pure presentation data for the Open Loop Fueling chart (no Compose/color types). */
data class OpenLoopFuelingPlot(
    val desiredAfrSeries: List<Pair<String, List<Pair<Double, Double>>>> = emptyList(),
    val actualAfrSeries: List<Pair<String, List<Pair<Double, Double>>>> = emptyList()
)

/** Pure presentation data for the Open Loop Airflow chart. */
data class OpenLoopAirflowPlot(
    val measuredSeries: List<Pair<String, List<Pair<Double, Double>>>> = emptyList(),
    val estimatedSeries: List<Pair<String, List<Pair<Double, Double>>>> = emptyList()
)

/**
 * Immutable UI state rendered by [OpenLoopScreen].
 *
 * Mapped cleanly from [CarSession] domain ports so the Composable never touches
 * `OpenLoopLogParser`, `AfrLogParser`, `OpenLoopFuelingLogFilterPreferences`,
 * `MlhfmPreferences`, `BinWriter`, `ProfileManager`, or `EcuPlatformPreference`.
 */
data class OpenLoopUiState(
    val hasMlhfmCapability: Boolean = true,
    val binLoaded: Boolean = false,
    val mlhfmPair: Pair<TableDefinition, Map3d>? = null,
    val mapError: String? = null,
    val me7LogMap: Map<Me7LogFileContract.Header, List<Double>> = emptyMap(),
    val afrLogMap: Map<String, List<Double>> = emptyMap(),
    val filterSettings: OpenLoopFilterSettings = OpenLoopFilterSettings(),
    val correction: OpenLoopMlhfmCorrection? = null,
    val airflowEstimation: AirflowEstimation? = null,
    val fuelingPlot: OpenLoopFuelingPlot = OpenLoopFuelingPlot(),
    val airflowPlot: OpenLoopAirflowPlot = OpenLoopAirflowPlot(),
    val me7FileName: String? = null,
    val logProblem: String? = null,
    val afrFileName: String? = null,
    val afrProblem: String? = null,
    val selectedTab: Int = 0,
    val fitError: String? = null,
    val mlhfmWriteOutcome: BinWriteOutcome? = null,
    val correctionWriteOutcome: BinWriteOutcome? = null
) {
    val hasMap: Boolean get() = mlhfmPair != null
    val hasMe7Logs: Boolean get() = me7LogMap.isNotEmpty()
    val hasAfrLogs: Boolean get() = afrLogMap.isNotEmpty()
    val hasCorrection: Boolean get() = correction != null

    fun isTabEnabled(index: Int): Boolean = when (index) {
        0 -> true
        1 -> hasMap && hasCorrection
        2 -> hasMap && hasMe7Logs && hasAfrLogs && hasCorrection
        else -> true
    }
}

/**
 * Pure domain-to-UI mappers for Open Loop fueling and airflow charts.
 */
object OpenLoopUiMapper {

    fun mapFuelingPlot(
        me7LogMap: Map<Me7LogFileContract.Header, List<Double>>,
        afrLogMap: Map<String, List<Double>>,
        settings: OpenLoopFilterSettings
    ): OpenLoopFuelingPlot {
        val desiredSeries = mutableListOf<Pair<String, List<Pair<Double, Double>>>>()
        if (me7LogMap.isNotEmpty()) {
            val lambdaFilter: Double? = if (settings.widebandMe75Mode) null else 0.0
            val me7LogList = Me7LogUtil.findMe7Logs(
                me7LogMap,
                settings.minThrottleAngle,
                lambdaFilter,
                settings.minRpm,
                settings.minMe7Points
            )
            var count = 1
            for (log in me7LogList) {
                val requestedAfr = log[Me7LogFileContract.Header.REQUESTED_LAMBDA_HEADER] ?: continue
                val rpm = log[Me7LogFileContract.Header.RPM_COLUMN_HEADER] ?: continue
                val points = rpm.indices.map { i -> rpm[i] to requestedAfr[i] * settings.stoichAfr }
                desiredSeries.add("Desired AFR ${count++}" to points)
            }
        }

        val actualSeries = mutableListOf<Pair<String, List<Pair<Double, Double>>>>()
        if (afrLogMap.isNotEmpty()) {
            val afrLogList = AfrLogUtil.findAfrLogs(
                afrLogMap,
                settings.minThrottleAngle,
                settings.minRpm,
                settings.maxAfr,
                settings.minAfrPoints
            )
            var count = 1
            for (log in afrLogList) {
                val afr = log[AfrLogFileContract.AFR_HEADER] ?: continue
                val rpm = log[AfrLogFileContract.RPM_HEADER] ?: continue
                val points = rpm.indices.map { i -> rpm[i] to afr[i] }
                actualSeries.add("Actual AFR ${count++}" to points)
            }
        }

        return OpenLoopFuelingPlot(desiredAfrSeries = desiredSeries, actualAfrSeries = actualSeries)
    }

    fun mapAirflowPlot(airflowEstimation: AirflowEstimation?): OpenLoopAirflowPlot {
        if (airflowEstimation == null) return OpenLoopAirflowPlot()
        val measured = mutableListOf<Pair<String, List<Pair<Double, Double>>>>()
        var count = 1
        for (i in airflowEstimation.measuredAirflowGramsPerSecondLogs.indices) {
            val airflow = airflowEstimation.measuredAirflowGramsPerSecondLogs[i]
            val rpm = airflowEstimation.measuredRpmLogs[i]
            measured.add("Measured Airflow ${count++}" to rpm.indices.map { j -> rpm[j] to airflow[j] })
        }

        val estimated = mutableListOf<Pair<String, List<Pair<Double, Double>>>>()
        count = 1
        for (i in airflowEstimation.estimatedAirflowGramsPerSecondLogs.indices) {
            val airflow = airflowEstimation.estimatedAirflowGramsPerSecondLogs[i]
            val rpm = airflowEstimation.measuredRpmLogs[i]
            estimated.add("Estimated Airflow ${count++}" to rpm.indices.map { j -> rpm[j] to airflow[j] })
        }

        return OpenLoopAirflowPlot(measuredSeries = measured, estimatedSeries = estimated)
    }
}

/**
 * Presentation ViewModel for Open-Loop MLHFM calibration, scoped to a single [CarSession].
 *
 * All async ME7/AFR log parsing and correction/airflow estimation runs execute inside
 * child coroutines of [CarSession.scope] and cancel automatically on car close/switch.
 */
class OpenLoopViewModel(
    private val session: CarSession
) : Closeable {
    private val viewModelScope = CoroutineScope(
        SupervisorJob(session.scope.coroutineContext[Job]) + session.dispatchers.default
    )

    private val _uiState = MutableStateFlow(
        OpenLoopUiState(
            hasMlhfmCapability = session.ecuModule.workflow.capabilities.hasMlhfmTable,
            filterSettings = session.settings.loadOpenLoopSettings()
        )
    )
    val uiState: StateFlow<OpenLoopUiState> = _uiState.asStateFlow()

    private val filterTick = MutableStateFlow(0)
    private var calculationJob: Job? = null
    private var me7LoadJob: Job? = null
    private var afrLoadJob: Job? = null
    private var lastMe7Signature: String? = null
    private var lastAfrSignature: String? = null

    init {
        applyObservedInputs(currentInputs())
        viewModelScope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            combine(
                session.calibration.state,
                session.logs.openLoopLogs,
                session.logs.externalAfrLogs,
                session.settings.profileVersion,
                filterTick
            ) { cal, me7Logs, externalAfr, _, _ ->
                ObservedInputs(
                    binLoaded = cal.binLoaded,
                    nativeMlhfm = session.calibration.findMap(CalibrationMapSlot.MLHFM),
                    me7Logs = me7Logs,
                    externalAfrLogs = externalAfr,
                    filterSettings = session.settings.loadOpenLoopSettings()
                )
            }.collect { inputs ->
                applyObservedInputs(inputs)
            }
        }
    }

    private data class ObservedInputs(
        val binLoaded: Boolean,
        val nativeMlhfm: Pair<TableDefinition, Map3d>?,
        val me7Logs: Map<Me7LogFileContract.Header, List<Double>>,
        val externalAfrLogs: Map<String, List<Double>>,
        val filterSettings: OpenLoopFilterSettings
    )

    private fun currentInputs(): ObservedInputs = ObservedInputs(
        binLoaded = session.calibration.state.value.binLoaded,
        nativeMlhfm = session.calibration.findMap(CalibrationMapSlot.MLHFM),
        me7Logs = session.logs.openLoopLogs.value,
        externalAfrLogs = session.logs.externalAfrLogs.value,
        filterSettings = session.settings.loadOpenLoopSettings()
    )

    private fun applyObservedInputs(inputs: ObservedInputs) {
        val hasCapability = session.ecuModule.workflow.capabilities.hasMlhfmTable
        val curveResult = runCatching {
            inputs.nativeMlhfm?.let { it.first to MlhfmCurve.toColumn(it.second) }
        }
        val mlhfmPair = curveResult.getOrNull().takeIf { hasCapability }
        val mapError = curveResult.exceptionOrNull()?.message

        // Embedded wideband data belongs to this ME7 log, never to a previous load.
        val effectiveAfrLogs = if (!inputs.me7Logs[Me7LogFileContract.Header.WIDE_BAND_O2_HEADER].isNullOrEmpty()) {
            session.logs.extractEmbeddedAfr(inputs.me7Logs, inputs.filterSettings.stoichAfr)
        } else {
            inputs.externalAfrLogs
        }

        val prev = _uiState.value
        val inputsChanged = prev.mlhfmPair != mlhfmPair ||
            prev.me7LogMap !== inputs.me7Logs ||
            prev.afrLogMap != effectiveAfrLogs ||
            prev.filterSettings != inputs.filterSettings
        val shouldRecompute = inputsChanged ||
            (mlhfmPair != null && inputs.me7Logs.isNotEmpty() && effectiveAfrLogs.isNotEmpty() &&
                prev.correction == null && calculationJob?.isActive != true)

        val fuelingPlot = if (shouldRecompute ||
            (prev.fuelingPlot.desiredAfrSeries.isEmpty() && prev.fuelingPlot.actualAfrSeries.isEmpty() &&
                (inputs.me7Logs.isNotEmpty() || effectiveAfrLogs.isNotEmpty()))
        ) {
            OpenLoopUiMapper.mapFuelingPlot(inputs.me7Logs, effectiveAfrLogs, inputs.filterSettings)
        } else {
            prev.fuelingPlot
        }

        val isPostWriteBinReread = mlhfmPair != null &&
            prev.mlhfmPair?.first == mlhfmPair.first &&
            prev.me7LogMap === inputs.me7Logs &&
            inputs.me7Logs.isNotEmpty() &&
            prev.afrLogMap == effectiveAfrLogs &&
            effectiveAfrLogs.isNotEmpty() &&
            prev.filterSettings == inputs.filterSettings &&
            prev.correction != null
        val dropDerivedNow = shouldRecompute && !isPostWriteBinReread

        _uiState.update { state ->
            state.copy(
                hasMlhfmCapability = hasCapability,
                binLoaded = inputs.binLoaded,
                mlhfmPair = mlhfmPair,
                mapError = mapError,
                me7LogMap = inputs.me7Logs,
                afrLogMap = effectiveAfrLogs,
                filterSettings = inputs.filterSettings,
                fuelingPlot = fuelingPlot,
                correction = if (dropDerivedNow) null else state.correction,
                airflowEstimation = if (dropDerivedNow) null else state.airflowEstimation,
                airflowPlot = if (dropDerivedNow) OpenLoopAirflowPlot() else state.airflowPlot
            )
        }

        if (shouldRecompute) {
            recomputeCorrection(mlhfmPair, inputs.me7Logs, effectiveAfrLogs, inputs.filterSettings)
        }
    }

    private fun recomputeCorrection(
        pair: Pair<TableDefinition, Map3d>?,
        me7Logs: Map<Me7LogFileContract.Header, List<Double>>,
        afrLogs: Map<String, List<Double>>,
        settings: OpenLoopFilterSettings
    ) {
        calculationJob?.cancel()
        if (pair == null || me7Logs.isEmpty() || afrLogs.isEmpty()) {
            _uiState.update {
                it.copy(
                    correction = null,
                    airflowEstimation = null,
                    airflowPlot = OpenLoopAirflowPlot()
                )
            }
            return
        }
        calculationJob = viewModelScope.launch(session.dispatchers.default) {
            val manager = OpenLoopMlhfmCorrectionManager(
                settings.minThrottleAngle,
                settings.minRpm,
                settings.minMe7Points,
                settings.minAfrPoints,
                settings.maxAfr,
                mlofsKgH = settings.mlofsKgH,
                stoichAfr = settings.stoichAfr,
                transportLagMs = settings.transportLagMs,
                widebandMe75Mode = settings.widebandMe75Mode,
                cleanBinning = settings.cleanBinning
            )
            manager.correct(me7Logs, afrLogs, pair.second)

            val afManager = AirflowEstimationManager(
                settings.minThrottleAngle,
                settings.minRpm,
                settings.minMe7Points,
                settings.minAfrPoints,
                settings.maxAfr,
                settings.fuelInjectorSize,
                settings.numFuelInjectors,
                settings.gasolineGramsPerCubicCentimeter,
                tvubDeadTimeMs = settings.tvubDeadTimeMs,
                widebandMe75Mode = settings.widebandMe75Mode
            )
            afManager.estimate(me7Logs, afrLogs)

            ensureActive()
            val computedCorrection = manager.openLoopCorrection
            val computedAirflow = afManager.airflowEstimation
            val airflowPlot = OpenLoopUiMapper.mapAirflowPlot(computedAirflow)
            _uiState.update {
                it.copy(
                    correction = computedCorrection,
                    airflowEstimation = computedAirflow,
                    airflowPlot = airflowPlot,
                    fitError = null
                )
            }
        }
    }

    fun selectTab(index: Int) {
        _uiState.update { state ->
            if (state.isTabEnabled(index)) state.copy(selectedTab = index) else state
        }
    }

    fun setInitialTab(index: Int) {
        _uiState.update { it.copy(selectedTab = index) }
    }

    /** Synchronize the open car's ME7 open-loop log selection with this ViewModel. */
    fun onMe7ToolLogsChanged(signature: String, singleFile: File?, singleName: String?) {
        if (signature == lastMe7Signature) return
        lastMe7Signature = signature

        me7LoadJob?.cancel()
        if (singleFile == null) {
            _uiState.update { it.copy(me7FileName = null, logProblem = null, selectedTab = 0) }
            session.logs.clearOpenLoopLogs()
            return
        }

        _uiState.update { it.copy(me7FileName = singleName ?: singleFile.name, logProblem = null) }
        me7LoadJob = viewModelScope.launch {
            try {
                when (val outcome = session.logs.loadOpenLoopFile(singleFile)) {
                    is OpenLoopLogOutcome.Loaded -> {
                        ensureActive()
                        _uiState.update { it.copy(logProblem = null) }
                    }
                    is OpenLoopLogOutcome.Empty -> {
                        ensureActive()
                        _uiState.update { it.copy(logProblem = outcome.reason) }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update { it.copy(logProblem = e.message ?: e.javaClass.simpleName) }
            }
        }
    }

    /** Synchronize the open car's external wideband (Zeitronix) AFR log selection with this ViewModel. */
    fun onAfrToolLogsChanged(signature: String, singleFile: File?, singleName: String?) {
        if (signature == lastAfrSignature) return
        lastAfrSignature = signature

        afrLoadJob?.cancel()
        if (singleFile == null) {
            _uiState.update { it.copy(afrFileName = null, afrProblem = null, selectedTab = 0) }
            session.logs.clearAfrLogs()
            return
        }

        _uiState.update { it.copy(afrFileName = singleName ?: singleFile.name, afrProblem = null) }
        afrLoadJob = viewModelScope.launch {
            try {
                when (val outcome = session.logs.loadAfrFile(singleFile)) {
                    is AfrLogOutcome.Loaded -> {
                        ensureActive()
                        _uiState.update { it.copy(afrProblem = null) }
                    }
                    is AfrLogOutcome.Empty -> {
                        ensureActive()
                        _uiState.update { it.copy(afrProblem = outcome.reason) }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _uiState.update { it.copy(afrProblem = e.message ?: e.javaClass.simpleName) }
            }
        }
    }

    fun saveFilterSettings(settings: OpenLoopFilterSettings) {
        session.settings.saveOpenLoopSettings(settings)
        filterTick.update { it + 1 }
    }

    fun clearFitError() {
        _uiState.update { it.copy(fitError = null) }
    }

    fun fitPolynomial(degreeText: String, enforceMonotone: Boolean) {
        val current = _uiState.value.correction ?: return
        val parsedDegree = degreeText.toIntOrNull()
        if (parsedDegree == null) {
            _uiState.update {
                it.copy(
                    fitError = "Polynomial degree must be an integer between 1 and ${CurveFitter.MAX_POLYNOMIAL_DEGREE}."
                )
            }
            return
        }
        try {
            val fitMlhfm = MlhfmFitter.fitMlhfm(
                current.correctedMlhfm,
                parsedDegree,
                enforceMonotone = enforceMonotone,
                mlofsKgH = _uiState.value.filterSettings.mlofsKgH
            )
            _uiState.update { it.copy(correction = current.copy(fitMlhfm = fitMlhfm), fitError = null) }
        } catch (e: IllegalArgumentException) {
            _uiState.update { it.copy(fitError = e.message ?: "Invalid polynomial degree.") }
        }
    }

    fun autoFitPolynomial(degree: Int) {
        val current = _uiState.value.correction ?: return
        if (current.correctedMlhfm.yAxis.isEmpty()) return
        val fitMlhfm = MlhfmFitter.fitMlhfm(current.correctedMlhfm, degree)
        _uiState.update { it.copy(correction = current.copy(fitMlhfm = fitMlhfm), fitError = null) }
    }

    fun clearSuccessMlhfmWriteOutcome() {
        _uiState.update {
            if (it.mlhfmWriteOutcome is BinWriteOutcome.Success) it.copy(mlhfmWriteOutcome = null) else it
        }
    }

    fun clearSuccessCorrectionWriteOutcome() {
        _uiState.update {
            if (it.correctionWriteOutcome is BinWriteOutcome.Success) it.copy(correctionWriteOutcome = null) else it
        }
    }

    /** Write MLHFM from the MLHFM tab (`fitMlhfm` if non-empty, else `correctedMlhfm`). */
    fun writeFromMlhfmTab(): BinWriteOutcome {
        val current = _uiState.value.correction
        val mlhfm = current?.let { c ->
            c.fitMlhfm.let { if (it.yAxis.isNotEmpty()) it else c.correctedMlhfm }
        }
        val outcome = writeMlhfmInternal(mlhfm)
        _uiState.update { it.copy(mlhfmWriteOutcome = outcome) }
        return outcome
    }

    /** Write MLHFM from the Correction tab (`fitMlhfm`). */
    fun writeFromCorrectionTab(): BinWriteOutcome {
        val mlhfm = _uiState.value.correction?.fitMlhfm
        val outcome = writeMlhfmInternal(mlhfm)
        _uiState.update { it.copy(correctionWriteOutcome = outcome) }
        return outcome
    }

    private fun writeMlhfmInternal(mlhfm: Map3d?): BinWriteOutcome {
        val nativePair = session.calibration.findMap(CalibrationMapSlot.MLHFM)
            ?: return BinWriteOutcome.Error("MLHFM map not configured")
        if (mlhfm == null) return BinWriteOutcome.Error("No correction data available")
        val targetMap = try {
            MlhfmCurve.forWrite(mlhfm, nativePair.second)
        } catch (e: Exception) {
            return BinWriteOutcome.Error(e.message ?: e.javaClass.simpleName)
        }
        return session.binWriter.writeToDraft(nativePair.first, targetMap)
    }

    override fun close() {
        viewModelScope.cancel()
    }
}
