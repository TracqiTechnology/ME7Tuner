package domain.model.optimizer

import data.model.EcuPlatform
import domain.math.map.Map3d
import domain.model.simulator.PidSimulator
import ecu.registry.EcuModules
import kotlin.math.abs
import kotlin.math.sign

/**
 * Closed-loop boost PID gain optimizer for Bosch ME7 and MED17 (`KFLDRQ0`, `KFLDRQ1`, `KFLDRQ2`).
 *
 * Bins measured WOT boost control dynamics (`lde = pvds_w - psrg_w` / `plsol - pvdks`, RPM,
 * duty saturation against `KFLDIMX`, sign reversals, overshoot, and sluggish lag) directly onto
 * the `(nmot, |lde|)` grid of `KFLDRQ0` (P), `KFLDRQ1` (I), and `KFLDRQ2` (D).
 *
 * Safety invariants:
 * - Untouched `(RPM, |lde|)` cells stay bit-for-bit identical to the input BIN map.
 * - Per-iteration gain multipliers are bounded (`0.75..1.25` for P/I, `0.75..1.30` for D).
 * - Never increases `KFLDRQ1` in cells where the integrator is already pinned at `KFLDIMX`
 *   (windup requires `KFLDIMX` headroom, not larger I-gain).
 * - On ME7, enforces Bosch Funktionsrahmen LDRPID Finding 10 (`KFLDRQ2 = 0` below 2500 RPM and
 *   `KFLDRQ2 <= 0.6 * KFLDRQ0`).
 * - Always re-simulates the longest pull with [PidSimulator] to surface before/after PID tracking.
 */
object PidGainOptimizer {

    data class PidOptimizationResult(
        val suggestedKfldrq0: Map3d?,
        val suggestedKfldrq1: Map3d?,
        val suggestedKfldrq2: Map3d?,
        val kfldrq0Delta: MapDelta?,
        val kfldrq1Delta: MapDelta?,
        val kfldrq2Delta: MapDelta?,
        val changedCellsQ0: Int,
        val changedCellsQ1: Int,
        val changedCellsQ2: Int,
        val baselineSimulation: PidSimulator.PidSimulationResult,
        val predictedSimulation: PidSimulator.PidSimulationResult,
        val summaryLines: List<String>,
        val measuredSamples: Int
    ) {
        val hasAnySuggestion: Boolean
            get() = suggestedKfldrq0 != null || suggestedKfldrq1 != null || suggestedKfldrq2 != null
    }

    private class CellStats {
        var samples: Int = 0
        var overshootCount: Int = 0
        var maxOvershootMbar: Double = 0.0
        var approachOvershootCount: Int = 0
        var reversals: Int = 0
        var sluggishCount: Int = 0
        var windupCount: Int = 0
        var absLdeSum: Double = 0.0
    }

