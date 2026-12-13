package domain.model.pfi

import data.contract.Med17LogFileContract
import data.contract.Med17LogFileContract.Header
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.krkte.KrkteCalculator
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Status of an injector at a given operating point.
 */
enum class InjectorStatus {
    /** Both injectors within safe limits. */
    OK,
    /** DI on-time is within 80–100% of the HPFP limit. */
    DI_NEAR_LIMIT,
    /** DI on-time exceeds the HPFP limit. */
    DI_OVER_LIMIT,
    /** PFI on-time exceeds 85% of the available injection window. */
    PFI_NEAR_LIMIT
}

enum class GridValueProvenance {
    MEASURED,
    INTERPOLATED,
    DEFAULT_CURVE
}

enum class PressureCompensationMode {
    REFERENCE_TO_OPERATING,
    ALREADY_COMPENSATED
}

/**
 * Pressure context for KRKATE values entered at a known reference pressure.
 *
 * PFI pressures are gauge values; injector differential pressure is rail minus
 * manifold pressure. GDI rail pressures are absolute.
 */
data class InjectionPressureContext(
    val mode: PressureCompensationMode = PressureCompensationMode.REFERENCE_TO_OPERATING,
    val referencePfiDifferentialBar: Double = 4.0,
    val operatingPfiRailGaugeBar: Double = 4.0,
    val operatingManifoldGaugeBar: Double = 0.0,
    val referenceGdiRailBarAbsolute: Double = 240.0,
    val operatingGdiRailBarAbsolute: Double = 240.0
) {
    val operatingPfiDifferentialBar: Double
        get() = operatingPfiRailGaugeBar - operatingManifoldGaugeBar

    fun validate() {
        if (mode == PressureCompensationMode.ALREADY_COMPENSATED) return
        require(referencePfiDifferentialBar.isFinite() && referencePfiDifferentialBar > 0.0) {
            "PFI reference differential pressure must be finite and positive"
        }
        require(operatingPfiDifferentialBar.isFinite() && operatingPfiDifferentialBar > 0.0) {
            "PFI operating differential pressure must be positive (rail gauge pressure must exceed manifold pressure)"
        }
        require(referenceGdiRailBarAbsolute.isFinite() && referenceGdiRailBarAbsolute > 0.0) {
            "GDI reference rail pressure must be finite and positive"
        }
        require(operatingGdiRailBarAbsolute.isFinite() && operatingGdiRailBarAbsolute > 0.0) {
            "GDI operating rail pressure must be finite and positive"
        }
    }

    fun effectivePortKrkte(referenceKrkte: Double): Double {
        validate()
        return if (mode == PressureCompensationMode.ALREADY_COMPENSATED) {
            referenceKrkte
        } else {
            referenceKrkte * sqrt(referencePfiDifferentialBar / operatingPfiDifferentialBar)
        }
    }

    fun effectiveDirectKrkte(referenceKrkte: Double): Double {
        validate()
        return if (mode == PressureCompensationMode.ALREADY_COMPENSATED) {
            referenceKrkte
        } else {
            referenceKrkte * sqrt(referenceGdiRailBarAbsolute / operatingGdiRailBarAbsolute)
        }
    }
}

data class InjectionOnTimeResult(
    val pfiSharePercent: Double,
    val portOnTimeMs: Double,
    val directOnTimeMs: Double,
    val availableWindowMs: Double,
    val effectivePortKrkte: Double,
    val effectiveDirectKrkte: Double,
    val status: InjectorStatus
)

/**
 * A single row of an RPM sweep timing table.
 */
data class RpmSweepRow(
    val rpm: Double,
    val pfiSharePercent: Double,
    val portOnTimeMs: Double,
    val directOnTimeMs: Double,
    val totalFuelMs: Double,
    val status: InjectorStatus
)

/**
 * BIN KRKATE context resolved from the loaded MED17 BIN + optional DS1 log
 * (`ethanolpercent` and `mapswitch`).
 */
data class BinKrkateContext(
    val mapSwitchIndex: Int?,
    val ethanolPercent: Double?,
    val pfiGasKrkate: Double?,
    val pfiEthKrkate: Double?,
    val blendedPfiKrkate: Double?,
    val gdiGasKrkate: Double?,
    val gdiEthKrkate: Double?,
    val blendedGdiKrkate: Double?,
    val sourceDescription: String
)

/**
 * Result of log-driven PFI share auto-tuning from real DS1 logs (`ti_l`,
 * `InjSys_facPrtnPfiTar`, `ethanolpercent`, `mapswitch`) + BIN E0/E100 KRKATEs.
 */
data class LogDrivenPfiTuneResult(
    val reverseResult: ReversePfiResult,
    val loggedDiOnTime2d: Array<DoubleArray>,
    val predictedDiOnTime2d: Array<DoubleArray>,
    val predictedPfiDuty2d: Array<DoubleArray>,
    val sampleCounts: Array<IntArray>,
    val measuredCells: Int,
    val overTargetCells: Int,
    val maxLoggedDiMs: Double,
    val ethanolPercent: Double?,
    val mapSwitch: Int?
)

/**
 * Result of the reverse PFI share calculator: for each (RPM, load) cell,
 * the suggested PFI share that keeps DI on-time at or below a target.
 */
data class ReversePfiResult(
    val rpmAxis: DoubleArray,
    val loadAxis: DoubleArray,
    val suggestedPfiShare: Array<DoubleArray>,
    val constraintFlags: Array<Array<InjectorStatus>>
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is ReversePfiResult) return false
        return rpmAxis.contentEquals(other.rpmAxis) &&
            loadAxis.contentEquals(other.loadAxis) &&
            suggestedPfiShare.contentDeepEquals(other.suggestedPfiShare) &&
            constraintFlags.contentDeepEquals(other.constraintFlags)
    }

    override fun hashCode(): Int {
        var h = rpmAxis.contentHashCode()
        h = 31 * h + loadAxis.contentHashCode()
        h = 31 * h + suggestedPfiShare.contentDeepHashCode()
        h = 31 * h + constraintFlags.contentDeepHashCode()
        return h
    }
}

/**
 * Result of an RPM-dependent PFI share calculation.
 *
 * @property rpmAxis          RPM breakpoints (sorted ascending)
 * @property pfiSharePercent  PFI share at each RPM breakpoint (0–100 %)
 * @property loggedRpmAxis    RPM breakpoints extracted from log data (null when no log was used)
 * @property loggedPfiPercent PFI share from log at each [loggedRpmAxis] point (null when no log)
 */
data class PfiShareResult(
    val rpmAxis: DoubleArray,
    val pfiSharePercent: DoubleArray,
    val loggedRpmAxis: DoubleArray? = null,
    val loggedPfiPercent: DoubleArray? = null
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PfiShareResult) return false
        return rpmAxis.contentEquals(other.rpmAxis) &&
            pfiSharePercent.contentEquals(other.pfiSharePercent) &&
            loggedRpmAxis.contentNullEquals(other.loggedRpmAxis) &&
            loggedPfiPercent.contentNullEquals(other.loggedPfiPercent)
    }

    override fun hashCode(): Int {
        var h = rpmAxis.contentHashCode()
        h = 31 * h + pfiSharePercent.contentHashCode()
        h = 31 * h + (loggedRpmAxis?.contentHashCode() ?: 0)
        h = 31 * h + (loggedPfiPercent?.contentHashCode() ?: 0)
        return h
    }

    private fun DoubleArray?.contentNullEquals(other: DoubleArray?): Boolean = when {
        this == null && other == null -> true
        this != null && other != null -> contentEquals(other)
        else -> false
    }
}

/**
 * Result of a 2D RPM × Load PFI share calculation.
 *
 * @property rpmAxis             RPM breakpoints (sorted ascending)
 * @property loadAxis            Load breakpoints (sorted ascending, %)
 * @property pfiSharePercent2d   PFI share grid [rpmIdx][loadIdx] in percent (0–100)
 * @property sampleCounts        Per-cell sample count [rpmIdx][loadIdx]
 * @property totalSamples        Total log samples processed
 * @property rpmOnlyCurve        1D RPM-only curve for backward compatibility
 */
data class PfiShare2dResult(
    val rpmAxis: DoubleArray,
    val loadAxis: DoubleArray,
    val pfiSharePercent2d: Array<DoubleArray>,
    val sampleCounts: Array<IntArray>,
    val totalSamples: Int,
    val rpmOnlyCurve: PfiShareResult,
    val effectiveSampleWeights: Array<DoubleArray> = emptyArray(),
    val provenance: Array<Array<GridValueProvenance>> = emptyArray()
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is PfiShare2dResult) return false
        return rpmAxis.contentEquals(other.rpmAxis) &&
            loadAxis.contentEquals(other.loadAxis) &&
            pfiSharePercent2d.contentDeepEquals(other.pfiSharePercent2d) &&
            sampleCounts.contentDeepEquals(other.sampleCounts) &&
            totalSamples == other.totalSamples &&
            rpmOnlyCurve == other.rpmOnlyCurve &&
            effectiveSampleWeights.contentDeepEquals(other.effectiveSampleWeights) &&
            provenance.contentDeepEquals(other.provenance)
    }

    override fun hashCode(): Int {
        var h = rpmAxis.contentHashCode()
        h = 31 * h + loadAxis.contentHashCode()
        h = 31 * h + pfiSharePercent2d.contentDeepHashCode()
        h = 31 * h + sampleCounts.contentDeepHashCode()
        h = 31 * h + totalSamples
        h = 31 * h + rpmOnlyCurve.hashCode()
        h = 31 * h + effectiveSampleWeights.contentDeepHashCode()
        h = 31 * h + provenance.contentDeepHashCode()
        return h
    }
}

