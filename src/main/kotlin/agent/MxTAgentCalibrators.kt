package agent

import kotlinx.serialization.json.JsonObject

/**
 * Dispatcher for ME7, MED17, and 6-phase Optimizer calibration runners used by [MxTAgentEngine].
 * Implementations live in [AgentSharedCalibrators], [AgentMe7Calibrators],
 * [AgentMed17Calibrators], and [AgentOptimizerRunner].
 */
internal object MxTAgentCalibrators {

    fun calibrateMe7(engine: MxTAgentEngine, args: JsonObject): JsonObject =
        AgentMe7Calibrators.calibrateMe7(engine, args)

    fun calibrateMed17(engine: MxTAgentEngine, args: JsonObject): JsonObject =
        AgentMed17Calibrators.calibrateMed17(engine, args)

    fun optimize(engine: MxTAgentEngine, args: JsonObject): JsonObject =
        AgentOptimizerRunner.optimize(engine, args)
}
