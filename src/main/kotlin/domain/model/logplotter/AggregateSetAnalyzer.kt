package domain.model.logplotter

import org.apache.commons.math3.stat.inference.TTest
import java.io.File
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.sqrt

/**
 * Aggregates large sets of logs (e.g. "2.7T Engine" vs "2.8T Engine", or Tune Set A vs Tune Set B)
 * into statistically summarized dyno curves (RPM-binned Mean ± 1σ envelopes), aggregate scalar
 * performance metrics, custom ET distributions, and Welch's t-test comparisons.
 */
object AggregateSetAnalyzer {

    private const val RPM_GRID_STEP = 50.0
    private val tTest = TTest()

    /**
     * Collects all `.csv` and `.log` files inside [folder] (recursively up to depth 3, skipping
     * hidden directories and internal MxT metadata files like `logs.json`).
     */
    fun scanLogFilesInFolder(folder: File, maxDepth: Int = 3): List<File> {
        if (!folder.isDirectory) return emptyList()
        return folder.walkTopDown()
            .maxDepth(maxDepth)
            .onEnter { dir -> !dir.name.startsWith(".") }
            .filter { f ->
                f.isFile &&
                    !f.name.startsWith(".") &&
                    !f.name.equals("logs.json", ignoreCase = true) &&
                    (f.extension.equals("csv", ignoreCase = true) || f.extension.equals("log", ignoreCase = true))
            }
            .sortedBy { it.name.lowercase(Locale.ROOT) }
            .toList()
    }

    /**
     * Loads and aggregates all [files] in a named cohort using [profile], [filter], and [etRanges].
     * Already-loaded [LogTable]s may be supplied via [preloadedTables] to avoid re-parsing on
     * live SAE / smoothing / ET toggles.
     */
    fun aggregateCohort(
        cohortId: String,
        name: String,
        colorIndex: Int,
        tables: List<LogTable>,
        profile: VehicleDynoProfile,
        filter: PullFilterConfig,
        etRanges: List<EtRangeSpec>,
    ): AggregatedCohortResult {
        val tablesById = tables.associateBy { it.id }
        val pulls = tables.flatMap { table ->
            VirtualDynoCalculator.segmentAndAnalyzePulls(table, profile, filter, etRanges)
        }
        val saeAppliedCount = pulls.count { it.dyno.correctionApplied }
        val saeSkippedMissing = if (profile.correctionStandard != DynoCorrectionStandard.UNCORRECTED) {
            pulls.count { !it.dyno.correctionApplied }
        } else 0

        val rpmBins = buildRpmBins(pulls, tablesById)

        val etStats = LinkedHashMap<String, MetricSummaryStats>()
        for (spec in etRanges) {
            val vals = pulls.mapNotNull { it.metrics.customEtsSec[spec.id]?.takeIf(Double::isFinite) }
            summarize(vals)?.let { etStats[spec.id] = it }
        }

        return AggregatedCohortResult(
            cohortId = cohortId,
            name = name,
            colorIndex = colorIndex,
            logCount = tables.size,
            pullCount = pulls.size,
            saeAppliedCount = saeAppliedCount,
            saeSkippedMissingDataCount = saeSkippedMissing,
            pulls = pulls,
            rpmBins = rpmBins,
            peakWhp = summarize(pulls.map { it.dyno.peakWhp }),
            peakWtqLbFt = summarize(pulls.map { it.dyno.peakWtqLbFt }),
            peakWtqNm = summarize(pulls.map { it.dyno.peakWtqNm }),
            peakCrankHp = summarize(pulls.map { it.dyno.peakCrankHp }),
            peakCrankTqLbFt = summarize(pulls.map { it.dyno.peakCrankTqLbFt }),
            peakCrankTqNm = summarize(pulls.map { it.dyno.peakCrankTqNm }),
            peakBoostPsi = summarize(pulls.mapNotNull { it.metrics.peakBoostPsi }),
            peakBoostMbar = summarize(pulls.mapNotNull { it.metrics.peakBoostMbar }),
            maxKnockDeg = summarize(pulls.mapNotNull { it.metrics.maxKnockRetardDeg }),
            correctionFactor = summarize(pulls.map { it.dyno.correctionFactor }),
            etStats = etStats,
        )
    }

