package domain.model.me7

import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.writer.BinWriter
import domain.math.map.Map3d
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max

/** Audit comparing a rescaled ME7 `KFMIOP` map against Level-2 torque monitor `KFMIZUFIL`. */
data class TorqueMonitorAudit(
    val totalCells: Int,
    val exceededCellCount: Int,
    val maxExceedancePct: Double,
    val proposedKfmizufil: Map3d,
    val warning: String?
)

/** Helper for ME7 5120-hack pressure scaling & auto-detection. */
object Hack5120Mode {

    /** Converts physical pressure (mbar) to ECU internal pressure (mbar). */
    fun toEcuPressureMbar(physicalMbar: Double, hack5120: Boolean): Double =
        if (hack5120) physicalMbar * 0.5 else physicalMbar

    /** Converts ECU internal pressure (mbar) to physical pressure (mbar). */
    fun toPhysicalPressureMbar(ecuMbar: Double, hack5120: Boolean): Double =
        if (hack5120) ecuMbar * 2.0 else ecuMbar

    /** Linear per-count slope (`|f(1) - f(0)|`) for an axis, or null if non-linear/unavailable. */
    fun linearSlope(axis: AxisDefinition?): Double? = axis?.let { ax ->
        runCatching {
            val s = abs(BinWriter.decodeRaw(ax, 1) - BinWriter.decodeRaw(ax, 0))
            if (s.isFinite() && s > 0.0) s else null
        }.getOrNull()
    }

    /**
     * Inspects loaded ME7 maps and returns a non-null hint if the BIN looks like a 5120-hack calibration
     * (e.g. `KFURL` doubled to ~0.18–0.25 %/hPa, `DSLGRAD` halved in native ECU units, or halved
     * `KFDLULS`/`KFLDRQ2` boost-deviation axes).
     */
    fun detectHintFromBin(mapList: List<Pair<TableDefinition, Map3d>>): String? {
        if (mapList.isEmpty()) return null
        val kfurl = mapList.firstOrNull { (d, m) ->
            d.tableName.equals("KFURL", ignoreCase = true) && m.zAxis.isNotEmpty()
        }
        val maxKfurl = kfurl?.second?.zAxis?.flatMap { it.asList() }?.filter { it.isFinite() }?.maxOrNull()
        val kfurlSlope = linearSlope(kfurl?.first?.zAxis)
        // Only treat KFURL > 0.17 as doubled 5120 when not already using a halved 5120-display XDF equation
        if (maxKfurl != null && maxKfurl in 0.17..0.32 && (kfurlSlope == null || kfurlSlope > 3.4e-6)) {
            return String.format(
                Locale.ROOT,
                "5120-hack indicators detected in BIN: KFURL peaks at %.4f %%/hPa (~2× standard 0.106).",
                maxKfurl
            )
        }
        val (dslgradPair, _) = MapSensorWizard.resolveDslDefinitions(mapList)
        val rawDslgrad = dslgradPair?.second?.zAxis?.firstOrNull()?.firstOrNull()
        if (dslgradPair != null && rawDslgrad != null && rawDslgrad.isFinite() && rawDslgrad > 0.0) {
            // Normalize 2x 5120-scaled XDF (0.03125 * X) back to native 1x ECU hPa/V so stock 2.5bar (270),
            // 3bar (329), and 4bar (447) 5120 BINs are all recognized without false-triggering on stock 541 hPa/V.
            val nativeDslgrad = if (MapSensorWizard.is5120ScaledDslgrad(dslgradPair.first)) rawDslgrad * 0.5 else rawDslgrad
            if (nativeDslgrad in 200.0..485.0) {
                return String.format(
                    Locale.ROOT,
                    "5120-hack hint: native DSLGRAD is %.1f hPa/V (consistent with a halved 5120-mode MAP sensor slope).",
                    nativeDslgrad
                )
            }
        }
        // Real 5120 BINs also halve KFDLULS / KFLDRQ2 pressure axes (e.g. KFDLULS max X 2000 -> 1000 hPa,
        // KFLDRQ2 max X 700 -> 350 hPa) even when viewed through a 5120-scaled XDF.
        val kfdlulsMaxX = mapList.firstOrNull { (d, m) ->
            d.tableName.equals("KFDLULS", ignoreCase = true) && m.xAxis.size >= 4
        }?.second?.xAxis?.maxOrNull()
        val kfldrq2MaxX = mapList.firstOrNull { (d, m) ->
            d.tableName.equals("KFLDRQ2", ignoreCase = true) && m.xAxis.size >= 4
        }?.second?.xAxis?.maxOrNull()
        if ((kfdlulsMaxX != null && kfdlulsMaxX in 700.0..1150.0) ||
            (kfldrq2MaxX != null && kfldrq2MaxX in 250.0..420.0)
        ) {
            return "5120-hack indicators detected in BIN: halved boost-deviation pressure axes (KFDLULS / KFLDRQ2)."
        }
        return null
    }