    /**
     * Optimize `KFLDRQ0` (P), `KFLDRQ1` (I), and `KFLDRQ2` (D) from time-ordered WOT pulls.
     *
     * Returns `null` only if no pulls exist or none of `kfldrq0`/`kfldrq1`/`kfldrq2` is configured.
     */
    fun optimize(
        pulls: List<List<OptimizerCalculator.WotLogEntry>>,
        kfldrq0: Map3d?,
        kfldrq1: Map3d?,
        kfldrq2: Map3d?,
        kfldrl: Map3d?,
        kfldimx: Map3d?,
        platform: EcuPlatform = EcuPlatform.MED17,
        toleranceMbar: Double = 50.0,
        minSamplesPerCell: Int = 3,
        maxEncodableQ0: Double? = null,
        maxEncodableQ1: Double? = null,
        maxEncodableQ2: Double? = null
    ): PidOptimizationResult? {
        val nonEmptyPulls = pulls.filter { it.size >= 5 }
        if (nonEmptyPulls.isEmpty()) return null
        if (kfldrq0 == null && kfldrq1 == null && kfldrq2 == null) return null

        val longestPull = nonEmptyPulls.maxBy { it.size }
        val baselineSim = PidSimulator.simulate(
            pullEntries = longestPull,
            kfldrq0 = kfldrq0,
            kfldrq1 = kfldrq1,
            kfldrq2 = kfldrq2,
            kfldrl = kfldrl,
            kfldimx = kfldimx,
            platform = platform
        )

        val totalSamples = nonEmptyPulls.sumOf { it.size }

        val q0Out = kfldrq0?.let { map ->
            optimizeSingleMap(
                map = map,
                pulls = nonEmptyPulls,
                kfldimx = kfldimx,
                toleranceMbar = toleranceMbar,
                minSamples = minSamplesPerCell,
                role = GainRole.P,
                platform = platform,
                referencePMap = null,
                maxEncodable = maxEncodableQ0
            )
        }
        val q1Out = kfldrq1?.let { map ->
            optimizeSingleMap(
                map = map,
                pulls = nonEmptyPulls,
                kfldimx = kfldimx,
                toleranceMbar = toleranceMbar,
                minSamples = minSamplesPerCell,
                role = GainRole.I,
                platform = platform,
                referencePMap = null,
                maxEncodable = maxEncodableQ1
            )
        }
        val q2Out = kfldrq2?.let { map ->
            optimizeSingleMap(
                map = map,
                pulls = nonEmptyPulls,
                kfldimx = kfldimx,
                toleranceMbar = toleranceMbar,
                minSamples = minSamplesPerCell,
                role = GainRole.D,
                platform = platform,
                referencePMap = q0Out?.first ?: kfldrq0,
                maxEncodable = maxEncodableQ2
            )
        }

        val suggestedQ0 = q0Out?.takeIf { it.second > 0 }?.first
        val suggestedQ1 = q1Out?.takeIf { it.second > 0 }?.first
        val suggestedQ2 = q2Out?.takeIf { it.second > 0 }?.first

        val predictedSim = PidSimulator.simulate(
            pullEntries = longestPull,
            kfldrq0 = suggestedQ0 ?: kfldrq0,
            kfldrq1 = suggestedQ1 ?: kfldrq1,
            kfldrq2 = suggestedQ2 ?: kfldrq2,
            kfldrl = kfldrl,
            kfldimx = kfldimx,
            platform = platform
        )

        val deltaQ0 = if (kfldrq0 != null && suggestedQ0 != null) {
            buildDelta("KFLDRQ0", kfldrq0, suggestedQ0, q0Out!!.third)
        } else null
        val deltaQ1 = if (kfldrq1 != null && suggestedQ1 != null) {
            buildDelta("KFLDRQ1", kfldrq1, suggestedQ1, q1Out!!.third)
        } else null
        val deltaQ2 = if (kfldrq2 != null && suggestedQ2 != null) {
            buildDelta("KFLDRQ2", kfldrq2, suggestedQ2, q2Out!!.third)
        } else null

        val summaryLines = mutableListOf<String>()
        val diag = baselineSim.diagnosis
        if (diag.overshootDetected) {
            summaryLines.add("Detected %.0f mbar boost overshoot in logged pull.".format(java.util.Locale.ROOT, diag.overshootMagnitude))
        }
        if (diag.oscillationDetected) {
            summaryLines.add("Detected boost oscillation (${diag.oscillationCount} lde sign reversals).")
        }
        if (diag.windupDetected) {
            summaryLines.add("I-term saturated at KFLDIMX for %.0f ms — held KFLDRQ1 in saturated cells (raise KFLDIMX for headroom).".format(java.util.Locale.ROOT, diag.windupDurationMs))
        }
        if (diag.slowConvergence) {
            summaryLines.add("Slow boost convergence (%.0f ms to within 20 mbar).".format(java.util.Locale.ROOT, diag.convergenceTimeMs))
        }

        fun addMapChangeLine(name: String, roleDesc: String, orig: Map3d?, sugg: Map3d?, changed: Int) {
            if (orig == null || sugg == null || changed <= 0) return
            var pctSum = 0.0
            var pctCount = 0
            for (r in orig.zAxis.indices) {
                for (c in orig.zAxis[r].indices) {
                    val o = orig.zAxis[r][c]
                    val s = sugg.zAxis[r][c]
                    if (abs(s - o) > 1e-4) {
                        if (o > 1e-4) {
                            pctSum += ((s - o) / o) * 100.0
                            pctCount++
                        }
                    }
                }
            }
            val avgPct = if (pctCount > 0) pctSum / pctCount else 0.0
            summaryLines.add(
                "$name ($roleDesc): %+.1f%% avg across $changed cell(s)".format(java.util.Locale.ROOT, avgPct)
            )
        }

        addMapChangeLine("KFLDRQ0", "P-gain", kfldrq0, suggestedQ0, q0Out?.second ?: 0)
        addMapChangeLine("KFLDRQ1", "I-gain", kfldrq1, suggestedQ1, q1Out?.second ?: 0)
        addMapChangeLine("KFLDRQ2", "D-gain", kfldrq2, suggestedQ2, q2Out?.second ?: 0)

        if (summaryLines.isEmpty()) {
            summaryLines.add("PID gains look balanced across $totalSamples WOT samples — no KFLDRQ0/Q1/Q2 changes needed.")
        }

        return PidOptimizationResult(
            suggestedKfldrq0 = suggestedQ0,
            suggestedKfldrq1 = suggestedQ1,
            suggestedKfldrq2 = suggestedQ2,
            kfldrq0Delta = deltaQ0,
            kfldrq1Delta = deltaQ1,
            kfldrq2Delta = deltaQ2,
            changedCellsQ0 = q0Out?.second ?: 0,
            changedCellsQ1 = q1Out?.second ?: 0,
            changedCellsQ2 = q2Out?.second ?: 0,
            baselineSimulation = baselineSim,
            predictedSimulation = predictedSim,
            summaryLines = summaryLines,
            measuredSamples = totalSamples
        )
    }

