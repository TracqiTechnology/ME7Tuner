package domain.model.simulator.plant

import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.xdf.TableDefinition
import data.preferences.kfldimx.KfldimxPreferences
import data.preferences.kfldrl.KfldrlPreferences
import data.preferences.kfldrq0.Kfldrq0Preferences
import data.preferences.kfldrq1.Kfldrq1Preferences
import data.preferences.kfldrq2.Kfldrq2Preferences
import data.preferences.kfmiop.KfmiopPreferences
import data.preferences.kfmirl.KfmirlPreferences
import data.preferences.kfpbrk.KfpbrkPreferences
import data.preferences.kfprg.KfprgPreferences
import data.preferences.kfurl.KfurlPreferences
import data.preferences.kfzw.KfzwPreferences
import data.preferences.kfzwop.KfzwopPreferences
import data.preferences.krkte.KrkteGdiPreferences
import data.preferences.krkte.KrktePfiPreferences
import data.preferences.krkte.KrktePreferences
import data.preferences.mlhfm.MlhfmPreferences
import data.preferences.rkw.RkwPreferences
import data.preferences.tvub.TvubPfiPreferences
import data.profile.ConfigurationProfile
import data.profile.MapDefinitionRef
import domain.math.map.Map3d
import domain.model.mlhfm.MlhfmCurve
import domain.model.simulator.Me7Simulator
import kotlinx.serialization.json.Json
import java.io.File
import java.io.FileInputStream
import kotlin.math.abs

/**
 * Immutable snapshot of every calibration map relevant to closed-loop ECU simulation,
 * extracted from a single BIN + definition set (Base revision or Candidate/Draft BIN).
 */