/**
 * Computes RPM-dependent PFI share curves for MED17 dual-injection systems.
 *
 * MED17 2.5T (RS3 / TTRS) uses `InjSys_facPrtnPfi` (0 = pure GDI, 1 = pure PFI)
 * to control the port-vs-direct fuel split.  Real-world behaviour ramps PFI share
 * up towards torque peak, holds steady through the mid-range, then sharply declines
 * towards redline where GDI alone can support the required fuel mass.
 *
 * ## Typical default shape (RS3 2.5T)
 * ```
 *   RPM   1000  2000  3000  4000  4500  5000  5500  6000  6500  7000
 *   PFI%    30    40    50    58    60    60    60    55    35    20
 * ```
 */
object PfiShareCalculator {

    /** Default RPM axis covering idle → redline for the 2.5T 5-cylinder. */
    val DEFAULT_RPM_AXIS = doubleArrayOf(
        1000.0, 2000.0, 3000.0, 4000.0, 4500.0,
        5000.0, 5500.0, 6000.0, 6500.0, 7000.0
    )

    /** Default PFI share (%) matching [DEFAULT_RPM_AXIS]. */
    val DEFAULT_PFI_SHARE = doubleArrayOf(
        30.0, 40.0, 50.0, 58.0, 60.0,
        60.0, 60.0, 55.0, 35.0, 20.0
    )

    /**
     * Build an RPM-dependent PFI share curve.
     *
     * If [targetPfiShare] is `null` the [DEFAULT_PFI_SHARE] is linearly interpolated
     * onto [rpmAxis].  Otherwise [rpmAxis] and [targetPfiShare] must be the same length
     * and are returned directly after validation.
     *
     * @param rpmAxis         RPM breakpoints (must be sorted ascending, at least 1 element)
     * @param targetPfiShare  Desired PFI share (0–100 %) at each RPM point, or null for defaults
     * @return [PfiShareResult] with the computed curve
     */
    fun calculateRpmDependentShare(
        rpmAxis: DoubleArray = DEFAULT_RPM_AXIS,
        targetPfiShare: DoubleArray? = null
    ): PfiShareResult {
        require(rpmAxis.isNotEmpty()) { "RPM axis must not be empty" }
        require(isStrictlyIncreasingFinite(rpmAxis)) {
            "RPM axis must contain finite, strictly increasing values"
        }

        val share = if (targetPfiShare != null) {
            require(targetPfiShare.size == rpmAxis.size) {
                "targetPfiShare (${targetPfiShare.size}) must match rpmAxis (${rpmAxis.size})"
            }
            require(targetPfiShare.all { it.isFinite() && it in 0.0..100.0 }) {
                "targetPfiShare must contain finite values between 0 and 100%"
            }
            targetPfiShare.copyOf()
        } else {
            // Interpolate default curve onto the requested RPM axis
            DoubleArray(rpmAxis.size) { i ->
                interpolateClamped(rpmAxis[i], DEFAULT_RPM_AXIS, DEFAULT_PFI_SHARE)
            }
        }

        return PfiShareResult(rpmAxis.copyOf(), share)
    }

    /**
     * Extract actual PFI share from MED17 log data and return a smoothed RPM→PFI curve.
     *
     * Reads [Header.RPM_COLUMN_HEADER] and [Header.PFI_SPLIT_FACTOR_HEADER] from the
     * log map. Overrun fuel-cut frames (`B_sa > 0.5` or both `ti_l`/`te_l <= 0.05 ms`)
     * are excluded. When [Header.THROTTLE_PLATE_ANGLE_HEADER] (`wdkba`) is present and
     * the log contains WOT rows (`wdkba >= minThrottlePercent`), only WOT rows are averaged
     * so cruise/lift-off rows do not pull high-RPM PFI share down into artificial dips;
     * cruise-only logs with zero WOT rows gracefully fall back to all non-fuel-cut rows.
     */
    fun refineFromLog(
        logData: Map<Header, List<Double>>,
        minThrottlePercent: Double = 80.0
    ): PfiShareResult {
        val rpmColumn = logData[Header.RPM_COLUMN_HEADER]
        val pfiColumn = logData[Header.PFI_SPLIT_FACTOR_HEADER]

        if (rpmColumn.isNullOrEmpty() || pfiColumn.isNullOrEmpty()) {
            return calculateRpmDependentShare()
        }

        val rowCount = minOf(rpmColumn.size, pfiColumn.size)
        val throttleColumn = logData[Header.THROTTLE_PLATE_ANGLE_HEADER]
        val hasWotRows = throttleColumn != null && (0 until minOf(rowCount, throttleColumn.size)).any { i ->
            val rpm = rpmColumn[i]
            val pfi = pfiColumn[i]
            val wdk = throttleColumn[i]
            rpm.isFinite() && rpm > 0.0 && pfi.isFinite() && pfi in 0.0..1.0 &&
                wdk.isFinite() && wdk >= minThrottlePercent && !isFuelCutRow(logData, i)
        }

        // Bucket into 500 RPM bins
        data class Bucket(var sum: Double = 0.0, var count: Int = 0)

        val buckets = mutableMapOf<Int, Bucket>()
        for (i in 0 until rowCount) {
            val rpm = rpmColumn[i]
            val pfi = pfiColumn[i]
            if (!rpm.isFinite() || rpm <= 0.0 || !pfi.isFinite() || pfi !in 0.0..1.0) continue
            if (isFuelCutRow(logData, i)) continue
            if (hasWotRows) {
                val wdk = throttleColumn?.getOrNull(i)
                if (wdk == null || !wdk.isFinite() || wdk < minThrottlePercent) continue
            }
            val key = (rpm / RPM_BUCKET_SIZE).toInt() * RPM_BUCKET_SIZE
            val b = buckets.getOrPut(key) { Bucket() }
            b.sum += pfi
            b.count++
        }

        if (buckets.isEmpty()) {
            return calculateRpmDependentShare()
        }

        val sortedKeys = buckets.keys.sorted()
        val logRpm = DoubleArray(sortedKeys.size) { sortedKeys[it].toDouble() }
        val logPfi = DoubleArray(sortedKeys.size) { i ->
            val b = buckets[sortedKeys[i]]!!
            (b.sum / b.count * 100.0).coerceIn(0.0, 100.0)   // factor → %
        }

        val defaultResult = calculateRpmDependentShare()

        return PfiShareResult(
            rpmAxis = defaultResult.rpmAxis,
            pfiSharePercent = defaultResult.pfiSharePercent,
            loggedRpmAxis = logRpm,
            loggedPfiPercent = logPfi
        )
    }

    /** True when the log frame is in overrun fuel cut (`B_sa == 1`) or zero fuel delivery (`ti_l` and `te_l` both <= 0.05 ms). */
    internal fun isFuelCutRow(logData: Map<Header, List<Double>>, index: Int): Boolean {
        val bSa = logData[Header.FUEL_CUT_HEADER]?.getOrNull(index)
        if (bSa != null && bSa.isFinite() && bSa > 0.5) return true
        val diTime = logData[Header.FUEL_INJECTOR_ON_TIME_HEADER]?.getOrNull(index)
        val pfiTime = logData[Header.PFI_INJECTION_TIME_HEADER]?.getOrNull(index)
        if (diTime != null && pfiTime != null && diTime.isFinite() && pfiTime.isFinite() &&
            diTime <= 0.05 && pfiTime <= 0.05
        ) {
            return true
        }
        return false
    }

    /** Choose standard (20–200%) or extended high-boost (20–360%) load bins based on logged peak load. */
    fun selectLoadBinsForLog(logData: Map<Header, List<Double>>): DoubleArray {
        val maxLoad = logData[Header.ENGINE_LOAD_HEADER]
            ?.asSequence()
            ?.filter { it.isFinite() && it > 0.0 }
            ?.maxOrNull() ?: 0.0
        return if (maxLoad > 210.0) EXTENDED_2D_LOAD_BINS else DEFAULT_2D_LOAD_BINS
    }

