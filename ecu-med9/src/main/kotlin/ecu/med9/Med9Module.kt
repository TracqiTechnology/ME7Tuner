package ecu.med9

import data.model.EcuPlatform
import domain.model.logplotter.VehicleDynoProfile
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
import ecu.shared.Me7StyleLogAdapter
import ecu.shared.Me7StyleSimulatorAdapter
import ecu.shared.StaticVeOptimizerPipeline

/**
 * Complete plug-in ECU module for Bosch MED9.x.
 */
object Med9Module : EcuModule {
    override val platform: EcuPlatform = EcuPlatform.MED9
    override val physics: EcuPhysicsModel = Med9PhysicsModel
    override val writeTargetPolicy: MapWriteTargetPolicy = NativeSingleTablePolicy
    override val workflow: EcuWorkflowDescriptor = Med9WorkflowDescriptor
    override val logs: EcuLogAdapter = Me7StyleLogAdapter(
        supportedConsumers = setOf(
            LogConsumer.LDRPID,
            LogConsumer.OPTIMIZER,
            LogConsumer.PLSOL,
            LogConsumer.WDKUGDN,
            LogConsumer.FKKVS,
            LogConsumer.KFZW_KNOCK,
            LogConsumer.SIMULATOR
        ),
        support5120Scaling = false
    )
    override val logger: EcuLoggerAdapter = KlineLoggerAdapter
    override val mapCatalog: EcuMapCatalog = Med9MapCatalog
    override val optimizer: EcuOptimizerAdapter = StaticVeOptimizerPipeline(EcuPlatform.MED9)
    override val simulator: EcuSimulatorAdapter = Me7StyleSimulatorAdapter(
        defaultProfileResourcePath = "/profiles/MED9_Golf_GTI_2_0_TFSI.mxtprofile.json",
        defaultLogPlotterPreset = VehicleDynoProfile.GOLF_R_S3,
        applyKftarx = false
    )
}

/** [java.util.ServiceLoader] entry point exposing [Med9Module] to `:core`. */
class Med9ModuleProvider : EcuModule by Med9Module
