package ecu.api

import data.model.EcuPlatform
import data.model.StabilityLevel

/**
 * UI-framework-agnostic description of an ECU family's calibration workflow, tools,
 * nomenclature, capabilities, and guidance copy.
 *
 * Eliminates scattered `if (platform == EcuPlatform.MED17)` switches across navigation,
 * Configuration, Fueling, KRKTE, KFMIOP, KFMIRL, KFZW, PLSOL, and DraftBanner.
 */
interface EcuWorkflowDescriptor {

    /** Platform-agnostic identifiers for Calibration workflow tabs. */
    enum class CalibrationWorkflowId {
        FUELING,
        CLOSED_LOOP,
        OPEN_LOOP,
        DUAL_INJECTION,
        FUEL_TRIM,
        PLSOL,
        KFMIOP,
        KFMIRL,
        KFZWOP,
        KFZW,
        KFVPDKSD,
        WDKUGDN,
        LDRPID,
        ME7_MAPS
    }

    /** Platform-agnostic identifiers for Tools tabs. */
    enum class ToolsWorkflowId {
        LOGGER,
        A2L_GENERATOR,
        XDF_GENERATOR,
        RAM_SNIFFER,
        AXIS_RESCALER
    }

    /** Platform-specific map and parameter nomenclature. */
    data class Nomenclature(
        val krkteLabel: String,
        val fuelingPrimaryTabLabel: String = krkteLabel,
        val kfmiopLabel: String,
        val kfmirlLabel: String,
        val kfzwopLabel: String,
        val kfvpdksdLabel: String,
        val wdkugdnLabel: String,
        val fuelingTooltip: String,
        val kfzwLoadAxisLabel: String,
        val plsolSubtitle: String
    )

    /** Platform-specific fueling screen educational copy & tooltips. */
    data class FuelingCopy(
        val formulaIntro: String,
        val formulaEquation: String,
        val ratedPressureTooltip: String,
        val deadTimeTooltip: String,
        val finalUsageStep: String,
        val importantNotes: String,
        val architectureTitle: String,
        val architectureDetails: String
    )

    /** Platform-specific PLSOL screen tooltips, parameter labels, and optional collapsible guide. */
    data class PlsolCopy(
        val iatTooltip: String,
        val kfurlLabel: String,
        val kfurlTooltip: String,
        val guideToggleLabel: String? = null,
        val guideText: String? = null
    )

    /** Capability flags that gate optional workflow widgets without switching on [EcuPlatform]. */
    data class Capabilities(
        val hasDualInjection: Boolean = false,
        val hasFuelTrimRkw: Boolean = false,
        val hasMafScaling: Boolean = false,
        val hasMlhfmTable: Boolean = false,
        val hasAlphaN: Boolean = false,
        val has5120Hack: Boolean = false,
        val hasKfpbrkVeModel: Boolean = false,
        val hasWidebandWotClosedLoop: Boolean = false,
        val hasDs1FlexMapSwitch: Boolean = false,
        val hasMultiSwitchKfzw: Boolean = false,
        val defaultForceMultiSwitchKfzw: Boolean = false,
        val hasTeminCard: Boolean = true,
        val hasFkkvsTab: Boolean = false,
        val hasKfmizufilAudit: Boolean = false,
        val usesFgat0InsteadOfKrkte: Boolean = false,
        val supportsOptimizer: Boolean = true,
        val supportsSimulator: Boolean = false,
        val supportsNativeChecksums: Boolean = false
    )

    val platform: EcuPlatform
    val stability: StabilityLevel
    val nomenclature: Nomenclature
    val capabilities: Capabilities
    val fuelingCopy: FuelingCopy
    val plsolCopy: PlsolCopy

    /** Ordered list of Calibration workflows visible for this ECU family. */
    val calibrationWorkflows: List<CalibrationWorkflowId>

    /** Ordered list of Tools workflows visible for this ECU family. */
    val toolsWorkflows: List<ToolsWorkflowId>

    /** Label override for a calibration workflow, or null to use its default label. */
    fun calibrationLabel(id: CalibrationWorkflowId): String? = when (id) {
        CalibrationWorkflowId.KFMIOP -> nomenclature.kfmiopLabel
        CalibrationWorkflowId.KFMIRL -> nomenclature.kfmirlLabel
        CalibrationWorkflowId.KFZWOP -> nomenclature.kfzwopLabel
        CalibrationWorkflowId.KFVPDKSD -> nomenclature.kfvpdksdLabel
        CalibrationWorkflowId.WDKUGDN -> nomenclature.wdkugdnLabel
        else -> null
    }

    /** Tooltip override for a calibration workflow, or null to use its default tooltip. */
    fun calibrationTooltip(id: CalibrationWorkflowId): String? = when (id) {
        CalibrationWorkflowId.FUELING -> nomenclature.fuelingTooltip
        else -> null
    }

    /** Optional platform banner on KFLMIOP / KFMIOP screen. */
    fun kfmiopPlatformNote(isScalar: Boolean): String? = null

    /** Optional platform banner on KFLMIRL / KFMIRL screen. */
    fun kfmirlPlatformNote(isScalar: Boolean): String? = null
}