    /**
     * Resolve E0 Gasoline & E100 Ethanol `KRKATE` (DI) and `KRKATEPFI` (PFI) from the loaded
     * MED17 BIN and blend them according to the DS1 log's active `mapswitch` and `ethanolpercent`.
     */
    fun resolveBinKrkateContext(
        maps: List<Pair<TableDefinition, Map3d>>,
        logData: Map<Header, List<Double>>? = null,
        minThrottlePercent: Double = 80.0
    ): BinKrkateContext? {
        if (maps.isEmpty()) return null

        val ethPct = logData?.let { extractLoggedEthanolPercent(it, minThrottlePercent) }
        val mapSw = logData?.let { extractLoggedMapSwitch(it, minThrottlePercent) }
        val ethFrac = ((ethPct ?: 0.0) / 100.0).coerceIn(0.0, 1.0)

        val mapByAddr = maps.associateBy { it.first.zAxis.address }
        fun readScalar(def: TableDefinition?): Double? {
            if (def == null) return null
            val m = mapByAddr[def.zAxis.address]?.second ?: return null
            val v = m.zAxis.firstOrNull()?.firstOrNull() ?: return null
            return v.takeIf { it.isFinite() && it > 0.0 }
        }

        val pfiSlots = KrkteCalculator.enumerateDs1Slots(maps, isGdi = false)
        val gdiSlots = KrkteCalculator.enumerateDs1Slots(maps, isGdi = true)

        fun pickSlot(slots: List<TableDefinition>, idx: Int?): TableDefinition? {
            if (slots.isEmpty()) return null
            val target = idx ?: 0
            return slots.getOrNull(target) ?: slots.first()
        }

        fun findNativeScalar(isGdi: Boolean): Double? {
            val found = maps.firstOrNull { (def, m) ->
                if (def.zAxis.rowCount > 1 || def.zAxis.columnCount > 1) return@firstOrNull false
                val text = "${def.tableDescription} ${def.tableName}"
                val isSlot = text.contains("Gasoline", ignoreCase = true) || text.contains("Ethanol", ignoreCase = true)
                if (isSlot) return@firstOrNull false
                val matches = if (isGdi) {
                    text.contains("KRKATE", ignoreCase = true) && !text.contains("KRKATEPFI", ignoreCase = true)
                } else {
                    text.contains("KRKATEPFI", ignoreCase = true)
                }
                matches && (m.zAxis.firstOrNull()?.firstOrNull()?.let { it.isFinite() && it > 0.0 } == true)
            }
            return found?.second?.zAxis?.firstOrNull()?.firstOrNull()
        }

        val pfiGas = readScalar(pickSlot(pfiSlots.gasolineSlots, mapSw)) ?: findNativeScalar(isGdi = false)
        val pfiEth = readScalar(pickSlot(pfiSlots.ethanolSlots, mapSw))
        val gdiGas = readScalar(pickSlot(gdiSlots.gasolineSlots, mapSw)) ?: findNativeScalar(isGdi = true)
        val gdiEth = readScalar(pickSlot(gdiSlots.ethanolSlots, mapSw))

        if (pfiGas == null && pfiEth == null && gdiGas == null && gdiEth == null) return null

        fun blend(gas: Double?, eth: Double?): Double? = when {
            gas != null && eth != null -> gas * (1.0 - ethFrac) + eth * ethFrac
            gas != null -> gas
            else -> eth
        }

        val blendedPfi = blend(pfiGas, pfiEth)
        val blendedGdi = blend(gdiGas, gdiEth)
        val hasDs1Slots = pfiSlots.hasSlots || gdiSlots.hasSlots
        val desc = buildString {
            if (hasDs1Slots) {
                append("DS1 Map Switch ${mapSw ?: 0}")
                if (ethPct != null && (pfiEth != null || gdiEth != null)) {
                    append(String.format(java.util.Locale.ROOT, " (E%.1f%% blend)", ethPct))
                } else if (pfiEth != null || gdiEth != null) {
                    append(" (E0 gasoline slot)")
                }
            } else {
                append("Native BIN KRKATE / KRKATEPFI")
                if (ethPct != null) {
                    append(String.format(java.util.Locale.ROOT, " · Log E%.1f%%", ethPct))
                }
            }
        }

        return BinKrkateContext(
            mapSwitchIndex = mapSw,
            ethanolPercent = ethPct,
            pfiGasKrkate = pfiGas,
            pfiEthKrkate = pfiEth,
            blendedPfiKrkate = blendedPfi,
            gdiGasKrkate = gdiGas,
            gdiEthKrkate = gdiEth,
            blendedGdiKrkate = blendedGdi,
            sourceDescription = desc
        )
    }

    /** Extract median WOT (or overall) ethanol percentage from DS1 log `ethanolpercent`. */
    fun extractLoggedEthanolPercent(
        logData: Map<Header, List<Double>>,
        minThrottlePercent: Double = 80.0
    ): Double? {
        val ethCol = logData[Header.ETHANOL_CONTENT_HEADER] ?: return null
        val wdkCol = logData[Header.THROTTLE_PLATE_ANGLE_HEADER]
        val wotVals = mutableListOf<Double>()
        val allVals = mutableListOf<Double>()
        for (i in ethCol.indices) {
            val v = ethCol[i]
            if (!v.isFinite() || v !in 0.0..100.0) continue
            allVals.add(v)
            val wdk = wdkCol?.getOrNull(i)
            if (wdk != null && wdk.isFinite() && wdk >= minThrottlePercent) {
                wotVals.add(v)
            }
        }
        val pool = if (wotVals.isNotEmpty()) wotVals else allVals
        if (pool.isEmpty()) return null
        pool.sort()
        return pool[pool.size / 2]
    }

    /** Extract modal WOT (or overall) DS1 map-switch index from `mapswitch`. */
    fun extractLoggedMapSwitch(
        logData: Map<Header, List<Double>>,
        minThrottlePercent: Double = 80.0
    ): Int? {
        val msCol = logData[Header.MAP_SWITCH_HEADER] ?: return null
        val wdkCol = logData[Header.THROTTLE_PLATE_ANGLE_HEADER]
        val wotCounts = mutableMapOf<Int, Int>()
        val allCounts = mutableMapOf<Int, Int>()
        for (i in msCol.indices) {
            val v = msCol[i]
            if (!v.isFinite() || v < 0.0 || v > 20.0) continue
            val idx = v.roundToInt()
            allCounts[idx] = (allCounts[idx] ?: 0) + 1
            val wdk = wdkCol?.getOrNull(i)
            if (wdk != null && wdk.isFinite() && wdk >= minThrottlePercent) {
                wotCounts[idx] = (wotCounts[idx] ?: 0) + 1
            }
        }
        val counts = if (wotCounts.isNotEmpty()) wotCounts else allCounts
        return counts.maxByOrNull { it.value }?.key
    }

