package ui.components

/**
 * Parses a user-entered or pasted decimal number accepting either `.` or `,` as the decimal
 * separator (so tuners on European keyboards / WinOLS / Swedish Excel can type `9,8` or paste
 * `12,75` seamlessly).
 *
 * Rules:
 * - Leading/trailing ASCII and non-breaking whitespace is trimmed.
 * - Standard dot decimals (`14.7`, `-13.5`, `.75`, `1e-3`) parse as usual.
 * - A single comma with no dots (`14,7`, `-13,5`, `,75`, `1,5e2`) is treated as a decimal point.
 * - Ambiguous strings with multiple commas (`1,2,3`), multiple dots (`1.2.3`), or mixed dots and
 *   commas (`1.2,3`), as well as `NaN` / `Infinity`, are rejected (`null`).
 */
fun String.parseDecimalOrNull(): Double? {
    val trimmed = trim { it.isWhitespace() || it == '\u00A0' || it == '\u202F' }
    if (trimmed.isEmpty()) return null
    val commaCount = trimmed.count { it == ',' }
    val dotCount = trimmed.count { it == '.' }
    val normalized = when {
        commaCount == 0 -> trimmed
        commaCount == 1 && dotCount == 0 -> trimmed.replace(',', '.')
        else -> return null
    }
    return normalized.toDoubleOrNull()?.takeIf { it.isFinite() }
}
