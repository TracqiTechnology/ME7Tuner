package data.adapter

import data.contract.Me7LogFileContract
import data.preferences.closedloopfueling.ClosedLoopFuelingLogPreferences
import data.preferences.dualinjection.DualInjectionPreferences
import data.preferences.fueltrim.FuelTrimPreferences
import data.preferences.kfmiop.KfmiopPreferences
import data.preferences.openloopfueling.OpenLoopFuelingLogFilterPreferences
import data.preferences.optimizer.OptimizerPreferences
import data.preferences.plsol.PlsolPreferences
import data.preferences.primaryfueling.PrimaryFuelingPreferences
import data.profile.ProfileManager
import data.project.CurrentProject
import domain.model.fueltrim.FuelTrimSettings
import domain.port.CarSettingsRepository
import domain.port.ClosedLoopFilterSettings
import domain.port.DualInjectionSettings
import domain.port.KfmiopSettings
import domain.port.OpenLoopFilterSettings
import domain.port.OptimizerSettings
import domain.port.PlsolModelSettings
import domain.port.PlsolSettings
import domain.port.PrimaryFuelingSettings
import domain.port.WdkugdnLogHeaders
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.Closeable

/**
 * Production [CarSettingsRepository] adapter mapping `java.util.prefs`-backed preference
 * singletons ([ClosedLoopFuelingLogPreferences], [OpenLoopFuelingLogFilterPreferences],
 * [FuelTrimPreferences], [KfmiopPreferences], [PlsolPreferences], [ProfileManager])
 * to immutable domain value objects.
 */
class PreferencesCarSettingsRepository : CarSettingsRepository, Closeable {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    override val profileVersion: StateFlow<Int> = ProfileManager.profileVersion

    private var standaloneHack5120: Boolean = false
    private val _hack5120 = MutableStateFlow(CurrentProject.car.value?.hack5120 ?: standaloneHack5120)
    override val hack5120: StateFlow<Boolean> = _hack5120.asStateFlow()

    private val _wdkugdnLogHeaders = MutableStateFlow(readWdkugdnLogHeaders())
    override val wdkugdnLogHeaders: StateFlow<WdkugdnLogHeaders> = _wdkugdnLogHeaders.asStateFlow()

    private val _closedLoopSettings = MutableStateFlow(readClosedLoopPrefs())
    override val closedLoopSettings: StateFlow<ClosedLoopFilterSettings> = _closedLoopSettings.asStateFlow()

    private val _openLoopSettings = MutableStateFlow(readOpenLoopPrefs())
    override val openLoopSettings: StateFlow<OpenLoopFilterSettings> = _openLoopSettings.asStateFlow()

    private val _fuelTrimSettings = MutableStateFlow(FuelTrimPreferences.load())
    override val fuelTrimSettings: StateFlow<FuelTrimSettings> = _fuelTrimSettings.asStateFlow()

    private val _kfmiopSettings = MutableStateFlow(readKfmiopPrefs())
    override val kfmiopSettings: StateFlow<KfmiopSettings> = _kfmiopSettings.asStateFlow()

    private val _plsolModelSettings = MutableStateFlow(readPlsolModelPrefs())
    override val plsolModelSettings: StateFlow<PlsolModelSettings> = _plsolModelSettings.asStateFlow()

    private val _plsolSettings = MutableStateFlow(readPlsolPrefs())
    override val plsolSettings: StateFlow<PlsolSettings> = _plsolSettings.asStateFlow()

    private val _primaryFuelingSettings = MutableStateFlow(readPrimaryFuelingPrefs())
    override val primaryFuelingSettings: StateFlow<PrimaryFuelingSettings> = _primaryFuelingSettings.asStateFlow()

    private val _dualInjectionSettings = MutableStateFlow(readDualInjectionPrefs())
    override val dualInjectionSettings: StateFlow<DualInjectionSettings> = _dualInjectionSettings.asStateFlow()

    private val _optimizerSettings = MutableStateFlow(readOptimizerPrefs())
    override val optimizerSettings: StateFlow<OptimizerSettings> = _optimizerSettings.asStateFlow()