    /**
     * Compares [compare] against [base] across peak power/torque, RPM-overlap average WHP,
     * every configured ET range, and two-tailed Welch's t-test p-values.
     */
    fun compareCohorts(
        base: AggregatedCohortResult,
        compare: AggregatedCohortResult,
        etRanges: List<EtRangeSpec>,
    ): CohortDeltaSummary {
        val baseWhpMean = base.peakWhp?.mean
        val compWhpMean = compare.peakWhp?.mean
        val peakWhpDelta = if (baseWhpMean != null && compWhpMean != null) compWhpMean - baseWhpMean else null
        val peakWhpPct = if (peakWhpDelta != null && baseWhpMean != null && baseWhpMean > 1e-6) {
            (peakWhpDelta / baseWhpMean) * 100.0
        } else null

        val peakCrankDelta = if (base.peakCrankHp != null && compare.peakCrankHp != null) {
            compare.peakCrankHp.mean - base.peakCrankHp.mean
        } else null
        val peakWtqLbFtDelta = if (base.peakWtqLbFt != null && compare.peakWtqLbFt != null) {
            compare.peakWtqLbFt.mean - base.peakWtqLbFt.mean
        } else null
        val peakWtqNmDelta = if (base.peakWtqNm != null && compare.peakWtqNm != null) {
            compare.peakWtqNm.mean - base.peakWtqNm.mean
        } else null

        // Integrated mean WHP delta across shared RPM bins
        val baseByRpm = base.rpmBins.associateBy { it.rpm }
        val overlapDiffs = compare.rpmBins.mapNotNull { cBin ->
            baseByRpm[cBin.rpm]?.let { bBin -> cBin.whpMean - bBin.whpMean }
        }
        val avgOverlapWhpDelta = if (overlapDiffs.isNotEmpty()) overlapDiffs.average() else null

        val whpP = welchPValue(
            base.pulls.map { it.dyno.peakWhp },
            compare.pulls.map { it.dyno.peakWhp },
        )

        val etDeltas = LinkedHashMap<String, EtDeltaStat>()
        for (spec in etRanges) {
            val bVals = base.pulls.mapNotNull { it.metrics.customEtsSec[spec.id]?.takeIf(Double::isFinite) }
            val cVals = compare.pulls.mapNotNull { it.metrics.customEtsSec[spec.id]?.takeIf(Double::isFinite) }
            if (bVals.isNotEmpty() && cVals.isNotEmpty()) {
                val bMean = bVals.average()
                val cMean = cVals.average()
                val delta = cMean - bMean
                val pct = if (bMean > 1e-6) (delta / bMean) * 100.0 else 0.0
                etDeltas[spec.id] = EtDeltaStat(
                    rangeId = spec.id,
                    label = spec.label,
                    baseMeanSec = bMean,
                    compareMeanSec = cMean,
                    deltaSec = delta,
                    deltaPct = pct,
                    welchPValue = welchPValue(bVals, cVals),
                    baseCount = bVals.size,
                    compareCount = cVals.size,
                )
            }
        }

        return CohortDeltaSummary(
            baseCohortId = base.cohortId,
            compareCohortId = compare.cohortId,
            compareName = compare.name,
            peakWhpMeanDelta = peakWhpDelta,
            peakWhpPctDelta = peakWhpPct,
            peakCrankHpMeanDelta = peakCrankDelta,
            peakWtqLbFtMeanDelta = peakWtqLbFtDelta,
            peakWtqNmMeanDelta = peakWtqNmDelta,
            avgWhpDeltaInOverlap = avgOverlapWhpDelta,
            whpWelchPValue = whpP,
            etDeltas = etDeltas,
        )
    }

