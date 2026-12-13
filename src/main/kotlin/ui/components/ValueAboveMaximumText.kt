package ui.components

/**
 * [value], known to be above [max], printed with three decimals, or with as
 * many more as it takes not to read the same as the maximum it exceeds.
 */
fun valueAboveMaximumText(value: Double, max: Double): String {
    val decimals = (3..9).firstOrNull { "%.${it}f".format(java.util.Locale.ROOT, value) != "%.${it}f".format(java.util.Locale.ROOT, max) } ?: 9
    return "%.${decimals}f".format(java.util.Locale.ROOT, value)
}
