package ui.navigation

import data.model.EcuPlatform
import data.model.StabilityLevel
import ecu.api.EcuWorkflowDescriptor.ToolsWorkflowId
import ecu.registry.EcuModules

enum class ToolsTab(
    val label: String,
    val workflowId: ToolsWorkflowId,
    val stability: StabilityLevel = StabilityLevel.ALPHA
) {
    LOGGER("Data Logger", ToolsWorkflowId.LOGGER),
    A2L_GENERATOR("A2L \u2192 ECU Generator", ToolsWorkflowId.A2L_GENERATOR),
    XDF_GENERATOR("A2L \u2192 XDF Generator", ToolsWorkflowId.XDF_GENERATOR),
    RAM_SNIFFER("RAM Sniffer", ToolsWorkflowId.RAM_SNIFFER),
    AXIS_RESCALER("Axis Rescaler", ToolsWorkflowId.AXIS_RESCALER, stability = StabilityLevel.STABLE);

    /** Platforms that expose this tool tab, derived from registered [ecu.api.EcuModule] workflows. */
    val platforms: Set<EcuPlatform>
        get() = EcuModules.all
            .filter { workflowId in it.workflow.toolsWorkflows }
            .map { it.platform }
            .toSet()
}