    private enum class GainRole { P, I, D }

    private fun optimizeSingleMap(
        map: Map3d,
        pulls: List<List<OptimizerCalculator.WotLogEntry>>,
        kfldimx: Map3d?,
        toleranceMbar: Double,
        minSamples: Int,
        role: GainRole,
        platform: EcuPlatform,
        referencePMap: Map3d?,
        maxEncodable: Double? = null
    ): Triple<Map3d, Int, Array<IntArray>> {
        val rows = map.yAxis.size
        val cols = map.xAxis.size
        val sampleCounts = Array(rows) { IntArray(cols) }
        if (rows == 0 || cols == 0 || map.zAxis.size != rows) {
            return Triple(Map3d(map), 0, sampleCounts)
        }

        val stats = Array(rows) { Array(cols) { CellStats() } }

        for (pull in pulls) {
            var lastSign = 0
            var reachedTarget = false
            // Pre-mark indices right before an overshoot so D-gain catches the approach phase.
            val overshootSoon = BooleanArray(pull.size)
            for (i in pull.indices) {
                val lde = pull[i].requestedMap - pull[i].actualMap
                if (abs(lde) < 35.0 || lde <= 0.0) reachedTarget = true
                if (reachedTarget && lde < -30.0) {
                    for (k in maxOf(0, i - 4)..i) overshootSoon[k] = true
                }
            }

            reachedTarget = false
            for (i in pull.indices) {
                val entry = pull[i]
                val lde = entry.requestedMap - entry.actualMap
                val absLde = abs(lde)
                if (absLde < 35.0 || lde <= 0.0) reachedTarget = true

                val r = nearestIndex(map.yAxis, entry.rpm)
                val c = nearestIndex(map.xAxis, absLde)
                val cell = stats[r][c]
                cell.samples++
                sampleCounts[r][c]++
                cell.absLdeSum += absLde

                if (reachedTarget && lde < -30.0) {
                    cell.overshootCount++
                    cell.maxOvershootMbar = maxOf(cell.maxOvershootMbar, absLde)
                }
                if (overshootSoon[i] && i > 0) {
                    val prevLde = pull[i - 1].requestedMap - pull[i - 1].actualMap
                    if (lde < prevLde - 8.0) {
                        cell.approachOvershootCount++
                    }
                }
                if (absLde > 15.0) {
                    val s = lde.sign.toInt()
                    if (s != 0 && lastSign != 0 && s != lastSign) {
                        cell.reversals++
                    }
                    if (s != 0) lastSign = s
                }

                // Distinguish true sluggish PID convergence from KFLDIMX ceiling / turbo hardware limit
                val relReq = entry.relativeRequestedMbar.coerceAtLeast(0.0)
                val imax = if (kfldimx != null && relReq > 0.0) {
                    kfldimx.lookup(relReq, entry.rpm).takeIf { it.isFinite() && it > 0.0 } ?: 95.0
                } else 95.0
                val isBoosted = entry.actualMap > entry.barometricPressure + 250.0
                val atCeiling = entry.wgdc >= imax - 2.0 || entry.wgdc >= 92.0

                if (lde > toleranceMbar && entry.rpm >= 2200.0 && isBoosted) {
                    if (atCeiling) {
                        cell.windupCount++
                    } else {
                        cell.sluggishCount++
                    }
                }
            }
        }

        val physics = EcuModules.forPlatform(platform).physics
        val rawFactors = Array(rows) { DoubleArray(cols) { 1.0 } }
        val touched = Array(rows) { BooleanArray(cols) }

        for (r in 0 until rows) {
            val rpm = map.yAxis[r]
            for (c in 0 until cols) {
                val cell = stats[r][c]
                if (cell.samples < minSamples) continue
                val n = cell.samples.toDouble()
                val revRate = cell.reversals / n
                val overRate = cell.overshootCount / n
                val approachRate = cell.approachOvershootCount / n
                val sluggishRate = cell.sluggishCount / n
                val windupRate = cell.windupCount / n
                val ldeBp = map.xAxis[c]

                val factor = when (role) {
                    GainRole.P -> when {
                        revRate >= 0.14 && ldeBp <= 300.0 -> {
                            (1.0 - (0.10 + (revRate - 0.14) * 0.50)).coerceIn(0.75, 0.92)
                        }
                        overRate >= 0.15 || cell.maxOvershootMbar >= 50.0 -> {
                            val sev = ((cell.maxOvershootMbar - 30.0) / 200.0).coerceIn(0.0, 1.0)
                            (1.0 - (0.06 + 0.12 * sev)).coerceIn(0.80, 0.94)
                        }
                        sluggishRate >= 0.35 && windupRate < 0.25 && cell.overshootCount == 0 -> {
                            val sev = ((sluggishRate - 0.35) / 0.65).coerceIn(0.0, 1.0)
                            (1.0 + 0.06 + 0.12 * sev).coerceIn(1.06, 1.20)
                        }
                        else -> 1.0
                    }

                    GainRole.I -> when {
                        windupRate >= 0.35 -> {
                            // Never raise I-gain while pinned at KFLDIMX; trim slightly if it also overshoots
                            if (cell.overshootCount > 0) 0.92 else 1.0
                        }
                        revRate >= 0.14 && ldeBp <= 300.0 -> {
                            (1.0 - (0.08 + (revRate - 0.14) * 0.40)).coerceIn(0.78, 0.92)
                        }
                        overRate >= 0.15 || cell.maxOvershootMbar >= 50.0 -> {
                            val sev = ((cell.maxOvershootMbar - 30.0) / 200.0).coerceIn(0.0, 1.0)
                            (1.0 - (0.08 + 0.12 * sev)).coerceIn(0.78, 0.92)
                        }
                        sluggishRate >= 0.30 && cell.overshootCount == 0 -> {
                            val sev = ((sluggishRate - 0.30) / 0.70).coerceIn(0.0, 1.0)
                            (1.0 + 0.10 + 0.15 * sev).coerceIn(1.10, 1.25)
                        }
                        else -> 1.0
                    }

                    GainRole.D -> when {
                        physics.isPidDForbiddenAtRpm(rpm) -> 1.0 // e.g. ME7 FR Finding 10: keep 0 below 2500 RPM
                        overRate >= 0.12 || approachRate >= 0.18 || cell.maxOvershootMbar >= 40.0 -> {
                            val sev = ((maxOf(cell.maxOvershootMbar - 30.0, 20.0)) / 150.0).coerceIn(0.0, 1.0)
                            (1.0 + 0.10 + 0.20 * sev).coerceIn(1.10, 1.30)
                        }
                        revRate >= 0.22 && cell.maxOvershootMbar < 35.0 -> {
                            // High-frequency derivative jitter without real overshoot -> back off D
                            (1.0 - 0.12).coerceIn(0.80, 0.92)
                        }
                        else -> 1.0
                    }
                }

                if (abs(factor - 1.0) >= 0.02) {
                    rawFactors[r][c] = factor
                    touched[r][c] = true
                }
            }
        }

        // Smooth factors gently along RPM rows for modified cells only (untouched cells stay exact).
        val newZ = Array(rows) { r -> Array(cols) { c -> map.zAxis[r][c] } }
        var changedCount = 0

        for (r in 0 until rows) {
            for (c in 0 until cols) {
                if (!touched[r][c]) continue
                var wSum = 0.6
                var fSum = 0.6 * rawFactors[r][c]
                if (r > 0 && touched[r - 1][c]) { wSum += 0.2; fSum += 0.2 * rawFactors[r - 1][c] }
                if (r + 1 < rows && touched[r + 1][c]) { wSum += 0.2; fSum += 0.2 * rawFactors[r + 1][c] }
                val smoothedFactor = fSum / wSum

                val oldVal = map.zAxis[r][c]
                var candidate = if (role == GainRole.D && oldVal <= 1e-4 && smoothedFactor > 1.05) {
                    // Seed gently only if adjacent columns have non-zero D-gain (avoids populating 0-edge columns)
                    val neighborD = listOfNotNull(
                        map.zAxis[r].getOrNull(c - 1)?.takeIf { it > 1e-4 },
                        map.zAxis[r].getOrNull(c + 1)?.takeIf { it > 1e-4 }
                    ).average().takeIf { it.isFinite() && it > 0.0 }
                    if (neighborD != null) neighborD * 0.25 else oldVal
                } else {
                    oldVal * smoothedFactor
                }

                // Enforce platform-specific KFLDRQ2 bounds (e.g. ME7 FR Finding 10)
                if (role == GainRole.D) {
                    candidate = physics.enforcePidDConstraints(candidate, map.yAxis[r], map.xAxis[c], referencePMap)
                }

                val upperCeiling = when {
                    maxEncodable != null && maxEncodable.isFinite() && maxEncodable > 0.0 -> maxEncodable
                    else -> physics.defaultMaxPidGain?.takeIf { it.isFinite() && it > 0.0 }?.let { maxOf(it, oldVal) }
                }
                candidate = if (upperCeiling != null) {
                    candidate.coerceIn(0.0, upperCeiling)
                } else {
                    candidate.coerceAtLeast(0.0)
                }
                if (abs(candidate - oldVal) >= maxOf(0.005, abs(oldVal) * 0.015)) {
                    newZ[r][c] = candidate
                    changedCount++
                }
            }
        }

        val outMap = Map3d(map.xAxis.copyOf(), map.yAxis.copyOf(), newZ)
        return Triple(outMap, changedCount, sampleCounts)
    }

