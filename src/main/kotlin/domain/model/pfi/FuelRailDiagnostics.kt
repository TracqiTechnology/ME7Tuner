package domain.model.pfi

import data.contract.Med17LogFileContract.Header
import java.util.Locale

/**
 * HPFP (high-pressure direct injection rail) and LPFP (low-pressure port injection rail)
 * pressure-droop diagnostics computed from MED17 DS1 logs.
 */
data class FuelRailDiagnosticResult(
    val hpfpSampleCount: Int,
    val hpfpMinBar: Double?,
    val hpfpMaxBar: Double?,
    val hpfpDroopPct: Double?,
    val lpfpSampleCount: Int,
    val lpfpMinBar: Double?,
    val lpfpMaxBar: Double?,
    val lpfpMinDifferentialBar: Double?,
    val lpfpDroopPct: Double?,
    val hpfpWarning: String?,
    val lpfpWarning: String?
) {
    val hasAnyData: Boolean get() = hpfpSampleCount > 0 || lpfpSampleCount > 0
}

/**
 * Diagnoses HPFP (`prroh_w` / `prdr_w` / `pfuel_hde_w`) and LPFP (`pbkist_w` / `pfuel_pfi_w`)
 * fuel-rail pressure droop under load.
 *
 * Automatically normalizes logged units:
 * - DS1 HPFP may report in MPa (`prroh_w`: ~4..28 MPa), bar (~40..280 bar), or hPa (~40_000..280_000)
 * - DS1 LPFP may report in kPa (`pbkist_w`: ~300..800 kPa), bar (~3..8 bar), or hPa (~3_000..8_000)
 */
object FuelRailDiagnostics {

    private const val HPFP_HIGH_LOAD_MIN_PCT = 160.0
    private const val HPFP_HIGH_LOAD_MIN_RPM = 3000.0
    private const val HPFP_DROOP_WARN_PCT = 15.0
    private const val HPFP_LOW_BAR_WARN = 170.0
    private const val LPFP_DROOP_WARN_PCT = 20.0
    private const val LPFP_MIN_DIFF_BAR_WARN = 2.5