    /**
     * Auto-tune a suggested 2D PFI share table directly from real DS1 log measurements
     * (`ti_l` DI on-time, `InjSys_facPrtnPfiTar` PFI share, `rl_w` load, `nmot_w` RPM)
     * plus BIN ethanol-blended `KRKATEPFI` & `KRKATE`.
     *
     * At every measured `(RPM, Load)` cell:
     *   `totalDiEquivalentMs = loggedDiMs / (1 - loggedPfiFraction)`
     *   If `loggedDiMs > targetDiOnTimeMs` (or when `preserveSafeLoggedShare == false`),
     *   solves `suggestedPfiFraction = 1 - targetDiOnTimeMs / totalDiEquivalentMs`
     *   so DI on-time lands on `targetDiOnTimeMs` (e.g., 6.0 ms DAZA / 5.0 ms DNWA),
     *   and cross-checks predicted PFI duty% using `effectivePortKrkte / effectiveDirectKrkte`.
     * Unmeasured cells fall back to the analytical [reverseCalculate] grid.
     */
    fun autoTunePfiFromLog(
        logData: Map<Header, List<Double>>,
        targetDiOnTimeMs: Double,
        rpmBins: DoubleArray,
        loadBins: DoubleArray,
        portKrkte: Double,
        directKrkte: Double,
        diMaxOnTimeMs: Double = targetDiOnTimeMs,
        pressureContext: InjectionPressureContext? = null,
        targetLambda: Double = 1.0,
        portDeadTimeMs: Double = 0.0,
        diWindowCrankDeg: Double? = null,
        minThrottlePercent: Double = 80.0,
        preserveSafeLoggedShare: Boolean = true
    ): LogDrivenPfiTuneResult {
        val baseline = reverseCalculate(
            targetDiOnTimeMs = targetDiOnTimeMs,
            rpmBins = rpmBins,
            loadBins = loadBins,
            portKrkte = portKrkte,
            directKrkte = directKrkte,
            diMaxOnTimeMs = diMaxOnTimeMs,
            pressureContext = pressureContext,
            targetLambda = targetLambda,
            portDeadTimeMs = portDeadTimeMs,
            diWindowCrankDeg = diWindowCrankDeg
        )

        val context = pressureContext ?: InjectionPressureContext()
        val effectivePortKrkte = context.effectivePortKrkte(portKrkte)
        val effectiveDirectKrkte = context.effectiveDirectKrkte(directKrkte)
        val krkteRatio = effectivePortKrkte / effectiveDirectKrkte

        val rpmCol = logData[Header.RPM_COLUMN_HEADER].orEmpty()
        val loadCol = logData[Header.ENGINE_LOAD_HEADER].orEmpty()
        val pfiCol = logData[Header.PFI_SPLIT_FACTOR_HEADER].orEmpty()
        val diCol = logData[Header.FUEL_INJECTOR_ON_TIME_HEADER].orEmpty()
        val wdkCol = logData[Header.THROTTLE_PLATE_ANGLE_HEADER]

        val rowCount = minOf(rpmCol.size, loadCol.size, pfiCol.size, diCol.size)
        val hasWot = wdkCol != null && (0 until minOf(rowCount, wdkCol.size)).any { i ->
            wdkCol[i].isFinite() && wdkCol[i] >= minThrottlePercent && !isFuelCutRow(logData, i)
        }

        val diSums = Array(rpmBins.size) { DoubleArray(loadBins.size) }
        val pfiSums = Array(rpmBins.size) { DoubleArray(loadBins.size) }
        val weights = Array(rpmBins.size) { DoubleArray(loadBins.size) }
        val counts = Array(rpmBins.size) { IntArray(loadBins.size) }
        var maxLoggedDi = 0.0

        for (i in 0 until rowCount) {
            if (isFuelCutRow(logData, i)) continue
            if (hasWot) {
                val wdk = wdkCol?.getOrNull(i)
                if (wdk == null || !wdk.isFinite() || wdk < minThrottlePercent) continue
            }
            val rpm = rpmCol[i]
            val load = loadCol[i]
            val pfi = pfiCol[i]
            val diMs = diCol[i]
            if (!rpm.isFinite() || !load.isFinite() || !pfi.isFinite() || !diMs.isFinite()) continue
            if (rpm <= 0.0 || load <= 0.0 || pfi !in 0.0..0.99 || diMs <= 0.05) continue

            if (diMs > maxLoggedDi) maxLoggedDi = diMs

            val rWeights = interpolatedBinWeights(rpm, rpmBins)
            val lWeights = interpolatedBinWeights(load, loadBins)
            for ((rIdx, rW) in rWeights) {
                for ((lIdx, lW) in lWeights) {
                    val w = rW * lW
                    diSums[rIdx][lIdx] += diMs * w
                    pfiSums[rIdx][lIdx] += pfi * w
                    weights[rIdx][lIdx] += w
                    counts[rIdx][lIdx]++
                }
            }
        }

        val shares = Array(rpmBins.size) { r -> baseline.suggestedPfiShare[r].copyOf() }
        val flags = Array(rpmBins.size) { r -> baseline.constraintFlags[r].copyOf() }
        val loggedDi2d = Array(rpmBins.size) { DoubleArray(loadBins.size) { Double.NaN } }
        val predictedDi2d = Array(rpmBins.size) { DoubleArray(loadBins.size) }
        val predictedPfiDuty2d = Array(rpmBins.size) { DoubleArray(loadBins.size) }
        var measuredCells = 0
        var overTargetCells = 0

        for (r in rpmBins.indices) {
            val rpm = rpmBins[r]
            val availableWindow = 120_000.0 / rpm
            val rpmDiLimit = if (diWindowCrankDeg != null) {
                minOf(diMaxOnTimeMs, (diWindowCrankDeg / (6.0 * rpm)) * 1000.0)
            } else diMaxOnTimeMs
            val effectiveTargetDi = minOf(targetDiOnTimeMs, rpmDiLimit)

            for (l in loadBins.indices) {
                if (weights[r][l] > 0.0) {
                    measuredCells++
                    val loggedDi = diSums[r][l] / weights[r][l]
                    val loggedPfiFrac = (pfiSums[r][l] / weights[r][l]).coerceIn(0.0, 0.99)
                    loggedDi2d[r][l] = loggedDi

                    val totalDiEquiv = loggedDi / (1.0 - loggedPfiFrac)
                    val requiredDiFrac = min(1.0, effectiveTargetDi / totalDiEquiv)
                    val solvedPfiFrac = (1.0 - requiredDiFrac).coerceIn(0.0, 1.0)
                    val suggestedPfiFrac = if (loggedDi > effectiveTargetDi) {
                        overTargetCells++
                        maxOf(loggedPfiFrac, solvedPfiFrac)
                    } else if (preserveSafeLoggedShare) {
                        loggedPfiFrac
                    } else {
                        solvedPfiFrac
                    }

                    shares[r][l] = suggestedPfiFrac * 100.0
                    val predDi = totalDiEquiv * (1.0 - suggestedPfiFrac)
                    val predPfiMs = if (suggestedPfiFrac > 0.0) {
                        totalDiEquiv * suggestedPfiFrac * krkteRatio + portDeadTimeMs
                    } else 0.0
                    predictedDi2d[r][l] = predDi
                    predictedPfiDuty2d[r][l] = (predPfiMs / availableWindow) * 100.0

                    flags[r][l] = when {
                        predDi > rpmDiLimit + 1e-6 -> InjectorStatus.DI_OVER_LIMIT
                        predDi > rpmDiLimit * DI_NEAR_LIMIT_FRACTION -> InjectorStatus.DI_NEAR_LIMIT
                        predPfiMs > availableWindow * PFI_NEAR_LIMIT_FRACTION -> InjectorStatus.PFI_NEAR_LIMIT
                        else -> InjectorStatus.OK
                    }
                } else {
                    val shareFrac = (shares[r][l] / 100.0).coerceIn(0.0, 1.0)
                    val load = loadBins[l]
                    val enrichment = 1.0 / targetLambda
                    val predDi = load * enrichment * (1.0 - shareFrac) * effectiveDirectKrkte
                    val predPfiMs = if (shareFrac > 0.0) {
                        load * enrichment * shareFrac * effectivePortKrkte + portDeadTimeMs
                    } else 0.0
                    predictedDi2d[r][l] = predDi
                    predictedPfiDuty2d[r][l] = (predPfiMs / availableWindow) * 100.0
                }
            }
        }

        return LogDrivenPfiTuneResult(
            reverseResult = ReversePfiResult(
                rpmAxis = rpmBins.copyOf(),
                loadAxis = loadBins.copyOf(),
                suggestedPfiShare = shares,
                constraintFlags = flags
            ),
            loggedDiOnTime2d = loggedDi2d,
            predictedDiOnTime2d = predictedDi2d,
            predictedPfiDuty2d = predictedPfiDuty2d,
            sampleCounts = counts,
            measuredCells = measuredCells,
            overTargetCells = overTargetCells,
            maxLoggedDiMs = maxLoggedDi,
            ethanolPercent = extractLoggedEthanolPercent(logData, minThrottlePercent),
            mapSwitch = extractLoggedMapSwitch(logData, minThrottlePercent)
        )
    }

    // ── RPM Sweep Timing Table ──────────────────────────────────────────

    /** Threshold (fraction of DI max on-time) above which DI is flagged near-limit. */
    private const val DI_NEAR_LIMIT_FRACTION = 0.80

    /** Threshold (fraction of available injection window) above which PFI is flagged near-limit. */
    private const val PFI_NEAR_LIMIT_FRACTION = 0.85