    /** Resamples all pulls onto a uniform 50 RPM grid and computes per-bin Mean and sample StdDev. */
    private fun buildRpmBins(
        pulls: List<PlotterWotPull>,
        tablesById: Map<String, LogTable>,
    ): List<AggregateRpmBin> {
        if (pulls.isEmpty()) return emptyList()
        val minRpm = ceil(pulls.minOf { it.rpmStart } / RPM_GRID_STEP) * RPM_GRID_STEP
        val maxRpm = floor(pulls.maxOf { it.rpmEnd } / RPM_GRID_STEP) * RPM_GRID_STEP
        if (maxRpm <= minRpm) return emptyList()

        // Require at least 2 pulls per bin when cohort has >= 3 pulls so extreme outlier tails don't wobble
        val minPullsPerBin = if (pulls.size >= 3) 2 else 1

        // Pre-extract auxiliary pull channel arrays once
        data class PullAux(
            val pull: PlotterWotPull,
            val boostPsi: DoubleArray?,
            val boostMbar: DoubleArray?,
            val timing: DoubleArray?,
            val afr: DoubleArray?,
            val knock: DoubleArray?,
        )
        val auxList = pulls.map { p ->
            val table = tablesById[p.logId]
            fun extract(ch: LogChannel?): DoubleArray? {
                if (ch == null) return null
                return DoubleArray(p.dyno.rowIndices.size) { k -> ch.values[p.dyno.rowIndices[k]] }
            }
            PullAux(
                pull = p,
                boostPsi = extract(table?.channel(DerivedChannelIds.REL_BOOST_PSI)),
                boostMbar = extract(table?.channel(DerivedChannelIds.REL_BOOST_MBAR)),
                timing = extract(table?.canonical(CanonicalSignal.TIMING_DEG)),
                afr = extract(table?.channel(DerivedChannelIds.AFR_ACTUAL)),
                knock = extract(table?.channel(DerivedChannelIds.MAX_KNOCK_DEG)),
            )
        }

        val bins = mutableListOf<AggregateRpmBin>()
        var r = minRpm
        while (r <= maxRpm + 1e-6) {
            val whps = ArrayList<Double>(pulls.size)
            val wtqLb = ArrayList<Double>(pulls.size)
            val wtqNm = ArrayList<Double>(pulls.size)
            val crankHps = ArrayList<Double>(pulls.size)
            val crankTqLb = ArrayList<Double>(pulls.size)
            val crankTqNm = ArrayList<Double>(pulls.size)
            val boostPsis = ArrayList<Double>(pulls.size)
            val boostMbars = ArrayList<Double>(pulls.size)
            val timings = ArrayList<Double>(pulls.size)
            val afrs = ArrayList<Double>(pulls.size)
            val knocks = ArrayList<Double>(pulls.size)

            for (aux in auxList) {
                val d = aux.pull.dyno
                val whp = VirtualDynoCalculator.interpolateAt(d.rpm, d.whp, r) ?: continue
                whps.add(whp)
                VirtualDynoCalculator.interpolateAt(d.rpm, d.wtqLbFt, r)?.let { wtqLb.add(it) }
                VirtualDynoCalculator.interpolateAt(d.rpm, d.wtqNm, r)?.let { wtqNm.add(it) }
                VirtualDynoCalculator.interpolateAt(d.rpm, d.crankHp, r)?.let { crankHps.add(it) }
                VirtualDynoCalculator.interpolateAt(d.rpm, d.crankTqLbFt, r)?.let { crankTqLb.add(it) }
                VirtualDynoCalculator.interpolateAt(d.rpm, d.crankTqNm, r)?.let { crankTqNm.add(it) }
                aux.boostPsi?.let { arr -> VirtualDynoCalculator.interpolateAt(d.rpm, arr, r)?.let { boostPsis.add(it) } }
                aux.boostMbar?.let { arr -> VirtualDynoCalculator.interpolateAt(d.rpm, arr, r)?.let { boostMbars.add(it) } }
                aux.timing?.let { arr -> VirtualDynoCalculator.interpolateAt(d.rpm, arr, r)?.let { timings.add(it) } }
                aux.afr?.let { arr -> VirtualDynoCalculator.interpolateAt(d.rpm, arr, r)?.let { afrs.add(it) } }
                aux.knock?.let { arr -> VirtualDynoCalculator.interpolateAt(d.rpm, arr, r)?.let { knocks.add(it) } }
            }

            if (whps.size >= minPullsPerBin && wtqLb.size >= minPullsPerBin) {
                val (whpM, whpS) = meanAndStd(whps)
                val (wtqLbM, wtqLbS) = meanAndStd(wtqLb)
                val (wtqNmM, wtqNmS) = meanAndStd(wtqNm)
                val (cHpM, cHpS) = meanAndStd(crankHps)
                val (cTqLbM, cTqLbS) = meanAndStd(crankTqLb)
                val (cTqNmM, cTqNmS) = meanAndStd(crankTqNm)
                val boostPsiPair = if (boostPsis.isNotEmpty()) meanAndStd(boostPsis) else null
                val boostMbarPair = if (boostMbars.isNotEmpty()) meanAndStd(boostMbars) else null

                bins += AggregateRpmBin(
                    rpm = r,
                    pullCount = whps.size,
                    whpMean = whpM,
                    whpStd = whpS,
                    wtqLbFtMean = wtqLbM,
                    wtqLbFtStd = wtqLbS,
                    wtqNmMean = wtqNmM,
                    wtqNmStd = wtqNmS,
                    crankHpMean = cHpM,
                    crankHpStd = cHpS,
                    crankTqLbFtMean = cTqLbM,
                    crankTqLbFtStd = cTqLbS,
                    crankTqNmMean = cTqNmM,
                    crankTqNmStd = cTqNmS,
                    boostPsiMean = boostPsiPair?.first,
                    boostPsiStd = boostPsiPair?.second,
                    boostMbarMean = boostMbarPair?.first,
                    boostMbarStd = boostMbarPair?.second,
                    timingDegMean = if (timings.isNotEmpty()) timings.average() else null,
                    afrMean = if (afrs.isNotEmpty()) afrs.average() else null,
                    knockDegMean = if (knocks.isNotEmpty()) knocks.average() else null,
                )
            }
            r += RPM_GRID_STEP
        }
        return bins
    }

