package domain.math

import org.apache.commons.math3.analysis.polynomials.PolynomialFunction
import org.apache.commons.math3.fitting.PolynomialCurveFitter
import org.apache.commons.math3.fitting.WeightedObservedPoints

object CurveFitter {
    const val MAX_POLYNOMIAL_DEGREE = 15

    fun fitCurve(x: List<Double>, y: List<Double>, degree: Int): DoubleArray {
        require(x.size == y.size) { "x and y must have equal length" }
        require(x.size >= 2) { "At least 2 data points are required for curve fitting" }
        val maxDegree = minOf(MAX_POLYNOMIAL_DEGREE, x.size - 1)
        require(degree in 1..maxDegree) {
            "Polynomial degree must be between 1 and $maxDegree (got $degree)"
        }
        val obs = WeightedObservedPoints()
        for (i in x.indices) {
            val xi = x[i]
            val yi = y[i]
            require(xi.isFinite() && yi.isFinite()) {
                "Curve fitting data contains non-finite values at index $i"
            }
            obs.add(xi, yi)
        }
        val coeff = try {
            PolynomialCurveFitter.create(degree).fit(obs.toList())
        } catch (e: Exception) {
            throw IllegalArgumentException("Polynomial curve fit failed for degree $degree: ${e.message}", e)
        }
        require(coeff.all { it.isFinite() }) {
            "Polynomial curve fit produced non-finite coefficients for degree $degree"
        }
        return coeff
    }

    fun buildCurve(coeff: DoubleArray, x: List<Double>): List<Double> {
        val polynomialFunction = PolynomialFunction(coeff)
        return x.map { polynomialFunction.value(it) }
    }
}