    /**
     * Compute a table of DI/PFI injection on-times across the RPM range at a fixed load.
     *
     * For each RPM step the PFI share is looked up from [pfiShareCurve] and
     * multiplied by [loadPercent] and the respective KRKTE values to yield
     * port and direct injector on-times.
     *
     * @param rpmStart       First RPM in the sweep (default 1000)
     * @param rpmEnd         Last RPM in the sweep (default 7000)
     * @param rpmStep        RPM increment between rows (default 500)
     * @param loadPercent    Fixed engine load for the sweep (default 100 %)
     * @param pfiShareCurve  1D RPM→PFI% curve to look up PFI share
     * @param portKrkte      KRKTE for port injectors (ms/%)
     * @param directKrkte    KRKTE for GDI injectors (ms/%)
     * @param diMaxOnTimeMs  Max DI on-time before HPFP limit (default 6.0 ms)
     * @param portFuelPressureBar  PFI fuel rail pressure in bar gauge (default 4.0 for 2.5T)
     * @param boostPressureBar     Boost pressure in bar gauge (default 0.0 = atmospheric).
     *                             When > 0, PFI flow is corrected for reduced ΔP:
     *                             `correction = √((P_fuel - P_boost) / P_fuel)`.
     *                             Per MED17 FR (FRLFSDP): injector flow ∝ √ΔP.
     * @return ordered list of [RpmSweepRow], one per RPM step
     */
    fun calculateRpmSweep(
        rpmStart: Double = 1000.0,
        rpmEnd: Double = 7000.0,
        rpmStep: Double = 500.0,
        loadPercent: Double = 100.0,
        pfiShareCurve: PfiShareResult,
        portKrkte: Double,
        directKrkte: Double,
        diMaxOnTimeMs: Double = 6.0,
        portFuelPressureBar: Double = 4.0,
        boostPressureBar: Double = 0.0,
        pressureContext: InjectionPressureContext? = null,
        targetLambda: Double = 1.0,
        portDeadTimeMs: Double = 0.0,
        diWindowCrankDeg: Double? = null
    ): List<RpmSweepRow> {
        require(rpmStart.isFinite() && rpmStart > 0.0) { "rpmStart must be finite and positive" }
        require(rpmEnd.isFinite() && rpmEnd >= rpmStart) {
            "rpmEnd must be finite and greater than or equal to rpmStart"
        }
        require(rpmStep.isFinite() && rpmStep > 0.0) { "rpmStep must be finite and positive" }
        require(loadPercent.isFinite() && loadPercent >= 0.0) {
            "loadPercent must be finite and non-negative"
        }
        require(portKrkte.isFinite() && portKrkte > 0) { "portKrkte must be finite and positive" }
        require(directKrkte.isFinite() && directKrkte > 0) {
            "directKrkte must be finite and positive"
        }
        require(diMaxOnTimeMs.isFinite() && diMaxOnTimeMs > 0.0) {
            "diMaxOnTimeMs must be finite and positive"
        }
        require(targetLambda.isFinite() && targetLambda > 0.0) {
            "targetLambda must be finite and positive"
        }
        require(portDeadTimeMs.isFinite() && portDeadTimeMs >= 0.0) {
            "portDeadTimeMs must be finite and non-negative"
        }
        require(diWindowCrankDeg == null || (diWindowCrankDeg.isFinite() && diWindowCrankDeg > 0.0)) {
            "diWindowCrankDeg must be finite and positive"
        }
        require(pfiShareCurve.rpmAxis.isNotEmpty() &&
            isStrictlyIncreasingFinite(pfiShareCurve.rpmAxis)) {
            "PFI share curve RPM axis must contain finite, strictly increasing values"
        }
        require(pfiShareCurve.pfiSharePercent.size == pfiShareCurve.rpmAxis.size &&
            pfiShareCurve.pfiSharePercent.all { it.isFinite() && it in 0.0..100.0 }) {
            "PFI share curve must contain one finite 0–100% value per RPM breakpoint"
        }

        // FRLFSDP correction: PFI flow ∝ √(ΔP_actual / ΔP_reference)
        // ΔP_reference = portFuelPressureBar (at atmospheric, boost = 0)
        // ΔP_actual = portFuelPressureBar - boostPressureBar
        val context = pressureContext ?: InjectionPressureContext(
            referencePfiDifferentialBar = portFuelPressureBar,
            operatingPfiRailGaugeBar = portFuelPressureBar,
            operatingManifoldGaugeBar = boostPressureBar
        )
        val effectivePortKrkte = context.effectivePortKrkte(portKrkte)
        val effectiveDirectKrkte = context.effectiveDirectKrkte(directKrkte)
        val enrichmentFactor = 1.0 / targetLambda

        val rows = mutableListOf<RpmSweepRow>()
        var rpm = rpmStart
        while (rpm <= rpmEnd + rpmStep * 0.01) {
            val pfiPercent = interpolateClamped(
                rpm, pfiShareCurve.rpmAxis, pfiShareCurve.pfiSharePercent
            ).coerceIn(0.0, 100.0)
            val pfiShare = pfiPercent / 100.0

            // te = (rk / targetLambda) * KRKTE * share; add PFI TVUB dead time when port share > 0
            val pfiEffective = loadPercent * enrichmentFactor * pfiShare * effectivePortKrkte
            val portOnTime = if (pfiShare > 0.0) pfiEffective + portDeadTimeMs else 0.0
            val directOnTime = loadPercent * enrichmentFactor * (1.0 - pfiShare) * effectiveDirectKrkte
            val totalFuel = portOnTime + directOnTime

            val availableWindow = if (rpm > 0) 120_000.0 / rpm else Double.MAX_VALUE
            val rpmDiLimit = if (diWindowCrankDeg != null && rpm > 0) {
                minOf(diMaxOnTimeMs, (diWindowCrankDeg / (6.0 * rpm)) * 1000.0)
            } else diMaxOnTimeMs

            val status = when {
                directOnTime > rpmDiLimit -> InjectorStatus.DI_OVER_LIMIT
                directOnTime > rpmDiLimit * DI_NEAR_LIMIT_FRACTION -> InjectorStatus.DI_NEAR_LIMIT
                portOnTime > availableWindow * PFI_NEAR_LIMIT_FRACTION -> InjectorStatus.PFI_NEAR_LIMIT
                else -> InjectorStatus.OK
            }

            rows.add(
                RpmSweepRow(
                    rpm = rpm,
                    pfiSharePercent = pfiPercent,
                    portOnTimeMs = portOnTime,
                    directOnTimeMs = directOnTime,
                    totalFuelMs = totalFuel,
                    status = status
                )
            )
            rpm += rpmStep
        }
        return rows
    }

    // ── Reverse PFI Share Calculator ────────────────────────────────────

    /**
     * Reverse-calculate the PFI share needed to keep DI on-time at or below
     * [targetDiOnTimeMs] across an RPM × load grid.
     *
     * For each cell the baseline total fuel is `load × directKrkte` (100% DI).
     * The required DI portion is `min(targetDiOnTimeMs, totalFuel)`.
     * PFI share = `1.0 − requiredDI / totalFuel`, clamped to [0, 100] %.
     *
     * @param targetDiOnTimeMs Desired maximum DI on-time (ms)
     * @param rpmBins          RPM axis for the output grid
     * @param loadBins         Load axis for the output grid
     * @param portKrkte        KRKTE for port injectors (ms/%)
     * @param directKrkte      KRKTE for GDI injectors (ms/%)
     * @param diMaxOnTimeMs    HPFP hard limit for DI on-time (default 6.0 ms)
     * @param portFuelPressureBar  PFI fuel rail pressure in bar gauge (default 4.0)
     * @param boostPressureBar     Boost pressure in bar gauge (default 0.0).
     *                             Applied via FRLFSDP correction to PFI flow.
     * @return [ReversePfiResult] with suggested PFI shares and constraint flags
     */
    fun reverseCalculate(
        targetDiOnTimeMs: Double,
        rpmBins: DoubleArray,
        loadBins: DoubleArray,
        portKrkte: Double,
        directKrkte: Double,
        diMaxOnTimeMs: Double = 6.0,
        portFuelPressureBar: Double = 4.0,
        boostPressureBar: Double = 0.0,
        pressureContext: InjectionPressureContext? = null,
        targetLambda: Double = 1.0,
        portDeadTimeMs: Double = 0.0,
        diWindowCrankDeg: Double? = null
    ): ReversePfiResult {
        require(targetDiOnTimeMs.isFinite() && targetDiOnTimeMs > 0) {
            "targetDiOnTimeMs must be finite and positive"
        }
        require(portKrkte.isFinite() && portKrkte > 0) { "portKrkte must be finite and positive" }
        require(directKrkte.isFinite() && directKrkte > 0) {
            "directKrkte must be finite and positive"
        }
        require(diMaxOnTimeMs.isFinite() && diMaxOnTimeMs > 0.0) {
            "diMaxOnTimeMs must be finite and positive"
        }
        require(targetLambda.isFinite() && targetLambda > 0.0) {
            "targetLambda must be finite and positive"
        }
        require(portDeadTimeMs.isFinite() && portDeadTimeMs >= 0.0) {
            "portDeadTimeMs must be finite and non-negative"
        }
        require(diWindowCrankDeg == null || (diWindowCrankDeg.isFinite() && diWindowCrankDeg > 0.0)) {
            "diWindowCrankDeg must be finite and positive"
        }
        require(rpmBins.isNotEmpty() && isStrictlyIncreasingFinite(rpmBins) &&
            rpmBins.all { it > 0.0 }) {
            "RPM bins must contain positive, finite, strictly increasing values"
        }
        require(loadBins.isNotEmpty() && isStrictlyIncreasingFinite(loadBins) &&
            loadBins.all { it >= 0.0 }) {
            "Load bins must contain non-negative, finite, strictly increasing values"
        }

        val context = pressureContext ?: InjectionPressureContext(
            referencePfiDifferentialBar = portFuelPressureBar,
            operatingPfiRailGaugeBar = portFuelPressureBar,
            operatingManifoldGaugeBar = boostPressureBar
        )
        val effectivePortKrkte = context.effectivePortKrkte(portKrkte)
        val effectiveDirectKrkte = context.effectiveDirectKrkte(directKrkte)
        val enrichmentFactor = 1.0 / targetLambda

        val shares = Array(rpmBins.size) { DoubleArray(loadBins.size) }
        val flags = Array(rpmBins.size) { Array(loadBins.size) { InjectorStatus.OK } }

        for (r in rpmBins.indices) {
            val rpm = rpmBins[r]
            val rpmDiLimit = if (diWindowCrankDeg != null && rpm > 0) {
                minOf(diMaxOnTimeMs, (diWindowCrankDeg / (6.0 * rpm)) * 1000.0)
            } else diMaxOnTimeMs
            val effectiveTargetDi = minOf(targetDiOnTimeMs, rpmDiLimit)

            for (l in loadBins.indices) {
                val load = loadBins[l]

                val totalFuel = load * enrichmentFactor * effectiveDirectKrkte
                if (totalFuel <= 0.0) {
                    shares[r][l] = 0.0
                    flags[r][l] = InjectorStatus.OK
                    continue
                }

                val requiredDi = min(effectiveTargetDi, totalFuel)
                val pfiShareFraction = (1.0 - requiredDi / totalFuel).coerceIn(0.0, 1.0)
                shares[r][l] = (pfiShareFraction * 100.0)

                val actualDiOnTime = load * enrichmentFactor * (1.0 - pfiShareFraction) * effectiveDirectKrkte
                val pfiOnTime = if (pfiShareFraction > 0.0) {
                    load * enrichmentFactor * pfiShareFraction * effectivePortKrkte + portDeadTimeMs
                } else 0.0
                val availableWindow = if (rpm > 0) 120_000.0 / rpm else Double.MAX_VALUE

                flags[r][l] = when {
                    actualDiOnTime > rpmDiLimit -> InjectorStatus.DI_OVER_LIMIT
                    actualDiOnTime > rpmDiLimit * DI_NEAR_LIMIT_FRACTION -> InjectorStatus.DI_NEAR_LIMIT
                    pfiOnTime > availableWindow * PFI_NEAR_LIMIT_FRACTION -> InjectorStatus.PFI_NEAR_LIMIT
                    else -> InjectorStatus.OK
                }
            }
        }

        return ReversePfiResult(
            rpmAxis = rpmBins.copyOf(),
            loadAxis = loadBins.copyOf(),
            suggestedPfiShare = shares,
            constraintFlags = flags
        )
    }