    /** One RPM bin for an arbitrary aggregated parameter (mean ± 1σ across a cohort's pulls). */
    data class AggregateChannelBin(
        val rpm: Double,
        val mean: Double,
        val std: Double,
        val pullCount: Int,
    )

    /**
     * Resolves per-sample Y values along [pull] for ANY channel ID — Virtual Dyno curves
     * (`DYNO_WHP`, `DYNO_WTQ_*`, `DYNO_CRANK_*`, `DYNO_ACCEL_G`), derived channels, or raw CSV columns.
     */
    fun pullChannelArray(pull: PlotterWotPull, table: LogTable?, channelId: String): DoubleArray? = when (channelId) {
        DerivedChannelIds.DYNO_WHP -> pull.dyno.whp
        DerivedChannelIds.DYNO_WKW -> DoubleArray(pull.dyno.whp.size) { pull.dyno.whp[it] * VehicleDynoProfile.HP_TO_KW }
        DerivedChannelIds.DYNO_WTQ_LBFT -> pull.dyno.wtqLbFt
        DerivedChannelIds.DYNO_WTQ_NM -> pull.dyno.wtqNm
        DerivedChannelIds.DYNO_CRANK_HP -> pull.dyno.crankHp
        DerivedChannelIds.DYNO_CRANK_KW -> DoubleArray(pull.dyno.crankHp.size) { pull.dyno.crankHp[it] * VehicleDynoProfile.HP_TO_KW }
        DerivedChannelIds.DYNO_CRANK_TQ_LBFT -> pull.dyno.crankTqLbFt
        DerivedChannelIds.DYNO_CRANK_TQ_NM -> pull.dyno.crankTqNm
        DerivedChannelIds.DYNO_ACCEL_G -> pull.dyno.accelG
        else -> table?.channel(channelId)?.let { ch ->
            DoubleArray(pull.dyno.rowIndices.size) { k -> ch.values[pull.dyno.rowIndices[k]] }
        }
    }