    /** Detects halved `pus_w` (~380–550 hPa) from logged barometric pressure samples. */
    fun detectHintFromBaro(baroSamples: List<Double>): String? {
        val finite = baroSamples.filter { it.isFinite() && it > 0.0 }.sorted()
        if (finite.isEmpty()) return null
        val med = finite[finite.size / 2]
        return if (med in 380.0..550.0) {
            String.format(
                Locale.ROOT,
                "5120-hack log detected: median pus_w is %.1f hPa (half of ambient baro).",
                med
            )
        } else null
    }
}

/**
 * ME7 torque-monitor companion check (`KFMIZUFIL` / `KFMIZUOF`) and disambiguated table
 * resolution for ME7 boost, protection, PID, and WOT fueling maps.
 */
object Me7ProtectionMaps {

    /**
     * Checks whether [calculatedKfmiop] exceeds [kfmizufil] anywhere across the operating grid.
     *
     * On Bosch ME7, Level-2 monitoring compares calculated optimal torque against `KFMIZUFIL`
     * (permissible indicated torque). If a rescaled `KFMIOP` exceeds `KFMIZUFIL`, the ECU
     * triggers torque intervention / throttle cut.
     */
    fun checkKfmizufil(
        calculatedKfmiop: Map3d,
        kfmizufil: Map3d,
        marginPct: Double = 2.0,
        encodableMaxPct: Double = 99.6
    ): TorqueMonitorAudit {
        val rows = kfmizufil.zAxis.size
        val cols = kfmizufil.zAxis.firstOrNull()?.size ?: 0
        if (rows == 0 || cols == 0) {
            return TorqueMonitorAudit(0, 0, 0.0, Map3d(kfmizufil), null)
        }

        val zuRpmOnX = (kfmizufil.xAxis.maxOrNull() ?: 0.0) > (kfmizufil.yAxis.maxOrNull() ?: 0.0)
        val iopRpmOnX = (calculatedKfmiop.xAxis.maxOrNull() ?: 0.0) > (calculatedKfmiop.yAxis.maxOrNull() ?: 0.0)
        val zuNonRpmAxis = if (zuRpmOnX) kfmizufil.yAxis else kfmizufil.xAxis
        // On ME7 (%MDZUL), KFMIZUFIL's second axis is accelerator pedal position wped_w (0..60% PED),
        // NOT engine load rl (%). Only the WOT (top pedal) row caps WOT indicated torque; low-pedal
        // rows are intentionally low for stuck-throttle safety and must never be compared to KFMIOP load.
        val isPedalAxis = (zuNonRpmAxis.maxOrNull() ?: 0.0) in 10.0..85.0
        val iopLoadAxis = if (iopRpmOnX) calculatedKfmiop.yAxis else calculatedKfmiop.xAxis

        val outZ = Array(rows) { r -> Array(cols) { c -> kfmizufil.zAxis[r][c] } }
        var exceeded = 0
        var maxExceed = 0.0
        var total = 0

        if (isPedalAxis) {
            val topPedalIdx = if (zuRpmOnX) rows - 1 else cols - 1
            val rpmCount = if (zuRpmOnX) cols else rows
            for (k in 0 until rpmCount) {
                val r = if (zuRpmOnX) topPedalIdx else k
                val c = if (zuRpmOnX) k else topPedalIdx
                val curZu = kfmizufil.zAxis[r][c]
                if (!curZu.isFinite()) continue
                total++
                val rpm = if (zuRpmOnX) kfmizufil.xAxis.getOrElse(c) { 0.0 } else kfmizufil.yAxis.getOrElse(r) { 0.0 }
                val peakIopAtRpm = iopLoadAxis.maxOfOrNull { load ->
                    val v = if (iopRpmOnX) calculatedKfmiop.lookup(rpm, load) else calculatedKfmiop.lookup(load, rpm)
                    if (v.isFinite()) v else Double.NEGATIVE_INFINITY
                } ?: continue
                if (!peakIopAtRpm.isFinite()) continue
                val diff = peakIopAtRpm - curZu
                if (diff > 0.5) {
                    exceeded++
                    if (diff > maxExceed) maxExceed = diff
                    outZ[r][c] = max(curZu, (peakIopAtRpm + marginPct).coerceAtMost(encodableMaxPct))
                }
            }
        } else {
            for (r in 0 until rows) {
                for (c in 0 until cols) {
                    val curZu = kfmizufil.zAxis[r][c]
                    if (!curZu.isFinite()) continue
                    total++
                    val rpm = if (zuRpmOnX) kfmizufil.xAxis.getOrElse(c) { 0.0 } else kfmizufil.yAxis.getOrElse(r) { 0.0 }
                    val load = if (zuRpmOnX) kfmizufil.yAxis.getOrElse(r) { 0.0 } else kfmizufil.xAxis.getOrElse(c) { 0.0 }
                    val iopVal = if (iopRpmOnX) {
                        calculatedKfmiop.lookup(rpm, load)
                    } else {
                        calculatedKfmiop.lookup(load, rpm)
                    }
                    if (!iopVal.isFinite()) continue
                    val diff = iopVal - curZu
                    if (diff > 0.5) {
                        exceeded++
                        if (diff > maxExceed) maxExceed = diff
                        outZ[r][c] = max(curZu, (iopVal + marginPct).coerceAtMost(encodableMaxPct))
                    }
                }
            }
        }

        val warning = if (exceeded > 0) {
            String.format(
                Locale.ROOT,
                "Level-2 torque monitor warning: rescaled KFMIOP exceeds KFMIZUFIL in %d of %d cell(s) (by up to +%.1f%%). Sync KFMIZUFIL to prevent throttle cut / torque intervention.",
                exceeded, total, maxExceed
            )
        } else null

        val proposed = Map3d(kfmizufil.xAxis.copyOf(), kfmizufil.yAxis.copyOf(), outZ)
        return TorqueMonitorAudit(
            totalCells = total,
            exceededCellCount = exceeded,
            maxExceedancePct = maxExceed,
            proposedKfmizufil = proposed,
            warning = warning
        )
    }