    fun calculateInjectionOnTime(
        rpm: Double,
        loadPercent: Double,
        pfiSharePercent: Double,
        portKrkte: Double,
        directKrkte: Double,
        pressureContext: InjectionPressureContext = InjectionPressureContext(),
        diMaxOnTimeMs: Double = 6.0,
        targetLambda: Double = 1.0,
        portDeadTimeMs: Double = 0.0,
        diWindowCrankDeg: Double? = null
    ): InjectionOnTimeResult {
        require(rpm.isFinite() && rpm > 0.0) { "RPM must be finite and positive" }
        require(loadPercent.isFinite() && loadPercent >= 0.0) {
            "Load must be finite and non-negative"
        }
        require(pfiSharePercent.isFinite() && pfiSharePercent in 0.0..100.0) {
            "PFI share must be finite and between 0 and 100%"
        }
        require(portKrkte.isFinite() && portKrkte > 0.0) {
            "portKrkte must be finite and positive"
        }
        require(directKrkte.isFinite() && directKrkte > 0.0) {
            "directKrkte must be finite and positive"
        }
        require(diMaxOnTimeMs.isFinite() && diMaxOnTimeMs > 0.0) {
            "diMaxOnTimeMs must be finite and positive"
        }
        require(targetLambda.isFinite() && targetLambda > 0.0) {
            "targetLambda must be finite and positive"
        }
        require(portDeadTimeMs.isFinite() && portDeadTimeMs >= 0.0) {
            "portDeadTimeMs must be finite and non-negative"
        }
        require(diWindowCrankDeg == null || (diWindowCrankDeg.isFinite() && diWindowCrankDeg > 0.0)) {
            "diWindowCrankDeg must be finite and positive"
        }

        val effectivePort = pressureContext.effectivePortKrkte(portKrkte)
        val effectiveDirect = pressureContext.effectiveDirectKrkte(directKrkte)
        val share = pfiSharePercent / 100.0
        val enrichmentFactor = 1.0 / targetLambda
        val portOnTime = if (share > 0.0) {
            loadPercent * enrichmentFactor * share * effectivePort + portDeadTimeMs
        } else 0.0
        val directOnTime = loadPercent * enrichmentFactor * (1.0 - share) * effectiveDirect
        val availableWindow = 120_000.0 / rpm
        val rpmDiLimit = if (diWindowCrankDeg != null) {
            minOf(diMaxOnTimeMs, (diWindowCrankDeg / (6.0 * rpm)) * 1000.0)
        } else diMaxOnTimeMs
        val status = when {
            directOnTime > rpmDiLimit -> InjectorStatus.DI_OVER_LIMIT
            directOnTime > rpmDiLimit * DI_NEAR_LIMIT_FRACTION -> InjectorStatus.DI_NEAR_LIMIT
            portOnTime > availableWindow * PFI_NEAR_LIMIT_FRACTION -> InjectorStatus.PFI_NEAR_LIMIT
            else -> InjectorStatus.OK
        }
        return InjectionOnTimeResult(
            pfiSharePercent = pfiSharePercent,
            portOnTimeMs = portOnTime,
            directOnTimeMs = directOnTime,
            availableWindowMs = availableWindow,
            effectivePortKrkte = effectivePort,
            effectiveDirectKrkte = effectiveDirect,
            status = status
        )
    }

    /** A single DS1 map-switched PFI share table (Warm or Avg Temp, Gasoline or Ethanol, Switch 0..9). */
    data class Ds1PfiShareSlot(
        val definition: TableDefinition,
        val map: Map3d,
        val fuelType: String,
        val mapSwitchIndex: Int,
        val isAvgTemp: Boolean
    )

    /** Catalog of all native and DS1 map-switched PFI share tables discovered in the active XDF/BIN. */
    data class Ds1PfiShareCatalog(
        val nativeWarm: Pair<TableDefinition, Map3d>?,
        val warmGasoline: List<Ds1PfiShareSlot>,
        val warmEthanol: List<Ds1PfiShareSlot>,
        val avgTempGasoline: List<Ds1PfiShareSlot>,
        val avgTempEthanol: List<Ds1PfiShareSlot>
    ) {
        val warmSwitchCount: Int get() = warmGasoline.size + warmEthanol.size
        val avgTempSwitchCount: Int get() = avgTempGasoline.size + avgTempEthanol.size
        val hasDs1Slots: Boolean get() = warmSwitchCount > 0
    }

    /** Which PFI share tables to write when committing a calculated Reverse/Auto-Tune PFI grid. */
    enum class PfiWriteScope {
        ACTIVE_SWITCH,
        ALL_ETHANOL,
        ALL_GASOLINE,
        ALL_WARM_SWITCHES,
        ALL_WARM_AND_AVG_TEMP,
        NATIVE_ONLY
    }

    private val PFI_WARM_GAS_REGEX = Regex("""^PFI share normal op HOM warm Gasoline (\d+)$""", RegexOption.IGNORE_CASE)
    private val PFI_WARM_ETH_REGEX = Regex("""^PFI share normal op HOM warm Ethanol (\d+)$""", RegexOption.IGNORE_CASE)
    private val PFI_AVG_GAS_REGEX = Regex("""^PFI share normal op HOM avg temp Gasoline (\d+)$""", RegexOption.IGNORE_CASE)
    private val PFI_AVG_ETH_REGEX = Regex("""^PFI share normal op HOM avg temp Ethanol (\d+)$""", RegexOption.IGNORE_CASE)

    /**
     * Enumerate native `PFI share normal op HOM warm` and all DS1 map-switched
     * `PFI share normal op HOM warm` / `avg temp` Gasoline 0..9 and Ethanol 0..9 tables
     * from the loaded XDF/BIN map list (both DAZA 404A/E/G/J and DNWA 404H/L).
     */
    fun enumerateDs1PfiShareTables(maps: List<Pair<TableDefinition, Map3d>>): Ds1PfiShareCatalog {
        var nativeWarm: Pair<TableDefinition, Map3d>? = null
        val warmGas = mutableListOf<Ds1PfiShareSlot>()
        val warmEth = mutableListOf<Ds1PfiShareSlot>()
        val avgGas = mutableListOf<Ds1PfiShareSlot>()
        val avgEth = mutableListOf<Ds1PfiShareSlot>()
        val seenAddrs = HashSet<Int>()

        for ((def, map) in maps) {
            if (def.zAxis.rowCount <= 1 || def.zAxis.columnCount <= 1) continue
            if (map.zAxis.isEmpty() || map.zAxis[0].isEmpty()) continue
            val title = def.tableName.trim()
            val addr = def.zAxis.address

            if (title.equals("PFI share normal op HOM warm", ignoreCase = true) && nativeWarm == null) {
                nativeWarm = def to map
                continue
            }

            PFI_WARM_GAS_REGEX.matchEntire(title)?.let { m ->
                if (seenAddrs.add(addr)) {
                    warmGas.add(Ds1PfiShareSlot(def, map, "Gasoline", m.groupValues[1].toInt(), isAvgTemp = false))
                }
                continue
            }
            PFI_WARM_ETH_REGEX.matchEntire(title)?.let { m ->
                if (seenAddrs.add(addr)) {
                    warmEth.add(Ds1PfiShareSlot(def, map, "Ethanol", m.groupValues[1].toInt(), isAvgTemp = false))
                }
                continue
            }
            PFI_AVG_GAS_REGEX.matchEntire(title)?.let { m ->
                if (seenAddrs.add(addr)) {
                    avgGas.add(Ds1PfiShareSlot(def, map, "Gasoline", m.groupValues[1].toInt(), isAvgTemp = true))
                }
                continue
            }
            PFI_AVG_ETH_REGEX.matchEntire(title)?.let { m ->
                if (seenAddrs.add(addr)) {
                    avgEth.add(Ds1PfiShareSlot(def, map, "Ethanol", m.groupValues[1].toInt(), isAvgTemp = true))
                }
                continue
            }
        }

        return Ds1PfiShareCatalog(
            nativeWarm = nativeWarm,
            warmGasoline = warmGas.sortedBy { it.mapSwitchIndex },
            warmEthanol = warmEth.sortedBy { it.mapSwitchIndex },
            avgTempGasoline = avgGas.sortedBy { it.mapSwitchIndex },
            avgTempEthanol = avgEth.sortedBy { it.mapSwitchIndex }
        )
    }

