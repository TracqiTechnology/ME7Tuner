package domain.math

import java.util.Arrays

object LinearInterpolation {

    fun interpolate(xIn: Array<Double>, yIn: Array<Double>, xi: Array<Double>): Array<Double> {
        val x = Array(xIn.size) { i -> if (xIn[i] == 0.0) 0.0 else xIn[i] }
        val y = yIn.clone()

        require(x.size == y.size) { "X and Y must be the same length" }
        require(x.size > 1) { "X must contain more than one value" }

        val dx = DoubleArray(x.size - 1)
        val dy = DoubleArray(x.size - 1)
        val slope = DoubleArray(x.size - 1)
        val intercept = DoubleArray(x.size - 1)

        require(x.all { it.isFinite() }) { "X breakpoints must be finite" }

        for (i in 0 until x.size - 1) {
            dx[i] = x[i + 1] - x[i]
            if (dx[i] < 0) {
                throw IllegalArgumentException("X must be sorted ${x[i + 1]} ${x[i]}")
            }
            dy[i] = y[i + 1] - y[i]
            if (dx[i] == 0.0) {
                slope[i] = 0.0
                intercept[i] = y[i]
            } else {
                slope[i] = dy[i] / dx[i]
                intercept[i] = y[i] - x[i] * slope[i]
            }
        }

        return Array(xi.size) { i ->
            val q = if (xi[i] == 0.0) 0.0 else xi[i]
            when {
                q.isNaN() -> Double.NaN
                q <= x[0] -> y[0]
                q >= x[x.size - 1] -> y[y.size - 1]
                else -> {
                    val loc = Arrays.binarySearch(x, q)
                    if (loc >= 0) {
                        y[loc]
                    } else {
                        val idx = (-loc - 2).coerceIn(0, slope.size - 1)
                        slope[idx] * q + intercept[idx]
                    }
                }
            }
        }
    }
}
