package ecu.med17

import data.model.EcuPlatform
import data.model.StabilityLevel
import ecu.api.EcuWorkflowDescriptor
import ecu.api.EcuWorkflowDescriptor.CalibrationWorkflowId
import ecu.api.EcuWorkflowDescriptor.ToolsWorkflowId

/**
 * Workflow descriptor for Bosch MED17.x (e.g., 2.5 TFSI DAZA/DNWA RS3/TTRS, DS1 dual-injection).
 */
object Med17WorkflowDescriptor : EcuWorkflowDescriptor {

    override val platform: EcuPlatform = EcuPlatform.MED17
    override val stability: StabilityLevel = StabilityLevel.BETA

    override val nomenclature = EcuWorkflowDescriptor.Nomenclature(
        krkteLabel = "KRKATE",
        kfmiopLabel = "KFLMIOP",
        kfmirlLabel = "KFLMIRL",
        kfzwopLabel = "KFZWOP",
        kfvpdksdLabel = "KFVPDKSD/E",
        wdkugdnLabel = "WDKUGDN",
        fuelingTooltip = "KRKATE Calculator & Injector Scaling",
        kfzwLoadAxisLabel = "Load (%)",
        plsolSubtitle = "Requested Boost (psrs_w)"
    )

    override val capabilities = EcuWorkflowDescriptor.Capabilities(
        hasDualInjection = true,
        hasFuelTrimRkw = true,
        hasMafScaling = false,
        hasMlhfmTable = false,
        hasAlphaN = false,
        has5120Hack = false,
        hasKfpbrkVeModel = false,
        hasWidebandWotClosedLoop = true,
        hasDs1FlexMapSwitch = true,
        hasMultiSwitchKfzw = true,
        defaultForceMultiSwitchKfzw = false,
        hasTeminCard = false,
        hasKfmizufilAudit = false,
        supportsOptimizer = true,
        supportsSimulator = true,
        supportsNativeChecksums = false
    )

    override val fuelingCopy = EcuWorkflowDescriptor.FuelingCopy(
        formulaIntro = "In MED17, injection time for port injectors is computed as:",
        formulaEquation = "te_pfi = rk_w × KRKATE_PFI × portShare + TVUB_PFI(ubat)",
        ratedPressureTooltip = "Datasheet test pressure at which the stock injector flow rate was rated. MED17 port injectors are typically rated at 3.0 bar gauge.",
        deadTimeTooltip = "Injector opening delay at 14V battery voltage (ms). MED17 compensates for this via the TVUB map. Stock port injectors are typically 0.7–1.0 ms.",
        finalUsageStep = "7. Reset ECU fuel trims/adaptations after flashing, then verify STFT/LTFT and wideband lambda",
        importantNotes = "• Changing injectors affects fueling, not air measurement\n" +
            "• MED17 has separate KRKATE_PFI and KRKATE_GDI scalars — use the Dual Injection tab for separate bank scaling\n" +
            "• TVUB_PFI is the port injector dead time table\n" +
            "• Always reset ECU adaptations after an injector change",
        architectureTitle = "MED17 Injection Architecture",
        architectureDetails = "MED17 (dual fuel) computes injection time per injector bank:\n" +
            "• te_pfi = rk_w × KRKATE_PFI × portShare + TVUB_PFI(ubat)\n" +
            "• te_gdi = rk_w × KRKATE_GDI × (1 − portShare)\n" +
            "• KRKATE_PFI — port injector constant [ms/%] (XDF: 'Conversion relative Fuel mass rk → te for PFI')\n" +
            "• KRKATE_GDI — direct injector constant [ms/%] (XDF: 'Conversion relative Fuel mass rk → te')"
    )

    override val plsolCopy = EcuWorkflowDescriptor.PlsolCopy(
        iatTooltip = "Logged charge air temperature (°C) for reference. On MED17, fupsrls_w already incorporates intake air temperature; the psrs_w curve uses fupsrls_w and pbrints_w directly.",
        kfurlLabel = "fupsrls_w (≈KFURL)",
        kfurlTooltip = "MED17 pressure→load conversion slope fupsrls_w (%/hPa, temperature-compensated). Computed and adapted at runtime; auto-filled from WOT log mean.",
        guideToggleLabel = "MED17 Guide",
        guideText = "MED17 PLSOL Guide: On MED17, the ECU computes target manifold pressure via " +
            "psrs_w = rl / fupsrls_w + pbrints_w. Use this tab to verify your car's logged VE slope " +
            "(fupsrls_w) and residual gas pressure (pbrints_w) against actual psrg_w boost — the logged " +
            "values automatically feed KFLMIOP's MED17 PLSOL pressure model."
    )

    override val calibrationWorkflows: List<CalibrationWorkflowId> = listOf(
        CalibrationWorkflowId.FUELING,
        CalibrationWorkflowId.DUAL_INJECTION,
        CalibrationWorkflowId.FUEL_TRIM,
        CalibrationWorkflowId.PLSOL,
        CalibrationWorkflowId.KFMIOP,
        CalibrationWorkflowId.KFMIRL,
        CalibrationWorkflowId.KFZWOP,
        CalibrationWorkflowId.KFZW,
        CalibrationWorkflowId.LDRPID
    )

    override val toolsWorkflows: List<ToolsWorkflowId> = listOf(
        ToolsWorkflowId.LOGGER,
        ToolsWorkflowId.A2L_GENERATOR,
        ToolsWorkflowId.AXIS_RESCALER
    )

    override fun kfmiopPlatformNote(isScalar: Boolean): String = if (isScalar) {
        "DS1 Note: DS1 reduces ${nomenclature.kfmiopLabel}/${nomenclature.kfmirlLabel} to scalar values and bypasses " +
            "the native torque model. Load values are maxed out; only boost pressure " +
            "acts as the torque regulator. Use this as a simple inverse calculator " +
            "if adjusting the maximum load ceiling."
    } else {
        "DS1 Note (2D Torque Structure): ${nomenclature.kfmiopLabel} Z values are normalised to MDNORM (Nm). " +
            "Raise MDNORM below when extending load past 400%+ to avoid exceeding 99.998%."
    }

    override fun kfmirlPlatformNote(isScalar: Boolean): String = if (isScalar) {
        "DS1 Note: ${nomenclature.kfmiopLabel} is a scalar on this ECU. " +
            "${nomenclature.kfmirlLabel} will be rescaled to the target max load using its own axis."
    } else {
        "DS1 Note (2D Torque Structure): ${nomenclature.kfmirlLabel} is the inverse of ${nomenclature.kfmiopLabel} " +
            "(requested torque % of MDNORM → target load %). Click 'Use in ${nomenclature.kfmirlLabel}' above " +
            "after rescaling ${nomenclature.kfmiopLabel} (or raising MDNORM) to keep both tables synchronized."
    }
}