    init {
        // Observe active car's 5120-hack flag synchronously
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            CurrentProject.car.collect { openCar ->
                _hack5120.value = openCar?.hack5120 ?: standaloneHack5120
            }
        }
        // Refresh cached settings whenever a configuration profile is applied
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            ProfileManager.profileVersion.collect {
                _wdkugdnLogHeaders.value = readWdkugdnLogHeaders()
                _closedLoopSettings.value = readClosedLoopPrefs()
                _openLoopSettings.value = readOpenLoopPrefs()
                _fuelTrimSettings.value = FuelTrimPreferences.load()
                _kfmiopSettings.value = readKfmiopPrefs()
                _plsolModelSettings.value = readPlsolModelPrefs()
                _plsolSettings.value = readPlsolPrefs()
                _primaryFuelingSettings.value = readPrimaryFuelingPrefs()
                _dualInjectionSettings.value = readDualInjectionPrefs()
                _optimizerSettings.value = readOptimizerPrefs()
            }
        }
    }

    override fun loadClosedLoopSettings(): ClosedLoopFilterSettings =
        readClosedLoopPrefs().also { _closedLoopSettings.value = it }

    override fun saveClosedLoopSettings(settings: ClosedLoopFilterSettings) {
        ClosedLoopFuelingLogPreferences.minThrottleAngle = settings.minThrottleAngle
        ClosedLoopFuelingLogPreferences.minRpm = settings.minRpm
        ClosedLoopFuelingLogPreferences.maxDerivative = settings.maxDerivative
        ClosedLoopFuelingLogPreferences.mlofsKgH = settings.mlofsKgH
        ClosedLoopFuelingLogPreferences.useRobustEstimator = settings.useRobustEstimator
        _closedLoopSettings.value = settings
        CurrentProject.captureNow()
    }

    override fun loadOpenLoopSettings(): OpenLoopFilterSettings =
        readOpenLoopPrefs().also { _openLoopSettings.value = it }

    override fun saveOpenLoopSettings(settings: OpenLoopFilterSettings) {
        OpenLoopFuelingLogFilterPreferences.minThrottleAngle = settings.minThrottleAngle
        OpenLoopFuelingLogFilterPreferences.minRpm = settings.minRpm
        OpenLoopFuelingLogFilterPreferences.minMe7Points = settings.minMe7Points
        OpenLoopFuelingLogFilterPreferences.minAfrPoints = settings.minAfrPoints
        OpenLoopFuelingLogFilterPreferences.maxAfr = settings.maxAfr
        OpenLoopFuelingLogFilterPreferences.fuelInjectorSize = settings.fuelInjectorSize
        OpenLoopFuelingLogFilterPreferences.gasolineGramsPerCubicCentimeter = settings.gasolineGramsPerCubicCentimeter
        OpenLoopFuelingLogFilterPreferences.numFuelInjectors = settings.numFuelInjectors
        OpenLoopFuelingLogFilterPreferences.stoichAfr = settings.stoichAfr
        OpenLoopFuelingLogFilterPreferences.transportLagMs = settings.transportLagMs
        OpenLoopFuelingLogFilterPreferences.mlofsKgH = settings.mlofsKgH
        OpenLoopFuelingLogFilterPreferences.widebandMe75Mode = settings.widebandMe75Mode
        OpenLoopFuelingLogFilterPreferences.cleanBinning = settings.cleanBinning
        OpenLoopFuelingLogFilterPreferences.tvubDeadTimeMs = settings.tvubDeadTimeMs
        _openLoopSettings.value = settings
        CurrentProject.captureNow()
    }

    override fun loadFuelTrimSettings(): FuelTrimSettings =
        FuelTrimPreferences.load().also { _fuelTrimSettings.value = it }

    override fun saveFuelTrimSettings(settings: FuelTrimSettings) {
        FuelTrimPreferences.save(settings)
        _fuelTrimSettings.value = settings
        CurrentProject.captureNow()
    }

    override fun loadKfmiopSettings(): KfmiopSettings =
        readKfmiopPrefs().also { _kfmiopSettings.value = it }

    override fun saveKfmiopSettings(settings: KfmiopSettings) {
        KfmiopPreferences.maxMapPressure = settings.maxMapPressure
        KfmiopPreferences.maxBoostPressure = settings.maxBoostPressure
        _kfmiopSettings.value = settings
        CurrentProject.captureNow()
    }

    override fun loadPlsolModelSettings(): PlsolModelSettings =
        readPlsolModelPrefs().also { _plsolModelSettings.value = it }

    override fun savePlsolModelSettings(settings: PlsolModelSettings) {
        PlsolPreferences.kfurl = settings.kfurl
        PlsolPreferences.pbrints = settings.pbrints
        _plsolModelSettings.value = settings
        _plsolSettings.value = _plsolSettings.value.copy(
            kfurl = settings.kfurl,
            pbrints = settings.pbrints
        )
        CurrentProject.captureNow()
    }

    override fun loadPlsolSettings(): PlsolSettings =
        readPlsolPrefs().also { _plsolSettings.value = it }

    override fun savePlsolSettings(settings: PlsolSettings) {
        PlsolPreferences.barometricPressure = settings.barometricPressure
        PlsolPreferences.intakeAirTemperature = settings.intakeAirTemperature
        PlsolPreferences.kfurl = settings.kfurl
        PlsolPreferences.pbrints = settings.pbrints
        PlsolPreferences.displacement = settings.displacement
        PlsolPreferences.rpm = settings.rpm
        _plsolSettings.value = settings
        _plsolModelSettings.value = PlsolModelSettings(
            kfurl = settings.kfurl,
            pbrints = settings.pbrints
        )
        CurrentProject.captureNow()
    }

    override fun loadPrimaryFuelingSettings(): PrimaryFuelingSettings =
        readPrimaryFuelingPrefs().also { _primaryFuelingSettings.value = it }

    override fun savePrimaryFuelingSettings(settings: PrimaryFuelingSettings) {
        PrimaryFuelingPreferences.airDensity = settings.airDensity
        PrimaryFuelingPreferences.displacement = settings.displacement
        PrimaryFuelingPreferences.numCylinders = settings.numCylinders
        PrimaryFuelingPreferences.stoichiometricAfr = settings.stoichiometricAfr
        PrimaryFuelingPreferences.gasolineGramsPerCubicCentimeter = settings.gasolineGramsPerCubicCentimeter
        PrimaryFuelingPreferences.fuelInjectorSize = settings.fuelInjectorSize
        PrimaryFuelingPreferences.e0Density = settings.e0Density
        PrimaryFuelingPreferences.e0Afr = settings.e0Afr
        PrimaryFuelingPreferences.e100Density = settings.e100Density
        PrimaryFuelingPreferences.e100Afr = settings.e100Afr
        _primaryFuelingSettings.value = settings
        CurrentProject.captureNow()
    }

    override fun loadDualInjectionSettings(): DualInjectionSettings =
        readDualInjectionPrefs().also { _dualInjectionSettings.value = it }

    override fun saveDualInjectionSettings(settings: DualInjectionSettings) {
        DualInjectionPreferences.portInjectorFlowRateCcMin = settings.portInjectorFlowRateCcMin
        DualInjectionPreferences.portInjectorFuelPressureBar = settings.portInjectorFuelPressureBar
        DualInjectionPreferences.portInjectorDeadTimeMs = settings.portInjectorDeadTimeMs
        DualInjectionPreferences.directInjectorFlowRateCcMin = settings.directInjectorFlowRateCcMin
        DualInjectionPreferences.directInjectorFuelPressureBar = settings.directInjectorFuelPressureBar
        DualInjectionPreferences.directInjectorDeadTimeMs = settings.directInjectorDeadTimeMs
        DualInjectionPreferences.portSharePercentDefault = settings.portSharePercentDefault
        DualInjectionPreferences.krkateAlreadyPressureCompensated = settings.krkateAlreadyPressureCompensated
        DualInjectionPreferences.referencePortDifferentialPressureBar = settings.referencePortDifferentialPressureBar
        DualInjectionPreferences.operatingManifoldPressureBarGauge = settings.operatingManifoldPressureBarGauge
        DualInjectionPreferences.referenceDirectPressureBarAbsolute = settings.referenceDirectPressureBarAbsolute
        DualInjectionPreferences.numPortInjectors = settings.numPortInjectors
        DualInjectionPreferences.numDirectInjectors = settings.numDirectInjectors
        _dualInjectionSettings.value = settings
        CurrentProject.captureNow()
    }

    override fun loadOptimizerSettings(): OptimizerSettings =
        readOptimizerPrefs().also { _optimizerSettings.value = it }

    override fun saveOptimizerSettings(settings: OptimizerSettings) {
        OptimizerPreferences.mapToleranceMbar = settings.mapToleranceMbar
        OptimizerPreferences.ldrxnTarget = settings.ldrxnTarget
        OptimizerPreferences.kfldimxOverheadPercent = settings.kfldimxOverheadPercent
        OptimizerPreferences.minThrottleAngle = settings.minThrottleAngle
        OptimizerPreferences.kfurl = settings.kfurl
        _optimizerSettings.value = settings
        CurrentProject.captureNow()
    }

    override fun setHack5120(enabled: Boolean) {
        if (CurrentProject.car.value != null) {
            CurrentProject.setHack5120(enabled)
        } else {
            standaloneHack5120 = enabled
            _hack5120.value = enabled
        }
    }

    override fun loadWdkugdnLogHeaders(): WdkugdnLogHeaders =
        readWdkugdnLogHeaders().also { _wdkugdnLogHeaders.value = it }

    override fun close() {
        scope.cancel()
    }

    private fun readWdkugdnLogHeaders(): WdkugdnLogHeaders = WdkugdnLogHeaders(
        intakeCamAngle = Me7LogFileContract.Header.INTAKE_CAM_ANGLE_HEADER.header,
        rpm = Me7LogFileContract.Header.RPM_COLUMN_HEADER.header,
        throttleAngle = Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER.header
    )

    private fun readClosedLoopPrefs(): ClosedLoopFilterSettings = ClosedLoopFilterSettings(
        minThrottleAngle = ClosedLoopFuelingLogPreferences.minThrottleAngle,
        minRpm = ClosedLoopFuelingLogPreferences.minRpm,
        maxDerivative = ClosedLoopFuelingLogPreferences.maxDerivative,
        mlofsKgH = ClosedLoopFuelingLogPreferences.mlofsKgH,
        useRobustEstimator = ClosedLoopFuelingLogPreferences.useRobustEstimator
    )

    private fun readOpenLoopPrefs(): OpenLoopFilterSettings = OpenLoopFilterSettings(
        minThrottleAngle = OpenLoopFuelingLogFilterPreferences.minThrottleAngle,
        minRpm = OpenLoopFuelingLogFilterPreferences.minRpm,
        minMe7Points = OpenLoopFuelingLogFilterPreferences.minMe7Points,
        minAfrPoints = OpenLoopFuelingLogFilterPreferences.minAfrPoints,
        maxAfr = OpenLoopFuelingLogFilterPreferences.maxAfr,
        fuelInjectorSize = OpenLoopFuelingLogFilterPreferences.fuelInjectorSize,
        gasolineGramsPerCubicCentimeter = OpenLoopFuelingLogFilterPreferences.gasolineGramsPerCubicCentimeter,
        numFuelInjectors = OpenLoopFuelingLogFilterPreferences.numFuelInjectors,
        stoichAfr = OpenLoopFuelingLogFilterPreferences.stoichAfr,
        transportLagMs = OpenLoopFuelingLogFilterPreferences.transportLagMs,
        mlofsKgH = OpenLoopFuelingLogFilterPreferences.mlofsKgH,
        widebandMe75Mode = OpenLoopFuelingLogFilterPreferences.widebandMe75Mode,
        cleanBinning = OpenLoopFuelingLogFilterPreferences.cleanBinning,
        tvubDeadTimeMs = OpenLoopFuelingLogFilterPreferences.tvubDeadTimeMs
    )

    private fun readKfmiopPrefs(): KfmiopSettings = KfmiopSettings(
        maxMapPressure = KfmiopPreferences.maxMapPressure,
        maxBoostPressure = KfmiopPreferences.maxBoostPressure
    )

    private fun readPlsolModelPrefs(): PlsolModelSettings = PlsolModelSettings(
        kfurl = PlsolPreferences.kfurl.takeIf { it.isFinite() && it > 0.0 } ?: 0.1037,
        pbrints = PlsolPreferences.pbrints.takeIf { it.isFinite() && it >= 0.0 } ?: PlsolSettings.DEFAULT_PBRINTS_HPA
    )

    private fun readPlsolPrefs(): PlsolSettings = PlsolSettings(
        barometricPressure = PlsolPreferences.barometricPressure.takeIf { it.isFinite() && it > 0.0 } ?: 1013.0,
        intakeAirTemperature = PlsolPreferences.intakeAirTemperature.takeIf { it.isFinite() } ?: 20.0,
        kfurl = PlsolPreferences.kfurl.takeIf { it.isFinite() && it > 0.0 } ?: 0.1037,
        pbrints = PlsolPreferences.pbrints.takeIf { it.isFinite() && it >= 0.0 } ?: PlsolSettings.DEFAULT_PBRINTS_HPA,
        displacement = PlsolPreferences.displacement.takeIf { it.isFinite() && it > 0.0 } ?: 2.7,
        rpm = PlsolPreferences.rpm.takeIf { it > 0 } ?: 6000
    )

    private fun readPrimaryFuelingPrefs(): PrimaryFuelingSettings = PrimaryFuelingSettings(
        airDensity = PrimaryFuelingPreferences.airDensity,
        displacement = PrimaryFuelingPreferences.displacement,
        numCylinders = PrimaryFuelingPreferences.numCylinders,
        stoichiometricAfr = PrimaryFuelingPreferences.stoichiometricAfr,
        gasolineGramsPerCubicCentimeter = PrimaryFuelingPreferences.gasolineGramsPerCubicCentimeter,
        fuelInjectorSize = PrimaryFuelingPreferences.fuelInjectorSize,
        e0Density = PrimaryFuelingPreferences.e0Density,
        e0Afr = PrimaryFuelingPreferences.e0Afr,
        e100Density = PrimaryFuelingPreferences.e100Density,
        e100Afr = PrimaryFuelingPreferences.e100Afr
    )

    private fun readDualInjectionPrefs(): DualInjectionSettings = DualInjectionSettings(
        portInjectorFlowRateCcMin = DualInjectionPreferences.portInjectorFlowRateCcMin,
        portInjectorFuelPressureBar = DualInjectionPreferences.portInjectorFuelPressureBar,
        portInjectorDeadTimeMs = DualInjectionPreferences.portInjectorDeadTimeMs,
        directInjectorFlowRateCcMin = DualInjectionPreferences.directInjectorFlowRateCcMin,
        directInjectorFuelPressureBar = DualInjectionPreferences.directInjectorFuelPressureBar,
        directInjectorDeadTimeMs = DualInjectionPreferences.directInjectorDeadTimeMs,
        portSharePercentDefault = DualInjectionPreferences.portSharePercentDefault,
        krkateAlreadyPressureCompensated = DualInjectionPreferences.krkateAlreadyPressureCompensated,
        referencePortDifferentialPressureBar = DualInjectionPreferences.referencePortDifferentialPressureBar,
        operatingManifoldPressureBarGauge = DualInjectionPreferences.operatingManifoldPressureBarGauge,
        referenceDirectPressureBarAbsolute = DualInjectionPreferences.referenceDirectPressureBarAbsolute,
        numPortInjectors = DualInjectionPreferences.numPortInjectors,
        numDirectInjectors = DualInjectionPreferences.numDirectInjectors
    )

    private fun readOptimizerPrefs(): OptimizerSettings = OptimizerSettings(
        mapToleranceMbar = OptimizerPreferences.mapToleranceMbar.takeIf { it.isFinite() && it > 0.0 } ?: 30.0,
        ldrxnTarget = OptimizerPreferences.ldrxnTarget.takeIf { it.isFinite() && it > 0.0 } ?: 191.0,
        kfldimxOverheadPercent = OptimizerPreferences.kfldimxOverheadPercent.takeIf { it.isFinite() && it >= 0.0 } ?: 8.0,
        minThrottleAngle = OptimizerPreferences.minThrottleAngle.takeIf { it.isFinite() && it in 0.0..100.0 } ?: 80.0,
        kfurl = OptimizerPreferences.kfurl.takeIf { it.isFinite() && it > 0.0 } ?: 0.106
    )
}
