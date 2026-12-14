package ecu.motronic

import data.model.EcuPlatform
import domain.model.logplotter.VehicleDynoProfile
import domain.model.optimizer.OptimizerCalculator
import domain.model.optimizer.SignalChain
import ecu.api.EcuLogAdapter
import ecu.api.EcuLogAdapter.LogConsumer
import ecu.api.EcuLoggerAdapter
import ecu.api.EcuMapCatalog
import ecu.api.EcuModule
import ecu.api.EcuOptimizerAdapter
import ecu.api.EcuPhysicsModel
import ecu.api.EcuSimulatorAdapter
import ecu.api.EcuWorkflowDescriptor
import ecu.api.KlineLoggerAdapter
import ecu.api.MapWriteTargetPolicy
import ecu.api.NativeSingleTablePolicy
import ecu.me7.Me7LogAdapter
import ecu.me7.Me7SimulatorAdapter

/**
 * Complete plug-in ECU module for Bosch Motronic 3.8x–5.9x.
 */
object MotronicModule : EcuModule {
    override val platform: EcuPlatform = EcuPlatform.MOTRONIC
    override val physics: EcuPhysicsModel = MotronicPhysicsModel
    override val writeTargetPolicy: MapWriteTargetPolicy = NativeSingleTablePolicy
    override val workflow: EcuWorkflowDescriptor = MotronicWorkflowDescriptor
    override val logs: EcuLogAdapter = Me7LogAdapter(
        supportedConsumers = setOf(
            LogConsumer.CLOSED_LOOP,
            LogConsumer.OPEN_LOOP,
            LogConsumer.OPEN_LOOP_AFR,
            LogConsumer.WDKUGDN
        ),
        support5120Scaling = false
    )
    override val logger: EcuLoggerAdapter = KlineLoggerAdapter
    override val mapCatalog: EcuMapCatalog = MotronicMapCatalog
    override val optimizer: EcuOptimizerAdapter = object : EcuOptimizerAdapter {
        override val supported: Boolean = false
        override val hasStaticVeTab: Boolean = false
        override val checkedLinks: List<SignalChain.LinkId> = emptyList()
        override fun analyze(request: EcuOptimizerAdapter.AnalysisRequest): OptimizerCalculator.OptimizerResult? = null
    }
    override val simulator: EcuSimulatorAdapter = object : Me7SimulatorAdapter(
        defaultProfileResourcePath = "/profiles/Motronic_18T_AGU.mxtprofile.json",
        defaultLogPlotterPreset = VehicleDynoProfile.B5_S4,
        applyKftarx = false
    ) {
        override val supported: Boolean = false
    }
}