    fun analyze(logData: Map<Header, List<Double>>): FuelRailDiagnosticResult {
        val hpfpRaw = logData[Header.FUEL_PRESSURE_DIRECT_HEADER].orEmpty()
        val lpfpRaw = logData[Header.FUEL_PRESSURE_PORT_HEADER].orEmpty()
        val loads = logData[Header.ENGINE_LOAD_HEADER].orEmpty()
        val rpms = logData[Header.RPM_COLUMN_HEADER].orEmpty()
        val absBoost = logData[Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER].orEmpty()
        val baro = logData[Header.BAROMETRIC_PRESSURE_HEADER].orEmpty()

        // Normalize HPFP units to bar
        val hpfpFinite = hpfpRaw.filter { it.isFinite() && it > 0.0 }
        val hpfpMaxRaw = hpfpFinite.maxOrNull() ?: 0.0
        val hpfpScale = when {
            hpfpMaxRaw > 1000.0 -> 0.001   // hPa -> bar
            hpfpMaxRaw in 1.0..35.0 -> 10.0 // MPa -> bar (real DS1 prroh_w)
            else -> 1.0                     // already bar
        }

        val hasLoad = loads.any { it.isFinite() }
        val hasRpm = rpms.any { it.isFinite() }
        fun isWotHighLoad(i: Int): Boolean {
            val loadOk = !hasLoad || (loads.getOrNull(i)?.let { it.isFinite() && it >= HPFP_HIGH_LOAD_MIN_PCT } == true)
            val rpmOk = !hasRpm || (rpms.getOrNull(i)?.let { it.isFinite() && it >= HPFP_HIGH_LOAD_MIN_RPM } == true)
            return loadOk && rpmOk
        }

        val hpfpHighLoad = mutableListOf<Double>()
        val hpfpAllBar = mutableListOf<Double>()
        for (i in hpfpRaw.indices) {
            val v = hpfpRaw[i]
            if (!v.isFinite() || v <= 0.0) continue
            val bar = v * hpfpScale
            hpfpAllBar += bar
            if (isWotHighLoad(i)) {
                hpfpHighLoad += bar
            }
        }
        val hpfpRefList = if (hpfpHighLoad.size >= 5) hpfpHighLoad else hpfpAllBar
        val hpfpSorted = hpfpRefList.sorted()
        val hpfpMin = hpfpSorted.firstOrNull()
        val hpfpMax = hpfpSorted.lastOrNull()
        // Use 5th-percentile floor when enough WOT samples exist so a single decel/lift-off frame doesn't false-alarm.
        val hpfpSustainedLow = if (hpfpSorted.size >= 20) hpfpSorted[(hpfpSorted.size * 0.05).toInt()] else hpfpMin
        val hpfpDroop = if (hpfpSustainedLow != null && hpfpMax != null && hpfpMax > 50.0) {
            ((hpfpMax - hpfpSustainedLow) / hpfpMax * 100.0).coerceAtLeast(0.0)
        } else null
        val hpfpWarn = when {
            hpfpSustainedLow != null && hpfpHighLoad.size >= 5 && hpfpSustainedLow < HPFP_LOW_BAR_WARN ->
                String.format(
                    Locale.ROOT,
                    "HPFP rail pressure dropped to %.1f bar under WOT load (peak %.1f bar, %.1f%% droop) — increase PFI share or check HPFP headroom.",
                    hpfpSustainedLow, hpfpMax ?: hpfpSustainedLow, hpfpDroop ?: 0.0
                )
            hpfpDroop != null && hpfpDroop >= HPFP_DROOP_WARN_PCT && hpfpHighLoad.size >= 5 &&
                (hpfpSustainedLow ?: Double.POSITIVE_INFINITY) < 195.0 ->
                String.format(
                    Locale.ROOT,
                    "HPFP rail droop %.1f%% under WOT load (%.1f → %.1f bar) — DI fuel demand may be outrunning the HPFP.",
                    hpfpDroop, hpfpMax ?: 0.0, hpfpSustainedLow ?: 0.0
                )
            else -> null
        }

        // Normalize LPFP units to bar: bar (<= 50), kPa (50..1500, e.g. DS1 pbkist_w ~400-800 kPa), hPa (> 1500)
        val lpfpFinite = lpfpRaw.filter { it.isFinite() && it > 0.0 }
        val lpfpMaxRaw = lpfpFinite.maxOrNull() ?: 0.0
        val lpfpScale = when {
            lpfpMaxRaw > 1500.0 -> 0.001 // hPa -> bar
            lpfpMaxRaw > 50.0 -> 0.01    // kPa -> bar (real DS1 pbkist_w)
            else -> 1.0                  // bar
        }

        val lpfpAllBar = mutableListOf<Double>()
        val lpfpWotBar = mutableListOf<Double>()
        val lpfpDiffBars = mutableListOf<Double>()
        // Determine whether LPFP sensor reads absolute (peak > 5.8 bar, e.g. DS1 pbkist_w 6-8 bar abs) vs gauge (~3.5-5.5 bar)
        val lpfpLooksAbsolute = lpfpMaxRaw * lpfpScale > 5.8
        for (i in lpfpRaw.indices) {
            val v = lpfpRaw[i]
            if (!v.isFinite() || v <= 0.0) continue
            val pBar = v * lpfpScale
            lpfpAllBar += pBar
            val wot = isWotHighLoad(i)
            if (wot) lpfpWotBar += pBar
            val pAbs = absBoost.getOrNull(i)?.takeIf { it.isFinite() && it > 300.0 }
            val pBaro = baro.getOrNull(i)?.takeIf { it.isFinite() && it > 500.0 } ?: 1013.0
            if (pAbs != null && (!hasLoad || wot)) {
                val boostGaugeBar = ((pAbs - pBaro) / 1000.0).coerceAtLeast(0.0)
                val pGauge = if (lpfpLooksAbsolute) pBar - (pBaro / 1000.0) else pBar
                lpfpDiffBars += (pGauge - boostGaugeBar)
            }
        }
        val lpfpRefList = if (lpfpWotBar.size >= 5) lpfpWotBar else lpfpAllBar
        val lpfpMin = lpfpRefList.minOrNull()
        val lpfpMax = lpfpRefList.maxOrNull()
        val lpfpMinDiff = lpfpDiffBars.minOrNull()
        val lpfpDroop = if (lpfpMin != null && lpfpMax != null && lpfpMax > 1.0) {
            ((lpfpMax - lpfpMin) / lpfpMax * 100.0).coerceAtLeast(0.0)
        } else null
        val lpfpWarn = when {
            lpfpMinDiff != null && lpfpMinDiff < LPFP_MIN_DIFF_BAR_WARN ->
                String.format(
                    Locale.ROOT,
                    "LPFP differential pressure dropped to %.2f bar under boost (WOT rail %.2f–%.2f bar) — check LPFP capacity and FRLFSDP compensation.",
                    lpfpMinDiff, lpfpMin ?: 0.0, lpfpMax ?: 0.0
                )
            lpfpDroop != null && lpfpDroop >= LPFP_DROOP_WARN_PCT && lpfpWotBar.size >= 5 &&
                (lpfpMin ?: Double.POSITIVE_INFINITY) < 5.5 ->
                String.format(
                    Locale.ROOT,
                    "LPFP rail droop %.1f%% under WOT (%.2f → %.2f bar) — port fuel supply may be dropping under boost.",
                    lpfpDroop, lpfpMax ?: 0.0, lpfpMin ?: 0.0
                )
            else -> null
        }

        return FuelRailDiagnosticResult(
            hpfpSampleCount = hpfpAllBar.size,
            hpfpMinBar = hpfpMin,
            hpfpMaxBar = hpfpMax,
            hpfpDroopPct = hpfpDroop,
            lpfpSampleCount = lpfpAllBar.size,
            lpfpMinBar = lpfpMin,
            lpfpMaxBar = lpfpMax,
            lpfpMinDifferentialBar = lpfpMinDiff,
            lpfpDroopPct = lpfpDroop,
            hpfpWarning = hpfpWarn,
            lpfpWarning = lpfpWarn
        )
    }
}
