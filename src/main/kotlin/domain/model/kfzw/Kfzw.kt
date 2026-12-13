package domain.model.kfzw

import domain.math.Index
import domain.math.LinearExtrapolation

object Kfzw {
    fun generateKfzw(xAxisOld: Array<Double>, kfzwOld: Array<Array<Double>>, xAxisNew: Array<Double>): Array<Array<Double>> {
        if (kfzwOld.isEmpty() || kfzwOld[0].isEmpty() || xAxisOld.isEmpty() || xAxisNew.isEmpty()) {
            return emptyArray()
        }
        return Array(kfzwOld.size) { i ->
            val cols = minOf(xAxisOld.size, kfzwOld[i].size)
            Array(xAxisNew.size) { j ->
                if (cols == 0) return@Array -13.5
                if (cols == 1) return@Array maxOf(kfzwOld[i][0], -13.5)

                var indexKey = Index.getInsertIndex(xAxisOld.take(cols), xAxisNew[j])

                if (indexKey > 0 && indexKey < cols - 1 && xAxisNew[j] < xAxisOld[indexKey]) {
                    indexKey--
                }

                var i0: Int
                var i1: Int
                if (indexKey < cols - 1) {
                    i0 = indexKey
                    i1 = indexKey + 1
                } else {
                    i0 = indexKey - 1
                    i1 = indexKey
                }

                // If duplicate axis breakpoints collapse x0 == x1, widen to a distinct neighbor if one exists
                while (xAxisOld[i0] == xAxisOld[i1] && i1 < cols - 1) i1++
                while (xAxisOld[i0] == xAxisOld[i1] && i0 > 0) i0--

                val x0 = xAxisOld[i0]
                val x1 = xAxisOld[i1]
                val y0 = kfzwOld[i][i0]
                val y1 = kfzwOld[i][i1]

                maxOf(LinearExtrapolation.extrapolate(arrayOf(x0, x1), arrayOf(y0, y1), xAxisNew[j]), -13.5)
            }
        }
    }
}
