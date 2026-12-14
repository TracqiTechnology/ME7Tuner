package ecu.shared

import ecu.api.EcuWorkflowDescriptor

/**
 * Shared copy blocks for static-VE Bosch families (ME7, MED9, Motronic) so sibling `:ecu-*`
 * modules do not import each other.
 */
object StandardWorkflowCopy {

    val STATIC_VE_PLSOL_COPY = EcuWorkflowDescriptor.PlsolCopy(
        iatTooltip = "Charge air temperature entering the manifold (°C). Affects air density and VE calculations. Typical ambient = 20°C.",
        kfurlLabel = "KFURL",
        kfurlTooltip = "Volumetric Efficiency slope constant from the KFURL map (%/hPa). Scales how much load (%) the ECU calculates per hPa of manifold pressure."
    )

    val ME7_STYLE_FUELING_COPY = EcuWorkflowDescriptor.FuelingCopy(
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
}
