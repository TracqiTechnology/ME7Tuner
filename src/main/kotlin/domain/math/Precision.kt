package domain.math

import kotlin.math.pow
import kotlin.math.roundToLong

object Precision {
    fun round(value: Double, precision: Int): Double {
        if (!value.isFinite()) return value
        val scale = 10.0.pow(precision.coerceAtLeast(0))
        val scaled = value * scale
        if (!scaled.isFinite() || kotlin.math.abs(scaled) > Long.MAX_VALUE.toDouble() / 2.0) return value
        return scaled.roundToLong().toDouble() / scale
    }
}
