package ecu.me7

import data.model.EcuPlatform
import ecu.api.EcuLogAdapter
import ecu.api.EcuModule
import ecu.api.EcuOptimizerAdapter
import ecu.api.EcuPhysicsModel
import ecu.api.EcuSimulatorAdapter
import ecu.api.EcuWorkflowDescriptor
import ecu.api.MapWriteTargetPolicy
import ecu.api.NativeSingleTablePolicy

/**
 * Complete plug-in ECU module for Bosch ME7.x.
 */
object Me7Module : EcuModule {
    override val platform: EcuPlatform = EcuPlatform.ME7
    override val physics: EcuPhysicsModel = Me7PhysicsModel
    override val writeTargetPolicy: MapWriteTargetPolicy = NativeSingleTablePolicy
    override val workflow: EcuWorkflowDescriptor = Me7WorkflowDescriptor
    override val logs: EcuLogAdapter = Me7LogAdapter()
    override val optimizer: EcuOptimizerAdapter = Me7OptimizerAdapter
    override val simulator: EcuSimulatorAdapter = Me7SimulatorAdapter()
}
