package ecu.med9

import data.model.EcuPlatform
import data.model.StabilityLevel
import ecu.api.EcuWorkflowDescriptor
import ecu.api.EcuWorkflowDescriptor.CalibrationWorkflowId
import ecu.api.EcuWorkflowDescriptor.ToolsWorkflowId
import ecu.shared.StandardWorkflowCopy

/**
 * Workflow descriptor for Bosch MED9.x (e.g., 2.0 TFSI EA113 Golf GTI / S3 / A3).
 */
object Med9WorkflowDescriptor : EcuWorkflowDescriptor {

    override val platform: EcuPlatform = EcuPlatform.MED9
    override val stability: StabilityLevel = StabilityLevel.ALPHA

    override val nomenclature = EcuWorkflowDescriptor.Nomenclature(
        krkteLabel = "KRKATE",
        kfmiopLabel = "KFMIOP",
        kfmirlLabel = "KFMIRL",
        kfzwopLabel = "KFZWOP",
        kfvpdksdLabel = "KFVPDKLD",
        wdkugdnLabel = "WDKUGDN",
        fuelingTooltip = "KRKATE Calculator & Injector Scaling",
        kfzwLoadAxisLabel = "Load (%)",
        plsolSubtitle = "Requested Boost"
    )

    override val capabilities = EcuWorkflowDescriptor.Capabilities(
        hasDualInjection = false,
        hasFuelTrimRkw = false,
        hasMafScaling = false,
        hasMlhfmTable = false,
        hasAlphaN = true,
        has5120Hack = false,
        hasKfpbrkVeModel = true,
        hasWidebandWotClosedLoop = false,
        hasDs1FlexMapSwitch = false,
        hasMultiSwitchKfzw = true,
        defaultForceMultiSwitchKfzw = true,
        hasTeminCard = true,
        hasFkkvsTab = true,
        hasKfmizufilAudit = false,
        supportsOptimizer = true,
        supportsSimulator = true,
        supportsNativeChecksums = false
    )

    override val fuelingCopy = EcuWorkflowDescriptor.FuelingCopy(
        formulaIntro = "In MED9, injection time for direct injectors is computed as:",
        formulaEquation = "te = rk_w × KRKATE + TVUB(ubat)",
        ratedPressureTooltip = "Datasheet test pressure at which the stock injector flow rate was rated (e.g. 100 bar for MED9 DI).",
        deadTimeTooltip = "Injector opening delay at 14V battery voltage (ms). MED9 compensates for this via the TVUB map. Direct injectors typically have shorter dead times.",
        finalUsageStep = "7. Reset ECU adaptations after flashing, then drive with MAF connected to re-learn",
        importantNotes = "• Changing injectors affects fueling, not air measurement\n" +
            "• KRKATE is the MED9 equivalent of ME7's KRKTE — same scalar constant concept\n" +
            "• MED9 uses direct injection only (no port injectors)\n" +
            "• TVUB is the injector dead time table\n" +
            "• Always reset ECU adaptations after an injector change\n" +
            "• Drive with the MAF connected to re-learn adaptation values",
        architectureTitle = "MED9 Injection Architecture",
        architectureDetails = "MED9 (direct injection only) computes injection time as: te = rk_w × KRKATE + TVUB(ubat)\n" +
            "• KRKATE — scalar injector constant [ms/%] (Umrechnung relative Kraftstoffmasse rk in effektive Einspritzzeit te)\n" +
            "• TVUB — dead time vs battery voltage\n" +
            "• Same formula as ME7 KRKTE, but for high-pressure direct injectors\n" +
            "• HPFP rail pressure (typically 50–110 bar) affects effective flow rate"
    )

    override val plsolCopy = StandardWorkflowCopy.STATIC_VE_PLSOL_COPY

    override val calibrationWorkflows: List<CalibrationWorkflowId> = listOf(
        CalibrationWorkflowId.FUELING,
        CalibrationWorkflowId.CLOSED_LOOP,
        CalibrationWorkflowId.OPEN_LOOP,
        CalibrationWorkflowId.PLSOL,
        CalibrationWorkflowId.KFMIOP,
        CalibrationWorkflowId.KFMIRL,
        CalibrationWorkflowId.KFZWOP,
        CalibrationWorkflowId.KFZW,
        CalibrationWorkflowId.KFVPDKSD,
        CalibrationWorkflowId.WDKUGDN,
        CalibrationWorkflowId.LDRPID
    )

    override val toolsWorkflows: List<ToolsWorkflowId> = listOf(
        ToolsWorkflowId.LOGGER,
        ToolsWorkflowId.A2L_GENERATOR,
        ToolsWorkflowId.XDF_GENERATOR,
        ToolsWorkflowId.RAM_SNIFFER,
        ToolsWorkflowId.AXIS_RESCALER
    )
}
