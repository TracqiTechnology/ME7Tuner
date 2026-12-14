package domain.math.map

class Map3d {
    var xAxis: Array<Double>
    var yAxis: Array<Double>
    var zAxis: Array<Array<Double>>

    constructor() {
        xAxis = emptyArray()
        yAxis = emptyArray()
        zAxis = emptyArray()
    }

    constructor(xAxis: Array<Double>, yAxis: Array<Double>, zAxis: Array<Array<Double>>) {
        this.xAxis = xAxis.copyOf()
        this.yAxis = yAxis.copyOf()
        this.zAxis = Array(zAxis.size) { zAxis[it].copyOf() }
    }

    constructor(map3d: Map3d) {
        this.xAxis = map3d.xAxis.copyOf()
        this.yAxis = map3d.yAxis.copyOf()
        this.zAxis = Array(map3d.zAxis.size) { map3d.zAxis[it].copyOf() }
    }

    /**
     * Bilinear interpolation lookup.
     * x corresponds to xAxis (columns), y corresponds to yAxis (rows).
     * Inputs are clamped to axis boundaries.
     * Returns 0.0 for empty maps.
     */
    fun lookup(x: Double, y: Double): Double {
        if (xAxis.isEmpty() || yAxis.isEmpty() || zAxis.isEmpty() || zAxis[0].isEmpty()) return 0.0

        // Clamp inputs to axis bounds (supports both ascending and descending axes)
        val xMin = minOf(xAxis.first(), xAxis.last())
        val xMax = maxOf(xAxis.first(), xAxis.last())
        val yMin = minOf(yAxis.first(), yAxis.last())
        val yMax = maxOf(yAxis.first(), yAxis.last())
        val xClamped = x.coerceIn(xMin, xMax)
        val yClamped = y.coerceIn(yMin, yMax)

        // Find bounding indices
        val xIdx = findLowerIndex(xAxis, xClamped).coerceIn(0, zAxis[0].size - 1)
        val xIdx1 = (xIdx + 1).coerceAtMost(minOf(xAxis.size, zAxis[0].size) - 1)

        val yIdx = findLowerIndex(yAxis, yClamped).coerceIn(0, zAxis.size - 1)
        val yIdx1 = (yIdx + 1).coerceAtMost(minOf(yAxis.size, zAxis.size) - 1)

        // Compute interpolation fractions (guard duplicate breakpoints)
        val xSpan = xAxis[xIdx1] - xAxis[xIdx]
        val ySpan = yAxis[yIdx1] - yAxis[yIdx]
        val xFrac = if (xIdx == xIdx1 || xSpan == 0.0) 0.0 else (xClamped - xAxis[xIdx]) / xSpan
        val yFrac = if (yIdx == yIdx1 || ySpan == 0.0) 0.0 else (yClamped - yAxis[yIdx]) / ySpan

        // Read four corner values
        val z00 = zAxis[yIdx][xIdx]
        val z01 = zAxis[yIdx][xIdx1]
        val z10 = zAxis[yIdx1][xIdx]
        val z11 = zAxis[yIdx1][xIdx1]

        // Bilinear interpolation
        val z0 = z00 + (z01 - z00) * xFrac
        val z1 = z10 + (z11 - z10) * xFrac

        return z0 + (z1 - z0) * yFrac
    }

    private fun findLowerIndex(axis: Array<Double>, value: Double): Int {
        for (i in 0 until axis.size - 1) {
            val lo = minOf(axis[i], axis[i + 1])
            val hi = maxOf(axis[i], axis[i + 1])
            if (value in lo..hi) return i
        }
        return (axis.size - 2).coerceAtLeast(0)
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is Map3d) return false
        return xAxis.contentEquals(other.xAxis) &&
                yAxis.contentEquals(other.yAxis) &&
                zAxis.contentDeepEquals(other.zAxis)
    }

    override fun hashCode(): Int {
        var result = xAxis.contentHashCode()
        result = 31 * result + yAxis.contentHashCode()
        result = 31 * result + zAxis.contentDeepHashCode()
        return result
    }

    override fun toString(): String {
        val zAxisString = zAxis.joinToString("\n") { it.contentToString() }
        return "Map3d{xAxis=${xAxis.contentToString()}\n, yAxis=${yAxis.contentToString()}\n, zAxis=$zAxisString}"
    }

    companion object {
        fun transpose(map3d: Map3d): Map3d {
            val data = transposeMatrix(map3d.zAxis)
            return Map3d(map3d.yAxis, map3d.xAxis, data)
        }

        private fun transposeMatrix(matrix: Array<Array<Double>>): Array<Array<Double>> {
            if (matrix.isEmpty() || matrix[0].isEmpty()) return emptyArray()
            val m = matrix.size
            val n = matrix[0].size
            return Array(n) { x -> Array(m) { y -> matrix[y][x] } }
        }
    }
}
