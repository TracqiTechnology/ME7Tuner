package ecu.me7

import data.model.EcuPlatform
import data.model.StabilityLevel
import ecu.api.EcuWorkflowDescriptor
import ecu.api.EcuWorkflowDescriptor.CalibrationWorkflowId
import ecu.api.EcuWorkflowDescriptor.ToolsWorkflowId

/**
 * Workflow descriptor for Bosch ME7.x (e.g., 2.7T S4/RS4, 1.8T, VR6).
 */
object Me7WorkflowDescriptor : EcuWorkflowDescriptor {

    override val platform: EcuPlatform = EcuPlatform.ME7
    override val stability: StabilityLevel = StabilityLevel.STABLE

    override val nomenclature = EcuWorkflowDescriptor.Nomenclature(
        krkteLabel = "KRKTE",
        kfmiopLabel = "KFMIOP",
        kfmirlLabel = "KFMIRL",
        kfzwopLabel = "KFZWOP",
        kfvpdksdLabel = "KFVPDKSD/E",
        wdkugdnLabel = "WDKUGDN",
        fuelingTooltip = "KRKTE Calculator & Injector Scaling",
        kfzwLoadAxisLabel = "Load (%)",
        plsolSubtitle = "Requested Boost"
    )

    override val capabilities = EcuWorkflowDescriptor.Capabilities(
        hasDualInjection = false,
        hasFuelTrimRkw = false,
        hasMafScaling = true,
        hasMlhfmTable = true,
        hasAlphaN = true,
        has5120Hack = true,
        hasKfpbrkVeModel = true,
        hasWidebandWotClosedLoop = false,
        hasDs1FlexMapSwitch = false,
        hasMultiSwitchKfzw = false,
        defaultForceMultiSwitchKfzw = false,
        hasTeminCard = true,
        hasFkkvsTab = true,
        hasKfmizufilAudit = true,
        supportsOptimizer = true,
        supportsSimulator = true,
        supportsNativeChecksums = true
    )

    override val fuelingCopy = EcuWorkflowDescriptor.FuelingCopy(
        formulaIntro = "In ME7, injection time is computed as:",
        formulaEquation = "te = rk_w × KRKTE + TVUB(ubat)",
        ratedPressureTooltip = "Datasheet test pressure at which the stock injector flow rate was rated (typically 3.0 bar gauge for ME7).",
        deadTimeTooltip = "Injector opening delay at 14V battery voltage (ms). ME7 compensates for this via the TVUB map. Stock injectors are typically 0.7–1.0 ms.",
        finalUsageStep = "7. Reset ECU adaptations after flashing, then drive with MAF connected to re-learn",
        importantNotes = "• Changing injectors affects fueling, not air measurement (msdk_w / alpha-n)\n" +
            "• KRKTE is a scalar constant — ME7 does not have a 2D injection time map\n" +
            "• TVUB is the only injector-specific table besides KRKTE\n" +
            "• Always reset ECU adaptations after an injector change\n" +
            "• Drive with the MAF connected to re-learn msndko_w / fkmsdk_w adaptation values\n" +
            "• Use the Alpha-N Diagnostic (WDKUGDN tab) to verify msdk_w accuracy afterward",
        architectureTitle = "ME7 Injection Architecture",
        architectureDetails = "ME7 computes injection time as: te = rk_w × KRKTE + TVUB(ubat)\n" +
            "• KRKTE — scalar injector constant [ms/%] (me7-raw.txt line 222175)\n" +
            "• TVUB — dead time vs battery voltage (me7-raw.txt line 183466)\n" +
            "• KFLF — misnamed 'Lambda map at partial load'; actually an injection correction factor (1.0=neutral)\n" +
            "• There is no KFTI (2D injection time map) or KFLFW (linearization) in ME7"
    )

    override val plsolCopy = EcuWorkflowDescriptor.PlsolCopy(
        iatTooltip = "Charge air temperature entering the manifold (°C). Affects air density and VE calculations. Typical ambient = 20°C.",
        kfurlLabel = "KFURL",
        kfurlTooltip = "Volumetric Efficiency slope constant from the KFURL map (%/hPa). Scales how much load (%) the ECU calculates per hPa of manifold pressure."
    )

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
        CalibrationWorkflowId.LDRPID,
        CalibrationWorkflowId.ME7_MAPS
    )

    override val toolsWorkflows: List<ToolsWorkflowId> = listOf(
        ToolsWorkflowId.LOGGER,
        ToolsWorkflowId.A2L_GENERATOR,
        ToolsWorkflowId.RAM_SNIFFER,
        ToolsWorkflowId.AXIS_RESCALER
    )
}