    /**
     * Resamples ANY logged, derived, or Virtual Dyno parameter [channelId] across all [pulls] in a
     * cohort onto the uniform 50 RPM grid and returns `(rpm, mean, stdDev)` bins.
     */
    fun aggregateChannelByRpm(
        pulls: List<PlotterWotPull>,
        tablesById: Map<String, LogTable>,
        channelId: String,
    ): List<AggregateChannelBin> {
        if (pulls.isEmpty()) return emptyList()
        val series = pulls.mapNotNull { p ->
            val ys = pullChannelArray(p, tablesById[p.logId], channelId) ?: return@mapNotNull null
            if (ys.size < 2 || ys.none { it.isFinite() }) return@mapNotNull null
            p.dyno.rpm to ys
        }
        if (series.isEmpty()) return emptyList()

        val minRpm = ceil(pulls.minOf { it.rpmStart } / RPM_GRID_STEP) * RPM_GRID_STEP
        val maxRpm = floor(pulls.maxOf { it.rpmEnd } / RPM_GRID_STEP) * RPM_GRID_STEP
        if (maxRpm <= minRpm) return emptyList()

        val minPullsPerBin = if (series.size >= 3) 2 else 1
        val out = mutableListOf<AggregateChannelBin>()
        var r = minRpm
        while (r <= maxRpm + 1e-6) {
            val vals = ArrayList<Double>(series.size)
            for ((rpms, ys) in series) {
                VirtualDynoCalculator.interpolateAt(rpms, ys, r)?.takeIf { it.isFinite() }?.let { vals += it }
            }
            if (vals.size >= minPullsPerBin) {
                val (m, s) = meanAndStd(vals)
                out += AggregateChannelBin(rpm = r, mean = m, std = s, pullCount = vals.size)
            }
            r += RPM_GRID_STEP
        }
        return out
    }

    internal fun summarize(values: List<Double>): MetricSummaryStats? {
        val finite = values.filter { it.isFinite() }
        if (finite.isEmpty()) return null
        val sorted = finite.sorted()
        val n = sorted.size
        val median = if (n % 2 == 1) sorted[n / 2] else 0.5 * (sorted[n / 2 - 1] + sorted[n / 2])
        val (mean, std) = meanAndStd(sorted)
        return MetricSummaryStats(
            count = n,
            mean = mean,
            median = median,
            stdDev = std,
            min = sorted.first(),
            max = sorted.last(),
        )
    }

    internal fun meanAndStd(values: List<Double>): Pair<Double, Double> {
        if (values.isEmpty()) return 0.0 to 0.0
        val mean = values.average()
        if (values.size < 2) return mean to 0.0
        var sumSq = 0.0
        for (v in values) {
            val d = v - mean
            sumSq += d * d
        }
        return mean to sqrt(sumSq / (values.size - 1))
    }

    /** Two-tailed Welch's t-test p-value (requires >= 2 samples in each cohort and non-zero variance). */
    internal fun welchPValue(a: List<Double>, b: List<Double>): Double? {
        if (a.size < 2 || b.size < 2) return null
        return runCatching {
            val p = tTest.tTest(a.toDoubleArray(), b.toDoubleArray())
            p.takeIf { it.isFinite() && it in 0.0..1.0 }
        }.getOrNull()
    }