    private fun buildDelta(
        name: String,
        original: Map3d,
        suggested: Map3d,
        sampleCounts: Array<IntArray>
    ): MapDelta {
        val rows = original.zAxis.size
        val cols = original.zAxis.firstOrNull()?.size ?: 0
        val absolute = Array(rows) { r ->
            Array(cols) { c -> suggested.zAxis[r][c] - original.zAxis[r][c] }
        }
        val relative = Array(rows) { r ->
            Array(cols) { c ->
                val o = original.zAxis[r][c]
                if (abs(o) > 1e-6) ((suggested.zAxis[r][c] - o) / o) * 100.0 else 0.0
            }
        }
        var cellsWithData = 0
        var modSamplesSum = 0
        var modCells = 0
        for (r in 0 until rows) {
            for (c in 0 until cols) {
                val cnt = sampleCounts.getOrNull(r)?.getOrNull(c) ?: 0
                if (cnt > 0) cellsWithData++
                if (abs(absolute[r][c]) > 1e-4) {
                    modSamplesSum += cnt
                    modCells++
                }
            }
        }
        return MapDelta(
            mapName = name,
            current = original,
            suggested = suggested,
            delta = Map3d(original.xAxis.copyOf(), original.yAxis.copyOf(), absolute),
            deltaPercent = Map3d(original.xAxis.copyOf(), original.yAxis.copyOf(), relative),
            sampleCounts = sampleCounts,
            cellsWithData = cellsWithData,
            totalCells = rows * cols,
            avgSamplesPerModifiedCell = if (modCells > 0) modSamplesSum.toDouble() / modCells else 0.0
        )
    }

    private fun nearestIndex(axis: Array<Double>, value: Double): Int {
        var best = 0
        var bestDist = abs(axis[0] - value)
        for (i in 1 until axis.size) {
            val d = abs(axis[i] - value)
            if (d < bestDist) {
                bestDist = d
                best = i
            }
        }
        return best
    }
}
