package data.logger

import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/**
 * Reads a logger CSV as text. ME7-Logger (a Windows program) writes Windows-1252/Latin-1
 * (`°C` is the single byte 0xB0), MxT's own [CsvExporter] writes UTF-8; a file that is valid
 * UTF-8 is read as UTF-8, anything else as ISO-8859-1.
 */
internal fun File.readLogLines(): List<String> {
    val bytes = readBytes()
    val text = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes)).toString()
    } catch (_: CharacterCodingException) {
        String(bytes, Charsets.ISO_8859_1)
    }
    return text.lines()
}

/**
 * Index of the names row of a logger CSV: the first line starting with `TIME`/`TimeStamp`
 * (ME7-Logger puts an uncommented info block above it; tolerates UTF-8 BOM, surrounding quotes,
 * and `,` or `;` delimiters), else the first line that is not blank or a `;` / `#` comment.
 */
internal fun List<String>.indexOfLogNamesRow(): Int {
    fun stripLead(l: String) = l.removePrefix("\uFEFF").removePrefix("\u00EF\u00BB\u00BF").trim()
    fun isData(l: String): Boolean {
        val s = stripLead(l)
        return s.isNotEmpty() && !s.startsWith(";") && !s.startsWith("#")
    }
    return indexOfFirst { line ->
        if (!isData(line)) return@indexOfFirst false
        val cleaned = stripLead(line)
        val firstField = cleaned.substringBefore(',').substringBefore(';').trim().removeSurrounding("\"").trim()
        firstField.startsWith("TIME", ignoreCase = true) && (',' in cleaned || ';' in cleaned)
    }.takeIf { it >= 0 } ?: indexOfFirst { isData(it) }
}

/**
 * Detects whether a CSV log uses `;` (European Excel/ME7Logger export) or `,` as delimiter.
 * Ignores leading `;` comment lines such as `; MxT Logger Export`.
 */
internal fun detectCsvDelimiter(file: File): Char = runCatching {
    file.bufferedReader(Charsets.ISO_8859_1).useLines { seq ->
        detectCsvDelimiter(seq.take(80).toList())
    }
}.getOrDefault(',')

internal fun detectCsvDelimiter(lines: List<String>): Char {
    for (rawLine in lines) {
        val cleaned = rawLine.removePrefix("\uFEFF").removePrefix("\u00EF\u00BB\u00BF").trim()
        if (cleaned.isEmpty() || cleaned.startsWith(";") || cleaned.startsWith("#")) continue
        val commas = cleaned.count { it == ',' }
        val semis = cleaned.count { it == ';' }
        val firstField = cleaned.substringBefore(',').substringBefore(';').trim().removeSurrounding("\"").trim()
        val looksLikeHeader = firstField.startsWith("TIME", ignoreCase = true) ||
            cleaned.contains("nmot", ignoreCase = true) ||
            cleaned.contains("Time(", ignoreCase = true) ||
            (cleaned.contains("AFR", ignoreCase = true) && cleaned.contains("RPM", ignoreCase = true))
        if (looksLikeHeader && (commas > 0 || semis > 0)) {
            return if (semis > commas) ';' else ','
        }
    }
    for (rawLine in lines) {
        val cleaned = rawLine.removePrefix("\uFEFF").removePrefix("\u00EF\u00BB\u00BF").trim()
        if (cleaned.isEmpty() || cleaned.startsWith(";") || cleaned.startsWith("#")) continue
        val commas = cleaned.count { it == ',' }
        val semis = cleaned.count { it == ';' }
        if (semis >= 2 && semis > commas) return ';'
        if (commas >= 2) return ','
    }
    return ','
}

internal fun parseLogDouble(raw: String, delimiter: Char = ','): Double? {
    val trimmed = raw.trim().removeSurrounding("\"").trim()
    if (trimmed.isEmpty()) return null
    val normalized = if (delimiter == ';' && ',' in trimmed && '.' !in trimmed) {
        trimmed.replace(',', '.')
    } else {
        trimmed
    }
    return normalized.toDoubleOrNull()?.takeIf { it.isFinite() }
}