    /** Category of ME7 calibration maps managed by the Protection & Fueling screen. */
    enum class Me7MapSpec(
        val key: String,
        val displayTitle: String,
        val subtitle: String,
        val isFuelingGroup: Boolean = false
    ) {
        LDRXN("LDRXN", "LDRXN", "Max specified load (%) vs RPM — primary boost/load target"),
        LDRXNZK("LDRXNZK", "LDRXNZK", "Max specified load (%) during sustained knock"),
        KFLDHBN("KFLDHBN", "KFLDHBN", "Max compressor pressure ratio (p2/p1) vs RPM × IAT"),
        KFDLULS("KFDLULS", "KFDLULS", "Overboost deviation ceiling (hPa) before limp mode"),
        KFTARX("KFTARX", "KFTARX", "IAT-based LDRXN load derating factor vs RPM × IAT"),
        KFMIZUFIL("KFMIZUFIL", "KFMIZUFIL", "Level-2 permissible indicated torque ceiling (%)"),
        LDRQ0DY("LDRQ0DY", "LDRQ0DY", "ME7.1 Dynamic P-gain vs RPM"),
        LDRQ1DY("LDRQ1DY", "LDRQ1DY", "ME7.1 Dynamic I-gain vs RPM"),
        LDRQ1ST("LDRQ1ST", "LDRQ1ST", "ME7.1 Quasi-stationary I-gain vs RPM"),
        LDRQ0S("LDRQ0S", "LDRQ0S", "ME7.1 Quasi-stationary P-gain scalar"),
        KFLDRQ2("KFLDRQ2", "KFLDRQ2", "ME7.1 D-gain map vs RPM × lde"),
        LAMFA("LAMFA", "LAMFA (λ)", "Driver-requested lambda target vs RPM × pedal", isFuelingGroup = true),
        KFLBTS("KFLBTS", "KFLBTS (λ)", "Component-protection (EGT) lambda target vs RPM × load", isFuelingGroup = true),
        TABGBTS("TABGBTS", "TABGBTS (°C)", "Exhaust-gas temperature threshold activating KFLBTS", isFuelingGroup = true)
    }

