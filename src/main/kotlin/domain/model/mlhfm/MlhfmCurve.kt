package domain.model.mlhfm

import domain.math.map.Map3d

/** Algorithms use a column curve; BIN writes must retain the source table layout. */
object MlhfmCurve {
    fun toColumn(native: Map3d): Map3d {
        val horizontal = native.zAxis.size == 1 && native.zAxis[0].size > 1
        val voltage = if (horizontal) native.xAxis else native.yAxis
        val values = if (horizontal) native.zAxis[0] else {
            require(native.zAxis.all { it.size == 1 }) { "MLHFM must be a one-dimensional curve." }
            native.zAxis.map { it[0] }.toTypedArray()
        }
        require(voltage.size > 1 && voltage.size == values.size) {
            "MLHFM requires a voltage breakpoint for every airflow value. Check the XDF axis definition."
        }
        require(voltage.all { it.isFinite() } && voltage.toList().zipWithNext().all { (a, b) -> a < b }) {
            "MLHFM voltage breakpoints must be finite and strictly increasing. Check for missing XDF labels."
        }
        require(values.all { it.isFinite() }) { "MLHFM airflow values must be finite." }
        return Map3d(emptyArray(), voltage, Array(values.size) { arrayOf(values[it]) })
    }

    /**
     * Detect an un-subtracted Bosch HFM5 MLOFS offset (~200 kg/h) in a column or native MLHFM curve.
     * Standard ME7 XDFs with `0.1*X - 200` start at 0 kg/h (returns 0.0); raw `0.1*X` XDFs start at ~200 kg/h.
     */
    fun detectMlofsKgH(mlhfm: Map3d): Double {
        val values = runCatching { toColumn(mlhfm).zAxis.map { it[0] } }.getOrNull() ?: return 0.0
        val first = values.firstOrNull() ?: return 0.0
        val minVal = values.minOrNull() ?: return 0.0
        return if (first in 180.0..220.0 && minVal in 150.0..220.0) 200.0 else 0.0
    }

    fun forWrite(column: Map3d, native: Map3d): Map3d {
        val source = toColumn(native)
        val corrected = toColumn(column)
        require(source.yAxis.contentEquals(corrected.yAxis)) { "MLHFM voltage breakpoints cannot change during correction." }
        return Map3d(native).apply {
            zAxis = if (native.zAxis.size == 1) {
                arrayOf(corrected.zAxis.map { it[0] }.toTypedArray())
            } else Array(corrected.zAxis.size) { corrected.zAxis[it].copyOf() }
        }
    }
}
