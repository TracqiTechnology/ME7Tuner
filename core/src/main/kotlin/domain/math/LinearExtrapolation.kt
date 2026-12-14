package domain.math

object LinearExtrapolation {
    fun extrapolate(x: Array<Double>, y: Array<Double>, v: Double): Double {
        if (x.isEmpty() || y.isEmpty()) return 0.0
        if (x.size < 2 || y.size < 2) return if (y[0].isFinite()) y[0] else 0.0
        val dx = x[1] - x[0]
        if (!dx.isFinite() || dx == 0.0) {
            return if (y[0].isFinite()) y[0] else 0.0
        }
        val res = y[0] + (v - x[0]) / dx * (y[1] - y[0])
        return if (res.isFinite()) res else if (y[0].isFinite()) y[0] else 0.0
    }
}