    /**
     * Resolve the exact list of `(TableDefinition, Map3d)` targets to write for a given
     * [PfiWriteScope], active log `mapSwitch`, and `ethanolPercent`.
     *
     * In [PfiWriteScope.ACTIVE_SWITCH]:
     * - `ethanolPercent >= 60%` selects `Ethanol <switch>`
     * - `ethanolPercent <= 20%` selects `Gasoline <switch>`
     * - flex blend (`20%..60%`) or unknown ethanol selects both `Gasoline <switch>` and `Ethanol <switch>`
     */
    fun resolvePfiWriteTargets(
        catalog: Ds1PfiShareCatalog,
        scope: PfiWriteScope,
        mapSwitch: Int? = null,
        ethanolPercent: Double? = null,
        includeNative: Boolean = false,
        fallbackNative: Pair<TableDefinition, Map3d>? = catalog.nativeWarm
    ): List<Pair<TableDefinition, Map3d>> {
        val chosen = mutableListOf<Pair<TableDefinition, Map3d>>()
        val seen = HashSet<Int>()
        fun add(pair: Pair<TableDefinition, Map3d>?) {
            if (pair != null && seen.add(pair.first.zAxis.address)) chosen.add(pair)
        }

        when (scope) {
            PfiWriteScope.NATIVE_ONLY -> add(fallbackNative)
            PfiWriteScope.ACTIVE_SWITCH -> {
                if (!catalog.hasDs1Slots) {
                    add(fallbackNative)
                } else {
                    val sw = mapSwitch ?: 0
                    val gas = catalog.warmGasoline.firstOrNull { it.mapSwitchIndex == sw }
                        ?: catalog.warmGasoline.firstOrNull()
                    val eth = catalog.warmEthanol.firstOrNull { it.mapSwitchIndex == sw }
                        ?: catalog.warmEthanol.firstOrNull()
                    when {
                        ethanolPercent != null && ethanolPercent >= 60.0 -> {
                            add(eth?.let { it.definition to it.map })
                        }
                        ethanolPercent != null && ethanolPercent <= 20.0 -> {
                            add(gas?.let { it.definition to it.map })
                        }
                        else -> {
                            add(gas?.let { it.definition to it.map })
                            add(eth?.let { it.definition to it.map })
                        }
                    }
                    if (includeNative) add(fallbackNative)
                }
            }
            PfiWriteScope.ALL_ETHANOL -> {
                catalog.warmEthanol.forEach { add(it.definition to it.map) }
                if (includeNative) add(fallbackNative)
            }
            PfiWriteScope.ALL_GASOLINE -> {
                catalog.warmGasoline.forEach { add(it.definition to it.map) }
                if (includeNative) add(fallbackNative)
            }
            PfiWriteScope.ALL_WARM_SWITCHES -> {
                catalog.warmGasoline.forEach { add(it.definition to it.map) }
                catalog.warmEthanol.forEach { add(it.definition to it.map) }
                if (includeNative) add(fallbackNative)
            }
            PfiWriteScope.ALL_WARM_AND_AVG_TEMP -> {
                catalog.warmGasoline.forEach { add(it.definition to it.map) }
                catalog.warmEthanol.forEach { add(it.definition to it.map) }
                catalog.avgTempGasoline.forEach { add(it.definition to it.map) }
                catalog.avgTempEthanol.forEach { add(it.definition to it.map) }
                if (includeNative) add(fallbackNative)
            }
        }
        return chosen
    }

    /**
     * Resample a [ReversePfiResult] (RPM × Load → suggested PFI share %) onto a MED17 BIN's
     * native or DS1 map-switched `PFI_SPLIT_WARM` (`InjSys_facPrtnPfiGdiHomNrmWrm_GM`) table axes.
     *
     * Fractional 8-bit `X * 1/256` maps are clamped to `255.0 / 256.0` (0.99609375) so a 100% PFI
     * cell never triggers an 8-bit max-encodable refusal in [data.writer.BinWriter].
     * When [zOnly] is `true`, returns empty X/Y axes so [data.writer.BinWriter.writeBatch] writes
     * strictly Z bytes without touching shared `InjSys_ratPrdcAirPrtnPfiAxis` / `InjSys_nHysPrtnPfiAxis`.
     */
    fun resampleForPfiSplitMap(
        reverseResult: ReversePfiResult,
        targetMap: Map3d,
        zOnly: Boolean = false
    ): Map3d {
        require(targetMap.zAxis.isNotEmpty() && targetMap.zAxis[0].isNotEmpty()) {
            "Target PFI split map has empty Z data"
        }
        val surface = Map3d(
            reverseResult.loadAxis.toTypedArray(),
            reverseResult.rpmAxis.toTypedArray(),
            reverseResult.suggestedPfiShare.map { row -> row.toTypedArray() }.toTypedArray()
        )
        val xMax = targetMap.xAxis.maxOrNull() ?: 0.0
        val yMax = targetMap.yAxis.maxOrNull() ?: 0.0
        val rpmOnX = xMax > yMax
        val targetMaxZ = targetMap.zAxis.flatMap { it.asList() }.filter { it.isFinite() }.maxOrNull() ?: 1.0
        val targetIsPercent = targetMaxZ > 1.5
        val rows = targetMap.zAxis.size
        val cols = targetMap.zAxis[0].size
        val maxFraction8Bit = 255.0 / 256.0
        val outZ = Array(rows) { r ->
            Array(cols) { c ->
                val rpm = if (rpmOnX) targetMap.xAxis[c] else targetMap.yAxis[r]
                val load = if (rpmOnX) targetMap.yAxis[r] else targetMap.xAxis[c]
                val pct = surface.lookup(load, rpm).coerceIn(0.0, 100.0)
                if (targetIsPercent) pct else (pct / 100.0).coerceAtMost(maxFraction8Bit)
            }
        }
        return if (zOnly) {
            Map3d(emptyArray(), emptyArray(), outZ)
        } else {
            Map3d(targetMap.xAxis.copyOf(), targetMap.yAxis.copyOf(), outZ)
        }
    }

    // ── Internals ────────────────────────────────────────────────────────

    private const val RPM_BUCKET_SIZE = 500

    /** Linear interpolation with clamped extrapolation (same approach as [InjectorScalingSolver]). */
    internal fun interpolateClamped(x: Double, xs: DoubleArray, ys: DoubleArray): Double {
        require(xs.size == ys.size && xs.isNotEmpty())
        if (x <= xs.first()) return ys.first()
        if (x >= xs.last()) return ys.last()

        var lo = 0
        var hi = xs.size - 1
        while (hi - lo > 1) {
            val mid = (lo + hi) / 2
            if (xs[mid] <= x) lo = mid else hi = mid
        }
        val t = (x - xs[lo]) / (xs[hi] - xs[lo])
        return ys[lo] + t * (ys[hi] - ys[lo])
    }

    private fun isStrictlyIncreasingFinite(a: DoubleArray): Boolean {
        if (a.any { !it.isFinite() }) return false
        for (i in 1 until a.size) if (a[i] <= a[i - 1]) return false
        return true
    }

    // ── 2D RPM × Load binning ───────────────────────────────────────────

    /** RPM bins for 2D grid: 1000–7000 @ 500 RPM steps. */
    val DEFAULT_2D_RPM_BINS = doubleArrayOf(
        1000.0, 1500.0, 2000.0, 2500.0, 3000.0, 3500.0,
        4000.0, 4500.0, 5000.0, 5500.0, 6000.0, 6500.0, 7000.0
    )

    /** Load bins for 2D grid: 20–200 % @ 20 % steps. */
    val DEFAULT_2D_LOAD_BINS = doubleArrayOf(
        20.0, 40.0, 60.0, 80.0, 100.0, 120.0, 140.0, 160.0, 180.0, 200.0
    )

    /** Extended load bins covering big-turbo EA855 EVO builds up to 360 % load. */
    val EXTENDED_2D_LOAD_BINS = doubleArrayOf(
        20.0, 50.0, 80.0, 110.0, 140.0, 170.0, 200.0, 240.0, 280.0, 320.0, 360.0
    )