    /** Formats a full Aggregate Cohort Comparison report CSV (cohort stats + custom ETs + RPM-binned curves). */
    fun formatAggregateCsv(
        cohorts: List<AggregatedCohortResult>,
        etRanges: List<EtRangeSpec>,
        units: PlotterUnits,
    ): String = buildString {
        val fmt = { v: Double?, d: Int -> if (v == null || !v.isFinite()) "" else String.format(Locale.ROOT, "%.${d}f", v) }
        val isImp = units == PlotterUnits.IMPERIAL

        appendLine("# Cohort Summary")
        val headers = listOf(
            "Cohort", "Logs", "Pulls", "SAE_Applied_Pulls", "SAE_Missing_Data_Pulls",
            if (isImp) "Mean_WHP" else "Mean_WkW",
            if (isImp) "Std_WHP" else "Std_WkW",
            if (isImp) "Best_WHP" else "Best_WkW",
            if (isImp) "Mean_WTQ_lbft" else "Mean_WTQ_Nm",
            if (isImp) "Mean_Crank_HP" else "Mean_Crank_kW",
            if (isImp) "Mean_Boost_psi" else "Mean_Boost_mbar",
            "Mean_Max_Knock_deg",
            "Mean_CF",
        ) + etRanges.flatMap { spec ->
            val key = spec.label.replace(Regex("[^A-Za-z0-9]+"), "_").trim('_')
            listOf("ET_${key}_Mean_s", "ET_${key}_Std_s", "ET_${key}_Best_s", "ET_${key}_N")
        }
        appendLine(headers.joinToString(","))

        for (c in cohorts) {
            val pScale = if (isImp) 1.0 else VehicleDynoProfile.HP_TO_KW
            val tq = if (isImp) c.peakWtqLbFt else c.peakWtqNm
            val boost = if (isImp) c.peakBoostPsi else c.peakBoostMbar
            val baseRow = listOf(
                "\"${c.name.replace("\"", "\"\"")}\"",
                c.logCount.toString(),
                c.pullCount.toString(),
                c.saeAppliedCount.toString(),
                c.saeSkippedMissingDataCount.toString(),
                fmt(c.peakWhp?.mean?.times(pScale), 1),
                fmt(c.peakWhp?.stdDev?.times(pScale), 1),
                fmt(c.peakWhp?.max?.times(pScale), 1),
                fmt(tq?.mean, 1),
                fmt(c.peakCrankHp?.mean?.times(pScale), 1),
                fmt(boost?.mean, 1),
                fmt(c.maxKnockDeg?.mean, 1),
                fmt(c.correctionFactor?.mean, 3),
            )
            val etCols = etRanges.flatMap { spec ->
                val s = c.etStats[spec.id]
                listOf(fmt(s?.mean, 2), fmt(s?.stdDev, 2), fmt(s?.min, 2), (s?.count ?: 0).toString())
            }
            appendLine((baseRow + etCols).joinToString(","))
        }

        appendLine()
        appendLine("# RPM-Binned Mean Curves")
        appendLine("Cohort,RPM,Pulls,Mean_WHP,Std_WHP,Mean_WTQ_lbft,Mean_WTQ_Nm,Mean_Crank_HP,Mean_Boost_psi,Mean_Timing_deg")
        for (c in cohorts) {
            for (b in c.rpmBins) {
                appendLine(
                    listOf(
                        "\"${c.name.replace("\"", "\"\"")}\"",
                        fmt(b.rpm, 0),
                        b.pullCount.toString(),
                        fmt(b.whpMean, 1),
                        fmt(b.whpStd, 1),
                        fmt(b.wtqLbFtMean, 1),
                        fmt(b.wtqNmMean, 1),
                        fmt(b.crankHpMean, 1),
                        fmt(b.boostPsiMean, 1),
                        fmt(b.timingDegMean, 1),
                    ).joinToString(",")
                )
            }
        }
    }
}