    /** Resolve an ME7 table from [mapList] while disambiguating dual-view aliases (PSI vs %, AFR vs λ, 1/2 vs native). */
    fun resolve(
        mapList: List<Pair<TableDefinition, Map3d>>,
        spec: Me7MapSpec,
        hack5120: Boolean = false
    ): Pair<TableDefinition, Map3d>? {
        fun isCodewordOrAxis(d: TableDefinition): Boolean {
            val n = d.tableName.trim().lowercase()
            val desc = d.tableDescription.trim().lowercase()
            return n.startsWith("cw") || n.contains("codeword") || n.contains("code word") ||
                desc == "x axis" || desc == "y axis" || n.startsWith("axis:")
        }
        fun maxZ(m: Map3d): Double = m.zAxis.flatMap { it.asList() }.filter { it.isFinite() }.maxOrNull() ?: 0.0

        val candidates = mapList.filter { (d, m) ->
            if (m.zAxis.isEmpty() || isCodewordOrAxis(d)) return@filter false
            val tn = d.tableName.trim()
            when (spec) {
                Me7MapSpec.LDRXN -> !tn.contains("LDRXNZK", ignoreCase = true) &&
                    (tn.equals("LDRXN", ignoreCase = true) || tn.startsWith("LDRXN_", ignoreCase = true) || tn.startsWith("LDRXN ", ignoreCase = true))
                Me7MapSpec.KFLDHBN -> tn.equals("KFLDHBN", ignoreCase = true)
                Me7MapSpec.KFLBTS -> tn.equals("KFLBTS", ignoreCase = true) || tn.startsWith("KFLBTS_", ignoreCase = true)
                else -> tn.equals(spec.key, ignoreCase = true) || tn.startsWith("${spec.key}_", ignoreCase = true)
            }
        }
        if (candidates.isEmpty()) return null

        return when (spec) {
            Me7MapSpec.LDRXN, Me7MapSpec.LDRXNZK -> {
                val nonPressure = candidates.filterNot { (d, _) ->
                    d.tableDescription.contains("psi", ignoreCase = true) ||
                        d.zAxis.unit.contains("psi", ignoreCase = true) ||
                        d.zAxis.unit.equals("bar", ignoreCase = true)
                }.ifEmpty { candidates }
                nonPressure.maxByOrNull { (_, m) -> maxZ(m) }
            }
            Me7MapSpec.LAMFA, Me7MapSpec.KFLBTS -> {
                // Prefer lambda (0.5..1.2) over AFR (9..16) view!
                val lambdaViews = candidates.filter { (d, m) ->
                    val max = maxZ(m)
                    !d.tableDescription.contains("afr", ignoreCase = true) &&
                        !d.zAxis.unit.contains("afr", ignoreCase = true) &&
                        max in 0.4..2.0
                }
                lambdaViews.firstOrNull() ?: candidates.minByOrNull { (_, m) -> abs(maxZ(m) - 1.0) }
            }
            Me7MapSpec.KFDLULS -> {
                // In 5120 mode, KFDLULS 5120 display view has larger per-count hPa slope (e.g. 20 vs 10 hPa/count,
                // or "1/2" in description); in stock mode prefer the smaller native slope without "1/2".
                val byDesc = if (hack5120) {
                    candidates.filter { (d, _) -> d.tableDescription.contains("1/2") || d.tableName.contains("5120") }
                } else {
                    candidates.filterNot { (d, _) -> d.tableDescription.contains("1/2") || d.tableName.contains("5120") }
                }
                if (byDesc.isNotEmpty() && byDesc.size < candidates.size) {
                    byDesc.first()
                } else if (candidates.size > 1) {
                    if (hack5120) candidates.maxByOrNull { (d, _) -> Hack5120Mode.linearSlope(d.zAxis) ?: 0.0 }
                    else candidates.minByOrNull { (d, _) -> Hack5120Mode.linearSlope(d.zAxis) ?: Double.POSITIVE_INFINITY }
                } else {
                    candidates.first()
                }
            }
            Me7MapSpec.KFLDRQ2, Me7MapSpec.LDRQ0DY, Me7MapSpec.LDRQ1DY, Me7MapSpec.LDRQ1ST, Me7MapSpec.LDRQ0S -> {
                // Dual XDFs (e.g. 20190711.xdf, 5120-nyet.xdf) define stock (0.05 * X) and 5120 (0.025 * X)
                // views at the same address. Pick smaller slope (0.025) in 5120 mode and larger (0.05) in stock mode.
                if (candidates.size > 1) {
                    if (hack5120) candidates.minByOrNull { (d, _) -> Hack5120Mode.linearSlope(d.zAxis) ?: Double.POSITIVE_INFINITY }
                    else candidates.maxByOrNull { (d, _) -> Hack5120Mode.linearSlope(d.zAxis) ?: 0.0 }
                } else {
                    candidates.first()
                }
            }
            else -> candidates.first()
        }
    }
}