    /**
     * Extract actual PFI share from MED17 log data, binned into a 2D RPM × Load grid.
     *
     * If the log lacks an [Header.ENGINE_LOAD_HEADER] column, falls back to a
     * [PfiShare2dResult] whose 2D grid is synthesised from the 1D RPM-only curve
     * (all load columns identical).
     *
     * @param logData Parsed MED17 log (header → column of doubles)
     * @param rpmBins RPM axis for the output grid (default [DEFAULT_2D_RPM_BINS])
     * @param loadBins Load axis for the output grid (default [DEFAULT_2D_LOAD_BINS])
     * @return [PfiShare2dResult] with the 2D grid plus a backward-compatible 1D curve
     */
    fun refineFromLog2d(
        logData: Map<Header, List<Double>>,
        rpmBins: DoubleArray = DEFAULT_2D_RPM_BINS,
        loadBins: DoubleArray = DEFAULT_2D_LOAD_BINS
    ): PfiShare2dResult {
        require(rpmBins.isNotEmpty() && isStrictlyIncreasingFinite(rpmBins) &&
            rpmBins.all { it > 0.0 }) {
            "RPM bins must contain positive, finite, strictly increasing values"
        }
        require(loadBins.isNotEmpty() && isStrictlyIncreasingFinite(loadBins) &&
            loadBins.all { it >= 0.0 }) {
            "Load bins must contain non-negative, finite, strictly increasing values"
        }
        val rpmColumn = logData[Header.RPM_COLUMN_HEADER]
        val pfiColumn = logData[Header.PFI_SPLIT_FACTOR_HEADER]
        val loadColumn = logData[Header.ENGINE_LOAD_HEADER]

        // If no RPM or PFI data, return default 2D result
        if (rpmColumn.isNullOrEmpty() || pfiColumn.isNullOrEmpty()) {
            return default2dResult(rpmBins, loadBins)
        }

        // If no load column, fall back to 1D and replicate across loads
        if (loadColumn.isNullOrEmpty()) {
            return fallbackTo1d(logData, rpmBins, loadBins)
        }

        val rowCount = minOf(rpmColumn.size, pfiColumn.size, loadColumn.size)

        val sums = Array(rpmBins.size) { DoubleArray(loadBins.size) }
        val weights = Array(rpmBins.size) { DoubleArray(loadBins.size) }
        val counts = Array(rpmBins.size) { IntArray(loadBins.size) }
        var validSamples = 0

        for (i in 0 until rowCount) {
            val rpm = rpmColumn[i]
            val load = loadColumn[i]
            val pfi = pfiColumn[i]
            if (!rpm.isFinite() || !load.isFinite() || !pfi.isFinite() ||
                rpm <= 0.0 || load <= 0.0 || pfi !in 0.0..1.0 || isFuelCutRow(logData, i)
            ) {
                continue
            }
            validSamples++

            val rpmWeights = interpolatedBinWeights(rpm, rpmBins)
            val loadWeights = interpolatedBinWeights(load, loadBins)

            for ((rpmIdx, rpmW) in rpmWeights) {
                for ((loadIdx, loadW) in loadWeights) {
                    val w = rpmW * loadW
                    sums[rpmIdx][loadIdx] += pfi * w
                    weights[rpmIdx][loadIdx] += w
                    counts[rpmIdx][loadIdx]++
                }
            }
        }

        if (validSamples == 0) {
            return fallbackTo1d(logData, rpmBins, loadBins)
        }

        val pfiPercent2d = Array(rpmBins.size) { r ->
            DoubleArray(loadBins.size) { l ->
                if (weights[r][l] > 0.0) {
                    (sums[r][l] / weights[r][l] * 100.0).coerceIn(0.0, 100.0)
                } else {
                    Double.NaN
                }
            }
        }

        val defaultCurve = calculateRpmDependentShare()
        val fallbackByRpm = DoubleArray(rpmBins.size) { row ->
            interpolateClamped(
                rpmBins[row],
                defaultCurve.rpmAxis,
                defaultCurve.pfiSharePercent
            )
        }
        interpolateEmptyCells(pfiPercent2d, counts, fallbackByRpm)
        val provenance = Array(rpmBins.size) { r ->
            Array(loadBins.size) { l ->
                when {
                    counts[r][l] > 0 -> GridValueProvenance.MEASURED
                    hasMeasuredNeighbour(counts, r, l) -> GridValueProvenance.INTERPOLATED
                    else -> GridValueProvenance.DEFAULT_CURVE
                }
            }
        }

        val rpmOnlyCurve = refineFromLog(logData)

        return PfiShare2dResult(
            rpmAxis = rpmBins.copyOf(),
            loadAxis = loadBins.copyOf(),
            pfiSharePercent2d = pfiPercent2d,
            sampleCounts = counts,
            totalSamples = validSamples,
            rpmOnlyCurve = rpmOnlyCurve,
            effectiveSampleWeights = weights,
            provenance = provenance
        )
    }

    /**
     * Find the index of the nearest bin to [value].
     */
    internal fun nearestBinIndex(value: Double, bins: DoubleArray): Int {
        var best = 0
        var bestDist = abs(value - bins[0])
        for (i in 1 until bins.size) {
            val dist = abs(value - bins[i])
            if (dist < bestDist) {
                bestDist = dist
                best = i
            }
        }
        return best
    }

    /**
     * Compute interpolated bin weights for a value.
     *
     * Instead of snapping to the single nearest bin, distributes the sample
     * between the two adjacent bins using linear basis weighting.
     *
     * Returns a list of (index, weight) pairs. Weights sum to 1.0.
     */
    internal fun interpolatedBinWeights(value: Double, bins: DoubleArray): List<Pair<Int, Double>> {
        if (bins.size <= 1) return listOf(0 to 1.0)

        if (value <= bins.first()) return listOf(0 to 1.0)
        if (value >= bins.last()) return listOf(bins.size - 1 to 1.0)

        var lo = 0
        for (i in 1 until bins.size) {
            if (bins[i] >= value) { lo = i - 1; break }
        }
        val hi = lo + 1

        val span = bins[hi] - bins[lo]
        if (span <= 0.0) return listOf(lo to 1.0)

        val t = (value - bins[lo]) / span
        return if (t < 1e-9) {
            listOf(lo to 1.0)
        } else if (t > 1.0 - 1e-9) {
            listOf(hi to 1.0)
        } else {
            listOf(lo to (1.0 - t), hi to t)
        }
    }

    /**
     * Fill NaN cells by averaging immediately measured cardinal neighbours.
     * Cells outside measured support use the RPM-dependent default curve.
     */
    internal fun interpolateEmptyCells(
        grid: Array<DoubleArray>,
        counts: Array<IntArray>,
        fallbackByRpm: DoubleArray = DoubleArray(grid.size) { 50.0 }
    ) {
        require(fallbackByRpm.size == grid.size)
        for (r in grid.indices) {
            for (l in grid[r].indices) {
                if (counts[r][l] == 0) {
                    val neighbours = mutableListOf<Double>()
                    if (r > 0 && counts[r - 1][l] > 0) neighbours.add(grid[r - 1][l])
                    if (r < grid.size - 1 && counts[r + 1][l] > 0) neighbours.add(grid[r + 1][l])
                    if (l > 0 && counts[r][l - 1] > 0) neighbours.add(grid[r][l - 1])
                    if (l < grid[r].size - 1 && counts[r][l + 1] > 0) neighbours.add(grid[r][l + 1])

                    grid[r][l] = if (neighbours.isNotEmpty()) {
                        neighbours.average()
                    } else {
                        fallbackByRpm[r]
                    }
                }
            }
        }
    }

    private fun hasMeasuredNeighbour(counts: Array<IntArray>, r: Int, l: Int): Boolean =
        (r > 0 && counts[r - 1][l] > 0) ||
            (r < counts.size - 1 && counts[r + 1][l] > 0) ||
            (l > 0 && counts[r][l - 1] > 0) ||
            (l < counts[r].size - 1 && counts[r][l + 1] > 0)

    private fun default2dResult(
        rpmBins: DoubleArray = DEFAULT_2D_RPM_BINS,
        loadBins: DoubleArray = DEFAULT_2D_LOAD_BINS
    ): PfiShare2dResult {
        val defaultCurve = calculateRpmDependentShare()
        val grid = Array(rpmBins.size) { r ->
            val pfi = interpolateClamped(rpmBins[r], defaultCurve.rpmAxis, defaultCurve.pfiSharePercent)
            DoubleArray(loadBins.size) { pfi }
        }
        return PfiShare2dResult(
            rpmAxis = rpmBins.copyOf(),
            loadAxis = loadBins.copyOf(),
            pfiSharePercent2d = grid,
            sampleCounts = Array(rpmBins.size) { IntArray(loadBins.size) },
            totalSamples = 0,
            rpmOnlyCurve = defaultCurve,
            effectiveSampleWeights = Array(rpmBins.size) { DoubleArray(loadBins.size) },
            provenance = Array(rpmBins.size) {
                Array(loadBins.size) { GridValueProvenance.DEFAULT_CURVE }
            }
        )
    }

    private fun fallbackTo1d(
        logData: Map<Header, List<Double>>,
        rpmBins: DoubleArray = DEFAULT_2D_RPM_BINS,
        loadBins: DoubleArray = DEFAULT_2D_LOAD_BINS
    ): PfiShare2dResult {
        val rpmOnlyCurve = refineFromLog(logData)
        val loggedRpm = rpmOnlyCurve.loggedRpmAxis
        val loggedPfi = rpmOnlyCurve.loggedPfiPercent
        val sourceRpm = loggedRpm ?: rpmOnlyCurve.rpmAxis
        val sourcePfi = loggedPfi ?: rpmOnlyCurve.pfiSharePercent
        val grid = Array(rpmBins.size) { r ->
            val pfi = interpolateClamped(rpmBins[r], sourceRpm, sourcePfi)
            DoubleArray(loadBins.size) { pfi }
        }
        return PfiShare2dResult(
            rpmAxis = rpmBins.copyOf(),
            loadAxis = loadBins.copyOf(),
            pfiSharePercent2d = grid,
            sampleCounts = Array(rpmBins.size) { IntArray(loadBins.size) },
            totalSamples = logData[Header.RPM_COLUMN_HEADER]?.size ?: 0,
            rpmOnlyCurve = rpmOnlyCurve,
            effectiveSampleWeights = Array(rpmBins.size) { DoubleArray(loadBins.size) },
            provenance = Array(rpmBins.size) {
                Array(loadBins.size) { GridValueProvenance.INTERPOLATED }
            }
        )
    }
}
