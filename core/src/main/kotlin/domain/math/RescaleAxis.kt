package domain.math

object RescaleAxis {
    fun rescaleAxis(axis: Array<Double>, max: Double): Array<Double> {
        require(axis.size >= 2) { "Axis must contain at least 2 breakpoints" }
        require(axis.all { it.isFinite() }) { "Axis breakpoints must be finite" }
        val origSpan = axis.last() - axis.first()
        require(origSpan > 0.0) {
            "Axis end (${axis.last()}) must be greater than start (${axis.first()})"
        }
        require(max.isFinite() && max > axis.first()) {
            "Target axis maximum ($max) must be a finite value greater than axis start (${axis.first()})"
        }

        val range = max - axis[0]
        return Array(axis.size) { i ->
            when (i) {
                0 -> axis[0]
                axis.lastIndex -> max
                else -> axis[0] + ((axis[i] - axis[0]) / origSpan) * range
            }
        }
    }
}
