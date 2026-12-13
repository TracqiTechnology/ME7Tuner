package domain.model.mlhfm

import domain.math.CurveFitter
import domain.math.map.Map3d

object MlhfmFitter {
    fun fitMlhfm(
        mlhfmMap: Map3d,
        degree: Int,
        enforceMonotone: Boolean = false,
        mlofsKgH: Double = 0.0
    ): Map3d {
        require(mlhfmMap.yAxis.size >= 2 && mlhfmMap.zAxis.size == mlhfmMap.yAxis.size && mlhfmMap.zAxis.all { it.isNotEmpty() }) {
            "MLHFM map must have at least 2 valid rows"
        }
        val y = mlhfmMap.yAxis.toList()
        val z = mlhfmMap.zAxis.map { it[0] }

        val coeff = CurveFitter.fitCurve(y, z, degree)
        val fit = CurveFitter.buildCurve(coeff, y)
        require(fit.all { it.isFinite() }) {
            "Polynomial fit produced non-finite values for degree $degree"
        }

        val floorVal = if (mlofsKgH > 0.0) 0.0 else 0.0
        val clamped = DoubleArray(z.size) { i ->
            if (mlofsKgH > 0.0 && z[i] <= mlofsKgH) z[i] else maxOf(floorVal, fit[i])
        }
        val finalValues = if (enforceMonotone) projectNonDecreasingPava(clamped) else clamped
        val zOut = Array(z.size) { i -> arrayOf(finalValues[i]) }

        return Map3d(emptyArray(), y.toTypedArray(), zOut)
    }

    /**
     * Pool Adjacent Violators Algorithm (PAVA) — least-squares projection onto monotonically
     * non-decreasing sequences, eliminating polynomial ringing/negative-slope inversions in MLHFM.
     */
    internal fun projectNonDecreasingPava(values: DoubleArray): DoubleArray {
        if (values.size <= 1) return values.copyOf()
        // Each block holds (sum, count, startIdx, endIdx)
        val sums = DoubleArray(values.size)
        val counts = IntArray(values.size)
        var nBlocks = 0
        for (v in values) {
            sums[nBlocks] = v
            counts[nBlocks] = 1
            nBlocks++
            while (nBlocks >= 2 && (sums[nBlocks - 2] / counts[nBlocks - 2]) > (sums[nBlocks - 1] / counts[nBlocks - 1])) {
                sums[nBlocks - 2] += sums[nBlocks - 1]
                counts[nBlocks - 2] += counts[nBlocks - 1]
                nBlocks--
            }
        }
        val out = DoubleArray(values.size)
        var cursor = 0
        for (b in 0 until nBlocks) {
            val avg = sums[b] / counts[b]
            repeat(counts[b]) { out[cursor++] = avg }
        }
        return out
    }
}
