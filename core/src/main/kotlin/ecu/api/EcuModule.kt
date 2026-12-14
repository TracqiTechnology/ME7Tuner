package ecu.api

import data.model.EcuPlatform

/**
 * Top-level plug-in SPI implemented once per ECU family (`Me7Module`, `Med17Module`,
 * `Med9Module`, `MotronicModule`).
 *
 * The shared MxT shell (`ui/`, `domain/`, `cli/`, `agent/`) talks to [EcuModule] via
 * [ecu.registry.EcuModules] rather than scattering `if (platform == EcuPlatform.MED17)` checks.
 *
 * Adding a new ECU family (e.g. Simos 18, MG1, 4.0T V8 MED17.1.1) means implementing this
 * module contract and registering it in [ecu.registry.EcuModules].
 */
interface EcuModule {
    val platform: EcuPlatform
    val physics: EcuPhysicsModel
    val writeTargetPolicy: MapWriteTargetPolicy
    val workflow: EcuWorkflowDescriptor
    val logs: EcuLogAdapter
    val logger: EcuLoggerAdapter
    val mapCatalog: EcuMapCatalog
    val optimizer: EcuOptimizerAdapter
    val simulator: EcuSimulatorAdapter
}