data class EcuCalibrationSnapshot(
    val label: String,
    val platform: EcuPlatform,
    val binFile: File? = null,
    // Torque & load structure
    val kfmiop: Map3d? = null,
    val kfmirl: Map3d? = null,
    val ldrxn: Map3d? = null,
    val ldrxnFallback: Double? = null,
    val kfldhbn: Map3d? = null,
    val kftarx: Map3d? = null,
    // MED17 torque, load, and compressor pressure-ratio ceilings
    val klmdmxnmot: Map3d? = null,
    val kfmdrlmxnmot: Map3d? = null,
    val kfrlxtsrn: Map3d? = null,
    val kfvntuxs: Map3d? = null,
    val kfvvtvatu: Map3d? = null,
    val pvdsrxabs: Double? = null,
    val mdnorm: Double? = null,
    val ds1BoostTarget: Map3d? = null,
    val kfurl: Map3d? = null,
    val kfurlFallback: Double = 0.106,
    val kfprg: Map3d? = null,
    val kfprgFallback: Double = 70.0,
    val kfpbrk: Map3d? = null,
    // Boost control
    val kfldrl: Map3d? = null,
    val kfldimx: Map3d? = null,
    val imxAmbOffset: Map3d? = null,
    val kfldrq0: Map3d? = null,
    val kfldrq1: Map3d? = null,
    val kfldrq2: Map3d? = null,
    // ME7.1 1D dynamic / quasi-stationary PID maps
    val ldrq0dy: Map3d? = null,
    val ldrq1dy: Map3d? = null,
    val ldrq1st: Map3d? = null,
    val ldrq0s: Double? = null,
    // Fueling & target lambda
    val mlhfm: Map3d? = null,
    val krkte: Double? = null,
    val krktePfi: Double? = null,
    val krkteGdi: Double? = null,
    val tvub: Map3d? = null,
    val pfiSplitWarm: Map3d? = null,
    val rkw: Map3d? = null,
    val rkwTables: Map<String, Map3d> = emptyMap(),
    val kflbts: Map3d? = null,
    val tabgbts: Double? = null,
    val lamfa: Map3d? = null,
    // Ignition
    val kfzw: Map3d? = null,
    val kfzwop: Map3d? = null,
    // Physical metadata
    val displacementLiters: Double = if (platform == EcuPlatform.MED17) 2.48 else 2.7,
    val cylinders: Int = if (platform == EcuPlatform.MED17) 5 else 6,
) {
    /** Effective scalar KRKTE used for fuel-scaling ratio comparisons across platforms. */
    val effectiveKrkte: Double?
        get() = when (platform) {
            EcuPlatform.MED17 -> krktePfi ?: krkteGdi ?: krkte
            else -> krkte ?: krktePfi ?: krkteGdi
        }

    /** Look up LDRXN target load (%) at [rpm], or null if LDRXN is not present in this snapshot. */
    fun ldrxnAt(rpm: Double): Double? {
        val map = ldrxn
        if (map != null && map.zAxis.isNotEmpty()) {
            return lookup1dByRpm(map, rpm)?.takeIf { it.isFinite() && it > 0.0 }
        }
        return ldrxnFallback?.takeIf { it.isFinite() && it > 0.0 }
    }

    /** Look up KFMIRL maximum requested load (%) at [rpm] (top torque row/column). */
    fun kfmirlMaxLoadAt(rpm: Double): Double? {
        val map = kfmirl ?: return null
        if (map.zAxis.isEmpty() || map.zAxis[0].isEmpty()) return null
        return if (isRpmOnXAxis(map)) {
            val topTorque = map.yAxis.maxOrNull() ?: return null
            map.lookup(rpm, topTorque).takeIf { it.isFinite() && it > 0.0 }
        } else {
            val topTorque = map.xAxis.maxOrNull() ?: return null
            map.lookup(topTorque, rpm).takeIf { it.isFinite() && it > 0.0 }
        }
    }

    /** Look up KFMIRL requested load (%) for a given desired torque (%) and [rpm]. */
    fun kfmirlAt(rpm: Double, torquePct: Double): Double? {
        val map = kfmirl ?: return null
        if (map.zAxis.isEmpty() || map.zAxis[0].isEmpty()) return null
        return lookupByRpmAndSecondary(map, rpm, torquePct).takeIf { it.isFinite() }
    }

    /** Look up KFMIOP optimal torque (%) for a given [rpm] and [loadPct]. */
    fun kfmiopAt(rpm: Double, loadPct: Double): Double? {
        val map = kfmiop ?: return null
        if (map.zAxis.isEmpty() || map.zAxis[0].isEmpty()) return null
        return lookupByRpmAndSecondary(map, rpm, loadPct).takeIf { it.isFinite() }
    }

    /** Maximum load axis breakpoint of KFMIOP (often sets the torque-model ceiling). */
    fun kfmiopMaxLoadAxis(): Double? {
        val map = kfmiop ?: return null
        val loadAxis = if (isRpmOnXAxis(map)) map.yAxis else map.xAxis
        return loadAxis.maxOrNull()?.takeIf { it.isFinite() && it > 0.0 }
    }

    /** Look up ME7 KFLDHBN maximum compressor pressure ratio (p2/p1) at [rpm] and [iatC]. */
    fun kfldhbnAt(rpm: Double, iatC: Double): Double? {
        val map = kfldhbn ?: return null
        if (map.zAxis.isEmpty() || map.zAxis[0].isEmpty()) return null
        return lookupByRpmAndSecondary(map, rpm, iatC).takeIf { it.isFinite() && it in 1.1..6.0 }
    }

    /** Look up ME7 KFTARX IAT-based LDRXN correction factor at [rpm] and [iatC] (typically ~0.70..1.05). */
    fun kftarxAt(rpm: Double, iatC: Double): Double? {
        val map = kftarx ?: return null
        if (map.zAxis.isEmpty() || map.zAxis[0].isEmpty()) return null
        return lookupByRpmAndSecondary(map, rpm, iatC).takeIf { it.isFinite() && it in 0.40..1.25 }
    }

    /** Look up DS1 direct boost target map (mbar abs) at [rpm] when present. */
    fun ds1BoostTargetAt(rpm: Double): Double? {
        val map = ds1BoostTarget ?: return null
        if (map.zAxis.isEmpty()) return null
        val v = lookup1dByRpm(map, rpm)?.takeIf { it.isFinite() && it > 0.0 } ?: return null
        return when {
            v in 0.5..5.5 -> v * 1000.0
            v in 900.0..5500.0 -> v
            else -> null
        }
    }

    /** Look up TVUB injector dead time (ms) at battery [voltage] (typically 13.5–14.2V). */
    fun tvubAt(voltage: Double = 14.0): Double? {
        val map = tvub ?: return null
        if (map.zAxis.isEmpty()) return null
        val v = when {
            map.xAxis.size > 1 && map.yAxis.size <= 1 -> interpolate1d(map.xAxis, map.zAxis[0], voltage)
            map.yAxis.size > 1 && map.xAxis.size <= 1 ->
                interpolate1d(map.yAxis, Array(map.zAxis.size) { map.zAxis[it][0] }, voltage)
            else -> map.zAxis.firstOrNull()?.firstOrNull() ?: Double.NaN
        }
        return v.takeIf { it.isFinite() && it in 0.0..5.0 }
    }

    /** Look up MED17 calibrated PFI share fraction (0..1) from `PFI_SPLIT_WARM` at [rpm] and [loadPct]. */
    fun pfiShareAt(rpm: Double, loadPct: Double): Double? {
        val map = pfiSplitWarm ?: return null
        if (map.zAxis.isEmpty() || map.zAxis[0].isEmpty()) return null
        val raw = lookupByRpmAndSecondary(map, rpm, loadPct).takeIf { it.isFinite() } ?: return null
        return when {
            raw in 0.0..1.0 -> raw
            raw in 1.0..100.0 -> raw / 100.0
            else -> null
        }
    }

    /** Look up ME7.1 1D PID gain (`LDRQ0DY`, `LDRQ1DY`, `LDRQ1ST`, `LDRQ0S`) when 2D `KFLDRQ0/1` aren't present. */
    fun me7Pid1dGain(isDynamic: Boolean, term: Char, rpm: Double): Double? = when (term) {
        'P' -> if (isDynamic) ldrq0dy?.let { lookup1dByRpm(it, rpm) } else ldrq0s
        'I' -> if (isDynamic) ldrq1dy?.let { lookup1dByRpm(it, rpm) } else ldrq1st?.let { lookup1dByRpm(it, rpm) }
        else -> null
    }?.takeIf { it.isFinite() && it > 0.0 }

    /**
     * Look up MED17 maximum indicated torque ceiling (% of MDNORM) at [rpm] and [gear],
     * taking the stricter of `KLMDMXNMOT` (1D vs RPM) and `KFMDRLMXNMOT` (2D vs gear × RPM).
     */
    fun med17MaxTorquePctAt(rpm: Double, gear: Int): Double? {
        val from1d = klmdmxnmot?.let { lookup1dByRpm(it, rpm) }?.takeIf { it.isFinite() && it in 15.0..120.0 }
        val from2d = kfmdrlmxnmot?.let { lookupByRpmAndSecondary(it, rpm, gear.toDouble()) }
            ?.takeIf { it.isFinite() && it in 15.0..120.0 }
        return when {
            from1d != null && from2d != null -> minOf(from1d, from2d)
            else -> from1d ?: from2d
        }
    }

    /** Look up MED17 `KFRLXTSRN` max target relative filling (%) at [rpm] and [iatC]. */
    fun kfrlxtsrnAt(rpm: Double, iatC: Double): Double? {
        val map = kfrlxtsrn ?: return null
        if (map.zAxis.isEmpty() || map.zAxis[0].isEmpty()) return null
        return lookupByRpmAndSecondary(map, rpm, iatC).takeIf { it.isFinite() && it in 40.0..450.0 }
    }

    /** Look up MED17 `KFVNTUXS` turbo-overspeed max compressor pressure ratio at [rpm] and [baroMbar]. */
    fun kfvntuxsAt(rpm: Double, baroMbar: Double): Double? {
        val map = kfvntuxs ?: return null
        if (map.zAxis.isEmpty() || map.zAxis[0].isEmpty()) return null
        return lookupByRpmAndSecondary(map, rpm, baroMbar).takeIf { it.isFinite() && it in 1.1..6.0 }
    }

    /** Look up MED17 `KFVVTVATU` compressor-outlet-temp max pressure ratio at [rpm] and [iatC]. */
    fun kfvvtvatuAt(rpm: Double, iatC: Double): Double? {
        val map = kfvvtvatu ?: return null
        if (map.zAxis.isEmpty() || map.zAxis[0].isEmpty()) return null
        return lookupByRpmAndSecondary(map, rpm, iatC).takeIf { it.isFinite() && it in 1.1..6.0 }
    }

    /** Look up MED17 ambient-temp I-term limit offset (`BstCtl_rIntglLimAmbT_M`, %) at [rpm] and [iatC]. */
    fun imxAmbOffsetAt(rpm: Double, iatC: Double): Double {
        val map = imxAmbOffset ?: return 0.0
        if (map.zAxis.isEmpty() || map.zAxis[0].isEmpty()) return 0.0
        return lookupByRpmAndSecondary(map, rpm, iatC).takeIf { it.isFinite() }?.coerceIn(-25.0, 25.0) ?: 0.0
    }

    /**
     * Look up calibrated WOT target lambda from `LAMFA` and (when EGT exceeds `TABGBTS`) `KFLBTS`.
     * Automatically converts AFR-view maps (values > 5.0) to lambda via `/ 14.7`.
     */
    fun targetLambdaAt(rpm: Double, loadPct: Double, estimatedEgtC: Double? = null): Double? {
        fun toLambda(raw: Double?): Double? {
            if (raw == null || !raw.isFinite()) return null
            val lam = if (raw in 8.0..18.0) raw / 14.7 else raw
            return lam.takeIf { it in 0.60..1.05 }
        }
        val btsActive = when {
            kflbts == null -> false
            tabgbts != null && estimatedEgtC != null -> estimatedEgtC >= tabgbts
            tabgbts != null -> loadPct >= 140.0 || tabgbts <= 820.0
            else -> true
        }
        val bts = if (btsActive) toLambda(kflbts?.let { lookupByRpmAndSecondary(it, rpm, loadPct) }) else null
        val lam = toLambda(lamfa?.let { map ->
            val secAxis = if (isRpmOnXAxis(map)) map.yAxis else map.xAxis
            val topPedal = secAxis.maxOrNull() ?: 100.0
            lookupByRpmAndSecondary(map, rpm, topPedal)
        })
        return when {
            bts != null && lam != null -> minOf(bts, lam)
            else -> lam ?: bts
        }
    }

    /** Look up KFLDRL linearized WGDC (%) for PID output [dutyPct] and [rpm]. */
    fun kfldrlAt(rpm: Double, dutyPct: Double): Double? {
        val map = kfldrl ?: return null
        if (map.zAxis.isEmpty() || map.zAxis[0].isEmpty()) return null
        return lookupByRpmAndSecondary(map, rpm, dutyPct).takeIf { it.isFinite() }
    }

    /**
     * Look up KFLDIMX I-term ceiling (%) for relative boost setpoint [relPressureMbar] and [rpm].
     * Automatically adapts if the XDF's pressure axis is stored in PSI (< 60), bar (< 6),
     * or absolute mbar (min >= 800) vs relative mbar.
     */
    fun kfldimxAt(rpm: Double, relPressureMbar: Double, absPressureMbar: Double): Double? {
        val map = kfldimx ?: return null
        if (map.zAxis.isEmpty() || map.zAxis[0].isEmpty()) return null
        val pressureAxis = if (isRpmOnXAxis(map)) map.yAxis else map.xAxis
        val pMin = pressureAxis.minOrNull() ?: 0.0
        val pMax = pressureAxis.maxOrNull() ?: 0.0
        val query = when {
            pMax in 0.1..6.0 -> (if (pMin >= 0.8) absPressureMbar else relPressureMbar) / 1000.0
            pMax in 6.0..60.0 -> (if (pMin >= 11.0) absPressureMbar else relPressureMbar) * 0.0145038
            pMin >= 800.0 -> absPressureMbar
            else -> relPressureMbar.coerceAtLeast(0.0)
        }
        return lookupByRpmAndSecondary(map, rpm, query).takeIf { it.isFinite() }
    }

    /** Look up PID gain map (KFLDRQ0/1/2) at [rpm] and control deviation [ldeMbar]. */
    fun pidGainAt(map: Map3d?, rpm: Double, ldeMbar: Double): Double? {
        map ?: return null
        if (map.zAxis.isEmpty() || map.zAxis[0].isEmpty()) return null
        val secAxis = if (isRpmOnXAxis(map)) map.yAxis else map.xAxis
        val secMin = secAxis.minOrNull() ?: 0.0
        val query = if (secMin < 0.0) ldeMbar else abs(ldeMbar)
        return lookupByRpmAndSecondary(map, rpm, query).takeIf { it.isFinite() }
    }

    /** Look up ignition advance (°BTDC) from KFZW at [rpm] and [loadPct]. */
    fun kfzwAt(rpm: Double, loadPct: Double): Double? {
        val map = kfzw ?: return null
        if (map.zAxis.isEmpty() || map.zAxis[0].isEmpty()) return null
        return lookupByRpmAndSecondary(map, rpm, loadPct).takeIf { it.isFinite() }
    }

    /** Look up optimal MBT ignition advance (°BTDC) from KFZWOP at [rpm] and [loadPct]. */
    fun kfzwopAt(rpm: Double, loadPct: Double): Double? {
        val map = kfzwop ?: return null
        if (map.zAxis.isEmpty() || map.zAxis[0].isEmpty()) return null
        return lookupByRpmAndSecondary(map, rpm, loadPct).takeIf { it.isFinite() }
    }

    /** Look up MLHFM airflow (same unit as stored in MLHFM, e.g. kg/h or g/s) at [voltage]. */
    fun mlhfmAt(voltage: Double): Double? {
        val map = mlhfm ?: return null
        val col = MlhfmCurve.toColumn(map)
        if (col.yAxis.isEmpty() || col.zAxis.isEmpty()) return null
        return interpolate1d(col.yAxis, Array(col.zAxis.size) { col.zAxis[it][0] }, voltage)
            .takeIf { it.isFinite() }
    }

    /**
     * Inverse MLHFM lookup: given a mass airflow value in MLHFM's native units, find the corresponding voltage.
     */
    fun mlhfmVoltageForFlow(flow: Double): Double? {
        val map = mlhfm ?: return null
        val col = MlhfmCurve.toColumn(map)
        if (col.yAxis.isEmpty() || col.zAxis.isEmpty()) return null
        val flows = Array(col.zAxis.size) { col.zAxis[it][0] }
        return interpolate1d(flows, col.yAxis, flow).takeIf { it.isFinite() }
    }

    /** Look up MED17 RKW multiplicative fuel trim factor at [rpm] and [loadPct]. */
    fun rkwAt(rpm: Double, loadPct: Double): Double? {
        val map = rkw ?: rkwTables.values.firstOrNull() ?: return null
        if (map.zAxis.isEmpty() || map.zAxis[0].isEmpty()) return null
        return lookupByRpmAndSecondary(map, rpm, loadPct).takeIf { it.isFinite() && it > 0.0 }
    }

    /** Converts this snapshot into the [Me7Simulator.CalibrationSet] used by PLSOL/RLSOL. */
    fun toMe7CalibrationSet(defaultLdrxn: Double = 191.0): Me7Simulator.CalibrationSet =
        Me7Simulator.CalibrationSet(
            kfpbrk = kfpbrk,
            kfldrl = kfldrl,
            kfldimx = kfldimx,
            kfmiop = kfmiop,
            kfmirl = kfmirl,
            kfurl = kfurlFallback,
            kfurlMap = kfurl,
            kfprg = kfprgFallback,
            kfprgMap = kfprg,
            ldrxn = ldrxnAt(5000.0) ?: defaultLdrxn
        )

    /** Summary of every calibration map that differs between `this` (base) and [candidate] (draft). */
    fun diffAgainst(candidate: EcuCalibrationSnapshot): List<MapChangeSummary> {
        val changes = mutableListOf<MapChangeSummary>()
        fun compareMap(name: String, unit: String, a: Map3d?, b: Map3d?) {
            if (a == null || b == null) return
            val rows = minOf(a.zAxis.size, b.zAxis.size)
            val cols = minOf(a.zAxis.firstOrNull()?.size ?: 0, b.zAxis.firstOrNull()?.size ?: 0)
            if (rows == 0 || cols == 0) return
            var changedCells = 0
            var totalCells = 0
            var maxSignedDelta = 0.0
            var sumDelta = 0.0
            for (r in 0 until rows) {
                for (c in 0 until cols) {
                    val va = a.zAxis[r][c]
                    val vb = b.zAxis[r][c]
                    if (!va.isFinite() || !vb.isFinite()) continue
                    totalCells++
                    val d = vb - va
                    if (abs(d) > 1e-4) {
                        changedCells++
                        sumDelta += d
                        if (abs(d) > abs(maxSignedDelta)) maxSignedDelta = d
                    }
                }
            }
            // Also detect axis breakpoint edits even if Z values were untouched
            val xAxisChanged = a.xAxis.size == b.xAxis.size && a.xAxis.indices.any { abs(b.xAxis[it] - a.xAxis[it]) > 1e-4 }
            val yAxisChanged = a.yAxis.size == b.yAxis.size && a.yAxis.indices.any { abs(b.yAxis[it] - a.yAxis[it]) > 1e-4 }
            if (changedCells > 0 || xAxisChanged || yAxisChanged) {
                val meanDelta = if (changedCells > 0) sumDelta / changedCells else 0.0
                changes += MapChangeSummary(
                    mapName = name,
                    unit = unit,
                    cellsChanged = changedCells,
                    totalCells = totalCells,
                    maxSignedDelta = maxSignedDelta,
                    meanSignedDelta = meanDelta,
                    axesChanged = xAxisChanged || yAxisChanged
                )
            }
        }
        fun compareScalar(name: String, unit: String, a: Double?, b: Double?) {
            if (a == null || b == null || !a.isFinite() || !b.isFinite()) return
            val d = b - a
            if (abs(d) > 1e-6) {
                changes += MapChangeSummary(name, unit, 1, 1, d, d, axesChanged = false)
            }
        }

        compareMap("LDRXN", "%", ldrxn, candidate.ldrxn)
        compareMap("KFLDHBN", "PR", kfldhbn, candidate.kfldhbn)
        compareMap("KFTARX", "", kftarx, candidate.kftarx)
        compareMap("KLMDMXNMOT", "%", klmdmxnmot, candidate.klmdmxnmot)
        compareMap("KFMDRLMXNMOT", "%", kfmdrlmxnmot, candidate.kfmdrlmxnmot)
        compareMap("KFRLXTSRN", "%", kfrlxtsrn, candidate.kfrlxtsrn)
        compareMap("KFVNTUXS", "PR", kfvntuxs, candidate.kfvntuxs)
        compareMap("KFVVTVATU", "PR", kfvvtvatu, candidate.kfvvtvatu)
        compareScalar("PVDSRXABS", "hPa", pvdsrxabs, candidate.pvdsrxabs)
        compareScalar("MDNORM", "Nm", mdnorm, candidate.mdnorm)
        compareMap("KFMIOP", "%", kfmiop, candidate.kfmiop)
        compareMap("KFMIRL", "%", kfmirl, candidate.kfmirl)
        compareMap("KFLDRL", "%", kfldrl, candidate.kfldrl)
        compareMap("KFLDIMX", "%", kfldimx, candidate.kfldimx)
        compareMap("BstCtl_rIntglLimAmbT_M", "%", imxAmbOffset, candidate.imxAmbOffset)
        compareMap("KFLDRQ0", "", kfldrq0, candidate.kfldrq0)
        compareMap("KFLDRQ1", "", kfldrq1, candidate.kfldrq1)
        compareMap("KFLDRQ2", "", kfldrq2, candidate.kfldrq2)
        compareMap("LDRQ0DY", "", ldrq0dy, candidate.ldrq0dy)
        compareMap("LDRQ1DY", "", ldrq1dy, candidate.ldrq1dy)
        compareMap("LDRQ1ST", "", ldrq1st, candidate.ldrq1st)
        compareScalar("LDRQ0S", "", ldrq0s, candidate.ldrq0s)
        compareMap("KFURL", "%/hPa", kfurl, candidate.kfurl)
        compareMap("KFPRG", "hPa", kfprg, candidate.kfprg)
        compareMap("KFPBRK", "", kfpbrk, candidate.kfpbrk)
        compareMap("MLHFM", "", mlhfm, candidate.mlhfm)
        compareScalar("KRKTE", "ms/%", krkte, candidate.krkte)
        compareScalar("KRKTE_PFI", "ms/%", krktePfi, candidate.krktePfi)
        compareScalar("KRKTE_GDI", "ms/%", krkteGdi, candidate.krkteGdi)
        compareMap("TVUB", "ms", tvub, candidate.tvub)
        compareMap("PFI_SPLIT_WARM", "", pfiSplitWarm, candidate.pfiSplitWarm)
        compareMap("RKW", "", rkw, candidate.rkw)
        compareMap("KFLBTS", "λ", kflbts, candidate.kflbts)
        compareScalar("TABGBTS", "°C", tabgbts, candidate.tabgbts)
        compareMap("LAMFA", "λ", lamfa, candidate.lamfa)
        compareMap("KFZW", "°", kfzw, candidate.kfzw)
        compareMap("KFZWOP", "°", kfzwop, candidate.kfzwop)
        return changes
    }

    companion object {

        private val profileJson = Json { ignoreUnknownKeys = true }

        /** Loads the primary bundled profile for [platform] so headless runs resolve platform-specific XDF names. */
        fun defaultProfileFor(platform: EcuPlatform): ConfigurationProfile? {
            val resourcePath = when (platform) {
                EcuPlatform.ME7 -> "/profiles/MBox.mxtprofile.json"
                EcuPlatform.MED17 -> "/profiles/MED17_162_RS3_TTRS_2_5T.mxtprofile.json"
                EcuPlatform.MED9 -> "/profiles/MED9_Golf_GTI_2_0_TFSI.mxtprofile.json"
                EcuPlatform.MOTRONIC -> "/profiles/Motronic_18T_AGU.mxtprofile.json"
            }
            val stream = EcuCalibrationSnapshot::class.java.getResourceAsStream(resourcePath) ?: return null
            return runCatching {
                stream.bufferedReader().use { profileJson.decodeFromString(ConfigurationProfile.serializer(), it.readText()) }
            }.getOrNull()
        }

        /**
         * Builds a snapshot by parsing [binFile] with [definitions] and resolving slots from the
         * currently configured [data.preferences.MapPreference]s, falling back to [profile] (defaults
         * to the bundled profile for [platform]) and dimension-safe standard Bosch map matching.
         */
        fun fromBin(
            binFile: File,
            definitions: List<TableDefinition>,
            platform: EcuPlatform,
            label: String = binFile.name,
            profile: ConfigurationProfile? = defaultProfileFor(platform),
            displacementLiters: Double = profile?.primaryFueling?.displacement
                ?: if (platform == EcuPlatform.MED17) 2.48 else 2.7,
            cylinders: Int = profile?.primaryFueling?.numCylinders
                ?: if (platform == EcuPlatform.MED17) 5 else 6,
            ds1MapSwitchLabel: String = "Gasoline 0",
            hack5120: Boolean = false
        ): EcuCalibrationSnapshot {
            val mapList = FileInputStream(binFile).use { BinParser.parseToList(it, definitions) }
            return fromMapList(
                mapList = mapList,
                platform = platform,
                label = label,
                binFile = binFile,
                profile = profile,
                displacementLiters = displacementLiters,
                cylinders = cylinders,
                ds1MapSwitchLabel = ds1MapSwitchLabel,
                hack5120 = hack5120
            )
        }

        /**
         * Builds a snapshot from an already-parsed [mapList] using the active [data.preferences.MapPreference]s
         * plus [profile] and dimension-safe name fallbacks.
         */
        fun fromMapList(
            mapList: List<Pair<TableDefinition, Map3d>>,
            platform: EcuPlatform,
            label: String,
            binFile: File? = null,
            profile: ConfigurationProfile? = defaultProfileFor(platform),
            displacementLiters: Double = profile?.primaryFueling?.displacement
                ?: if (platform == EcuPlatform.MED17) 2.48 else 2.7,
            cylinders: Int = profile?.primaryFueling?.numCylinders
                ?: if (platform == EcuPlatform.MED17) 5 else 6,
            ds1MapSwitchLabel: String = "Gasoline 0",
            hack5120: Boolean = false
        ): EcuCalibrationSnapshot {
            val effectiveHack5120 = platform == EcuPlatform.ME7 &&
                (hack5120 || domain.model.me7.Hack5120Mode.detectHintFromBin(mapList) != null)
            fun scaleZ(m: Map3d, factor: Double): Map3d = Map3d(
                m.xAxis.copyOf(),
                m.yAxis.copyOf(),
                Array(m.zAxis.size) { r -> Array(m.zAxis[r].size) { c -> m.zAxis[r][c] * factor } }
            )
            fun scaleX(m: Map3d, factor: Double): Map3d = Map3d(
                Array(m.xAxis.size) { i -> m.xAxis[i] * factor },
                m.yAxis.copyOf(),
                Array(m.zAxis.size) { r -> m.zAxis[r].copyOf() }
            )
            fun byProfile(key: String): Map3d? {
                val ref: MapDefinitionRef = profile?.mapDefinitions?.get(key) ?: return null
                val exact = mapList.firstOrNull { (d, m) ->
                    d.tableName == ref.tableName &&
                        (ref.tableDescription.isEmpty() || d.tableDescription == ref.tableDescription) &&
                        (ref.unit.isEmpty() || d.zAxis.unit == ref.unit) &&
                        m.zAxis.isNotEmpty()
                }?.second
                if (exact != null) return exact
                return mapList.firstOrNull { (d, m) ->
                    d.tableName.equals(ref.tableName, ignoreCase = true) && m.zAxis.isNotEmpty()
                }?.second
            }

            fun isCodewordOrSwitch(d: TableDefinition): Boolean {
                val n = d.tableName.lowercase()
                return n.contains("code word") || n.contains("codeword") || n.startsWith("cw")
            }

            fun byName2d(vararg names: String): Map3d? {
                fun is2d(m: Map3d) = m.zAxis.size >= 2 && (m.zAxis.firstOrNull()?.size ?: 0) >= 2
                for (name in names) {
                    val exact = mapList.firstOrNull { (d, m) ->
                        d.tableName.equals(name, ignoreCase = true) && is2d(m) && !isCodewordOrSwitch(d)
                    }?.second
                    if (exact != null) return exact
                }
                for (name in names) {
                    val contains = mapList.firstOrNull { (d, m) ->
                        !isCodewordOrSwitch(d) && is2d(m) &&
                            (d.tableName.contains(name, ignoreCase = true) ||
                                d.tableDescription.contains(name, ignoreCase = true))
                    }?.second
                    if (contains != null) return contains
                }
                return null
            }

            fun byNameAny(vararg names: String): Map3d? {
                for (name in names) {
                    val exact = mapList.firstOrNull { (d, m) ->
                        d.tableName.equals(name, ignoreCase = true) && m.zAxis.isNotEmpty() && !isCodewordOrSwitch(d)
                    }?.second
                    if (exact != null) return exact
                }
                for (name in names) {
                    val contains = mapList.firstOrNull { (d, m) ->
                        !isCodewordOrSwitch(d) && m.zAxis.isNotEmpty() &&
                            (d.tableName.contains(name, ignoreCase = true) ||
                                d.tableDescription.contains(name, ignoreCase = true))
                    }?.second
                    if (contains != null) return contains
                }
                return null
            }

            fun byScalar(vararg names: String, preferUnitContains: String? = null): Map3d? {
                fun isScalar(m: Map3d) = m.zAxis.size == 1 && (m.zAxis.firstOrNull()?.size ?: 0) == 1
                if (preferUnitContains != null) {
                    for (name in names) {
                        val preferred = mapList.firstOrNull { (d, m) ->
                            d.tableName.equals(name, ignoreCase = true) && isScalar(m) && !isCodewordOrSwitch(d) &&
                                d.zAxis.unit.contains(preferUnitContains, ignoreCase = true)
                        }?.second
                        if (preferred != null) return preferred
                    }
                }
                for (name in names) {
                    val exact = mapList.firstOrNull { (d, m) ->
                        d.tableName.equals(name, ignoreCase = true) && isScalar(m) && !isCodewordOrSwitch(d)
                    }?.second
                    if (exact != null) return exact
                }
                for (name in names) {
                    val contains = mapList.firstOrNull { (d, m) ->
                        !isCodewordOrSwitch(d) && isScalar(m) &&
                            (d.tableName.contains(name, ignoreCase = true) ||
                                d.tableDescription.contains(name, ignoreCase = true))
                    }?.second
                    if (contains != null) return contains
                }
                return null
            }

            fun isAxisView(d: TableDefinition): Boolean {
                val desc = d.tableDescription.trim().lowercase()
                return desc == "x axis" || desc == "y axis"
            }

            fun byBoschSymbol(
                vararg symbols: String,
                require2d: Boolean = false,
                requireScalar: Boolean = false,
                preferNameContains: String? = null
            ): Map3d? {
                fun dimsOk(m: Map3d): Boolean = when {
                    requireScalar -> m.zAxis.size == 1 && (m.zAxis.firstOrNull()?.size ?: 0) == 1
                    require2d -> m.zAxis.size >= 2 && (m.zAxis.firstOrNull()?.size ?: 0) >= 2
                    else -> m.zAxis.isNotEmpty() && (m.zAxis.firstOrNull()?.size ?: 0) >= 1
                }
                fun matchesSymbol(d: TableDefinition, sym: String): Boolean {
                    val tn = d.tableName.trim()
                    val td = d.tableDescription.trim()
                    return tn.equals(sym, ignoreCase = true) ||
                        tn.startsWith("$sym ", ignoreCase = true) ||
                        tn.startsWith("$sym(", ignoreCase = true) ||
                        tn.startsWith("${sym}_", ignoreCase = true) ||
                        td.equals(sym, ignoreCase = true) ||
                        td.startsWith("$sym ", ignoreCase = true) ||
                        td.startsWith("$sym[", ignoreCase = true)
                }
                for (sym in symbols) {
                    val candidates = mapList.filter { (d, m) ->
                        !isCodewordOrSwitch(d) && !isAxisView(d) && dimsOk(m) && matchesSymbol(d, sym)
                    }
                    if (candidates.isEmpty()) continue
                    if (preferNameContains != null) {
                        candidates.firstOrNull { (d, _) ->
                            d.tableName.contains(preferNameContains, ignoreCase = true)
                        }?.second?.let { return it }
                    }
                    return candidates.first().second
                }
                return null
            }

            fun findLdrxn(): Map3d? {
                val candidates = mapList.filter { (d, m) ->
                    if (isCodewordOrSwitch(d) || isAxisView(d) || m.zAxis.isEmpty()) return@filter false
                    val tn = d.tableName.trim()
                    if (tn.contains("LDRXNZK", ignoreCase = true)) return@filter false
                    tn.equals("LDRXN", ignoreCase = true) ||
                        tn.startsWith("LDRXN ", ignoreCase = true) ||
                        tn.startsWith("LDRXN(", ignoreCase = true) ||
                        tn.startsWith("LDRXN_", ignoreCase = true)
                }
                if (candidates.isEmpty()) return null
                // Exclude PSI / bar display aliases (many 5120 XDFs define both % load and (PSI) views)
                val nonPressureAliases = candidates.filterNot { (d, _) ->
                    d.tableDescription.contains("psi", ignoreCase = true) ||
                        d.zAxis.unit.contains("psi", ignoreCase = true) ||
                        d.zAxis.unit.equals("bar", ignoreCase = true) ||
                        d.tableDescription.contains("(bar)", ignoreCase = true)
                }.ifEmpty { candidates }
                fun maxZ(m: Map3d) = m.zAxis.flatMap { it.asList() }.filter { it.isFinite() }.maxOrNull() ?: 0.0
                // Prefer relative-load (%) with largest numeric scale (~120..400% vs ~15..55 PSI)
                val pctUnit = nonPressureAliases.filter { (d, _) -> d.zAxis.unit.contains("%") }
                if (pctUnit.isNotEmpty()) return pctUnit.maxByOrNull { (_, m) -> maxZ(m) }?.second
                return nonPressureAliases.maxByOrNull { (_, m) -> maxZ(m) }?.second
            }

            fun scalar(map: Map3d?): Double? =
                map?.zAxis?.firstOrNull()?.firstOrNull()?.takeIf { it.isFinite() && it > 0.0 }

            val rawKfmiopPair = KfmiopPreferences.resolveIn(mapList)
                ?: mapList.firstOrNull { (d, m) -> (d.tableName.equals("KFMIOP", true) || d.tableName.equals("KFLMIOP", true)) && m.zAxis.size >= 2 }
            val rawKfmiop = rawKfmiopPair?.second ?: byProfile("KFMIOP") ?: byName2d("KFMIOP", "KFLMIOP", "Opt eng tq")
            val kfmiop = rawKfmiop?.let {
                val swap = ui.screens.kfmiop.KfmiopAxisConvention.storedRpmOnX(rawKfmiopPair?.first, platform)
                ui.screens.kfmiop.KfmiopAxisConvention.normalize(it, swap)
            }
            val kfmirl = KfmirlPreferences.resolveIn(mapList)?.second ?: byProfile("KFMIRL") ?: byName2d("KFMIRL", "Tgt filling")
            val ldrxn = byProfile("LDRXN") ?: findLdrxn()
            val kfldhbn = byBoschSymbol("KFLDHBN", require2d = true)
            val kftarx = if (platform == EcuPlatform.ME7) byBoschSymbol("KFTARX", require2d = true) else null
            val klmdmxnmot = if (platform == EcuPlatform.MED17) byBoschSymbol("KLMDMXNMOT") else null
            val kfmdrlmxnmot = if (platform == EcuPlatform.MED17) {
                byBoschSymbol("KFMDRLMXNMOT", "KFMDMAXNMOTS", require2d = true)
            } else null
            val kfrlxtsrn = if (platform == EcuPlatform.MED17) {
                byBoschSymbol("KFRLXTSRN", require2d = true, preferNameContains = ds1MapSwitchLabel)
            } else null
            val kfvntuxs = if (platform == EcuPlatform.MED17) {
                byBoschSymbol("KFVNTUXS", require2d = true, preferNameContains = ds1MapSwitchLabel)
            } else null
            val kfvvtvatu = if (platform == EcuPlatform.MED17) {
                byBoschSymbol("KFVVTVATU", require2d = true, preferNameContains = ds1MapSwitchLabel)
            } else null
            val pvdsrxabs = if (platform == EcuPlatform.MED17) {
                scalar(byBoschSymbol("PVDSRXABS", requireScalar = true))
            } else null
            val mdnorm = if (platform == EcuPlatform.MED17) {
                scalar(byBoschSymbol("MDNORM", requireScalar = true))
            } else null
            val ds1BoostTarget = if (platform == EcuPlatform.MED17) {
                byBoschSymbol("DS1_BoostTarget", "BstCtl_pTgt", preferNameContains = ds1MapSwitchLabel)
            } else null
            val rawKfurlPair = KfurlPreferences.resolveIn(mapList)
                ?: mapList.firstOrNull { (d, m) -> d.tableName.equals("KFURL", ignoreCase = true) && m.zAxis.isNotEmpty() }
            val rawKfurl = rawKfurlPair?.second ?: byProfile("KFURL") ?: byNameAny("KFURL")
            val kfurl = rawKfurl?.let { m ->
                val maxU = m.zAxis.flatMap { it.asList() }.filter { it.isFinite() }.maxOrNull() ?: 0.0
                if (effectiveHack5120 && maxU > 0.17) scaleZ(m, 0.5) else m
            }
            val rawKfprgPair = KfprgPreferences.resolveIn(mapList)
                ?: mapList.firstOrNull { (d, m) -> d.tableName.equals("KFPRG", ignoreCase = true) && m.zAxis.isNotEmpty() }
            val rawKfprg = rawKfprgPair?.second ?: byProfile("KFPRG") ?: byNameAny("KFPRG")
            val kfprg = rawKfprg?.let { m ->
                val prgSlope = domain.model.me7.Hack5120Mode.linearSlope(rawKfprgPair?.first?.zAxis)
                val isNativeKfprg = prgSlope == null || prgSlope < 0.055
                if (effectiveHack5120 && isNativeKfprg) scaleZ(m, 2.0) else m
            }
            val kfpbrk = KfpbrkPreferences.resolveIn(mapList)?.second ?: byProfile("KFPBRK") ?: byName2d("KFPBRK")
            val kfldrl = KfldrlPreferences.resolveIn(mapList)?.second ?: byProfile("KFLDRL") ?: byName2d("KFLDRL")
            val rawKfldimxPair = KfldimxPreferences.resolveIn(mapList)
                ?: mapList.firstOrNull { (d, m) -> d.tableName.equals("KFLDIMX", ignoreCase = true) && m.zAxis.size >= 2 }
            val rawKfldimx = rawKfldimxPair?.second ?: byProfile("KFLDIMX") ?: byName2d("KFLDIMX")
            val kfldimx = rawKfldimx?.let { m ->
                val xSlope = domain.model.me7.Hack5120Mode.linearSlope(rawKfldimxPair?.first?.xAxis)
                val xMax = m.xAxis.maxOrNull() ?: 0.0
                // On 5120 ME7 with native stock KFLDIMX axis (~0.039063 hPa/count, max <= 650 hPa),
                // un-halve X-axis to physical mbar so physical relPressureMbar queries align!
                if (effectiveHack5120 && xMax in 100.0..650.0 && (xSlope == null || xSlope < 0.055)) scaleX(m, 2.0) else m
            }
            val imxAmbOffset = if (platform == EcuPlatform.MED17) {
                byBoschSymbol("BstCtl_rIntglLimAmbT_M", require2d = true)
            } else null
            fun resolvePidMap(spec: domain.model.me7.Me7ProtectionMaps.Me7MapSpec, prefPair: Pair<TableDefinition, Map3d>?, key: String): Map3d? {
                val pair = if (effectiveHack5120) {
                    domain.model.me7.Me7ProtectionMaps.resolve(mapList, spec, hack5120 = true) ?: prefPair
                } else prefPair
                val m = pair?.second ?: byProfile(key) ?: byName2d(key) ?: return null
                var out = m
                if (effectiveHack5120) {
                    val zSlope = domain.model.me7.Hack5120Mode.linearSlope(pair?.first?.zAxis)
                    if (zSlope != null && zSlope > 0.035) out = scaleZ(out, 0.5)
                    if (spec == domain.model.me7.Me7ProtectionMaps.Me7MapSpec.KFLDRQ2) {
                        val xMax = out.xAxis.maxOrNull() ?: 0.0
                        if (xMax in 100.0..420.0) out = scaleX(out, 2.0)
                    }
                }
                return out
            }
            val kfldrq0 = Kfldrq0Preferences.resolveIn(mapList)?.second ?: byProfile("KFLDRQ0") ?: byName2d("KFLDRQ0")
            val kfldrq1 = Kfldrq1Preferences.resolveIn(mapList)?.second ?: byProfile("KFLDRQ1") ?: byName2d("KFLDRQ1")
            val kfldrq2 = resolvePidMap(domain.model.me7.Me7ProtectionMaps.Me7MapSpec.KFLDRQ2, Kfldrq2Preferences.resolveIn(mapList), "KFLDRQ2")
            val ldrq0dy = if (platform == EcuPlatform.ME7) resolvePidMap(domain.model.me7.Me7ProtectionMaps.Me7MapSpec.LDRQ0DY, null, "LDRQ0DY") ?: byBoschSymbol("LDRQ0DY") else null
            val ldrq1dy = if (platform == EcuPlatform.ME7) resolvePidMap(domain.model.me7.Me7ProtectionMaps.Me7MapSpec.LDRQ1DY, null, "LDRQ1DY") ?: byBoschSymbol("LDRQ1DY") else null
            val ldrq1st = if (platform == EcuPlatform.ME7) resolvePidMap(domain.model.me7.Me7ProtectionMaps.Me7MapSpec.LDRQ1ST, null, "LDRQ1ST") ?: byBoschSymbol("LDRQ1ST") else null
            val ldrq0s = if (platform == EcuPlatform.ME7) {
                val resolved0s = if (effectiveHack5120) {
                    domain.model.me7.Me7ProtectionMaps.resolve(mapList, domain.model.me7.Me7ProtectionMaps.Me7MapSpec.LDRQ0S, hack5120 = true)
                } else null
                val raw0s = scalar(resolved0s?.second ?: byBoschSymbol("LDRQ0S", requireScalar = true))
                val zSlope = domain.model.me7.Hack5120Mode.linearSlope(resolved0s?.first?.zAxis)
                if (effectiveHack5120 && raw0s != null && zSlope != null && zSlope > 0.035) raw0s * 0.5 else raw0s
            } else null
            val mlhfm = MlhfmPreferences.resolveIn(mapList)?.second ?: byProfile("MLHFM") ?: byNameAny("MLHFM")
            val krkteMap = KrktePreferences.resolveIn(mapList)?.second ?: byProfile("KRKTE") ?: byProfile("KRKATE") ?: byScalar("KRKTE", "KRKATE", preferUnitContains = "ms")
            val krktePfiMap = KrktePfiPreferences.resolveIn(mapList)?.second ?: byProfile("KRKTE_PFI") ?: byScalar("KRKTE_PFI", "KRKATEPFI", preferUnitContains = "ms")
            val krkteGdiMap = KrkteGdiPreferences.resolveIn(mapList)?.second ?: byProfile("KRKTE_GDI") ?: byScalar("KRKTE_GDI", "KRKATE", preferUnitContains = "ms")
            val tvub = TvubPfiPreferences.resolveIn(mapList)?.second ?: byProfile("TVUB_PFI") ?: byNameAny("TVUB", "TVUBAT")
            val pfiSplitWarm = if (platform == EcuPlatform.MED17) {
                byProfile("PFI_SPLIT_WARM") ?: byName2d("InjSys_facPrtnPfiGdiHomNrmWrm_GM", "PFI share normal op HOM warm")
            } else null
            val rkw = if (platform == EcuPlatform.MED17 && ds1MapSwitchLabel != "Gasoline 0") {
                byBoschSymbol("InjSys_RelMCorHom1_MAP", require2d = true, preferNameContains = ds1MapSwitchLabel)
                    ?: RkwPreferences.resolveIn(mapList)?.second
                    ?: byProfile("RKW")
                    ?: byName2d("InjSys_RelMCorHom1_MAP", "RKW")
            } else {
                RkwPreferences.resolveIn(mapList)?.second ?: byProfile("RKW") ?: byName2d("InjSys_RelMCorHom1_MAP", "RKW")
            }
            // Prefer lambda-unit KFLBTS over AFR-unit display aliases in dual-view ME7 XDFs
            val kflbts = run {
                val btsCandidates = mapList.filter { (d, m) ->
                    !isCodewordOrSwitch(d) && !isAxisView(d) && m.zAxis.size >= 2 && (m.zAxis.firstOrNull()?.size ?: 0) >= 2 &&
                        (d.tableName.startsWith("KFLBTS", ignoreCase = true) || d.tableDescription.startsWith("KFLBTS", ignoreCase = true))
                }
                val switchFiltered = if (platform == EcuPlatform.MED17) {
                    btsCandidates.filter { (d, _) -> d.tableName.contains(ds1MapSwitchLabel, ignoreCase = true) }.ifEmpty { btsCandidates }
                } else btsCandidates
                val nonAfr = switchFiltered.filterNot { (d, m) ->
                    d.tableName.contains("afr", ignoreCase = true) ||
                        d.zAxis.unit.contains("afr", ignoreCase = true) ||
                        (m.zAxis.flatMap { it.asList() }.filter { it.isFinite() }.maxOrNull() ?: 0.0) > 5.0
                }.ifEmpty { switchFiltered }
                nonAfr.firstOrNull()?.second ?: byBoschSymbol(
                    "KFLBTS",
                    require2d = true,
                    preferNameContains = if (platform == EcuPlatform.MED17) ds1MapSwitchLabel else null
                )
            }
            val tabgbts = if (platform == EcuPlatform.ME7) scalar(byBoschSymbol("TABGBTS", requireScalar = true)) else null
            val lamfa = byBoschSymbol("LAMFA", require2d = true)
            val kfzw = if (platform == EcuPlatform.MED17 && ds1MapSwitchLabel != "Gasoline 0") {
                mapList.firstOrNull { (d, m) ->
                    m.zAxis.size >= 2 && (m.zAxis.firstOrNull()?.size ?: 0) >= 2 &&
                        d.tableDescription.contains("IgCtl_agGDIout_GM", ignoreCase = true) &&
                        d.tableName.contains(ds1MapSwitchLabel, ignoreCase = true)
                }?.second
                    ?: KfzwPreferences.resolveIn(mapList)?.second
                    ?: byProfile("KFZW")
                    ?: byName2d("KFZW", "IgCtl_agGDIout_GM_0_")
            } else {
                KfzwPreferences.resolveIn(mapList)?.second ?: byProfile("KFZW") ?: byName2d("KFZW", "IgCtl_agGDIout_GM_0_")
            }
            val kfzwop = KfzwopPreferences.resolveIn(mapList)?.second ?: byProfile("KFZWOP") ?: byName2d("KFZWOP", "TrqMod_agOpt_GM")

            return EcuCalibrationSnapshot(
                label = label,
                platform = platform,
                binFile = binFile,
                kfmiop = kfmiop,
                kfmirl = kfmirl,
                ldrxn = ldrxn,
                kfldhbn = kfldhbn,
                kftarx = kftarx,
                klmdmxnmot = klmdmxnmot,
                kfmdrlmxnmot = kfmdrlmxnmot,
                kfrlxtsrn = kfrlxtsrn,
                kfvntuxs = kfvntuxs,
                kfvvtvatu = kfvvtvatu,
                pvdsrxabs = pvdsrxabs,
                mdnorm = mdnorm,
                ds1BoostTarget = ds1BoostTarget,
                kfurl = kfurl,
                kfprg = kfprg,
                kfpbrk = kfpbrk,
                kfldrl = kfldrl,
                kfldimx = kfldimx,
                imxAmbOffset = imxAmbOffset,
                kfldrq0 = kfldrq0,
                kfldrq1 = kfldrq1,
                kfldrq2 = kfldrq2,
                ldrq0dy = ldrq0dy,
                ldrq1dy = ldrq1dy,
                ldrq1st = ldrq1st,
                ldrq0s = ldrq0s,
                mlhfm = mlhfm,
                krkte = scalar(krkteMap),
                krktePfi = scalar(krktePfiMap),
                krkteGdi = scalar(krkteGdiMap),
                tvub = tvub,
                pfiSplitWarm = pfiSplitWarm,
                rkw = rkw,
                kflbts = kflbts,
                tabgbts = tabgbts,
                lamfa = lamfa,
                kfzw = kfzw,
                kfzwop = kfzwop,
                displacementLiters = displacementLiters,
                cylinders = cylinders
            )
        }

        /** Heuristic: RPM axis reaches higher numeric values (~5000–7500) than load/torque/pressure/WGDC. */
        internal fun isRpmOnXAxis(map: Map3d): Boolean {
            if (map.xAxis.size <= 1) return false
            if (map.yAxis.size <= 1) return true
            val xMax = map.xAxis.maxOrNull() ?: 0.0
            val yMax = map.yAxis.maxOrNull() ?: 0.0
            return xMax > yMax
        }

        internal fun lookupByRpmAndSecondary(map: Map3d, rpm: Double, secondary: Double): Double {
            if (map.xAxis.size <= 1 && map.yAxis.size <= 1) {
                return map.zAxis.firstOrNull()?.firstOrNull() ?: 0.0
            }
            if (map.xAxis.size <= 1) {
                val values = Array(map.zAxis.size) { map.zAxis[it][0] }
                val axis = map.yAxis
                val query = if ((axis.maxOrNull() ?: 0.0) >= 2000.0) rpm else secondary
                return interpolate1d(axis, values, query)
            }
            if (map.yAxis.size <= 1) {
                val values = map.zAxis[0]
                val axis = map.xAxis
                val query = if ((axis.maxOrNull() ?: 0.0) >= 2000.0) rpm else secondary
                return interpolate1d(axis, values, query)
            }
            return if (isRpmOnXAxis(map)) {
                map.lookup(rpm, secondary)
            } else {
                map.lookup(secondary, rpm)
            }
        }

        internal fun lookup1dByRpm(map: Map3d, rpm: Double): Double? {
            if (map.zAxis.isEmpty()) return null
            return when {
                map.yAxis.size > 1 && map.xAxis.size <= 1 ->
                    interpolate1d(map.yAxis, Array(map.zAxis.size) { map.zAxis[it][0] }, rpm)
                map.xAxis.size > 1 && map.yAxis.size <= 1 ->
                    interpolate1d(map.xAxis, map.zAxis[0], rpm)
                map.xAxis.size <= 1 && map.yAxis.size <= 1 ->
                    map.zAxis[0].firstOrNull()
                else -> lookupByRpmAndSecondary(map, rpm, 0.0)
            }
        }

        internal fun interpolate1d(axis: Array<Double>, values: Array<Double>, query: Double): Double {
            val n = minOf(axis.size, values.size)
            if (n == 0) return Double.NaN
            if (n == 1) return values[0]
            val ascending = axis[n - 1] >= axis[0]
            if (ascending) {
                if (query <= axis[0]) return values[0]
                if (query >= axis[n - 1]) return values[n - 1]
                for (i in 0 until n - 1) {
                    val x0 = axis[i]
                    val x1 = axis[i + 1]
                    if (query in x0..x1) {
                        val span = x1 - x0
                        return if (span == 0.0) values[i] else values[i] + (values[i + 1] - values[i]) * ((query - x0) / span)
                    }
                }
                return values[n - 1]
            } else {
                if (query >= axis[0]) return values[0]
                if (query <= axis[n - 1]) return values[n - 1]
                for (i in 0 until n - 1) {
                    val x0 = axis[i]
                    val x1 = axis[i + 1]
                    if (query in x1..x0) {
                        val span = x1 - x0
                        return if (span == 0.0) values[i] else values[i] + (values[i + 1] - values[i]) * ((query - x0) / span)
                    }
                }
                return values[n - 1]
            }
        }
    }
}

/** Describes how a single calibration map changed between Base and Candidate BINs. */
data class MapChangeSummary(
    val mapName: String,
    val unit: String,
    val cellsChanged: Int,
    val totalCells: Int,
    val maxSignedDelta: Double,
    val meanSignedDelta: Double,
    val axesChanged: Boolean
)
