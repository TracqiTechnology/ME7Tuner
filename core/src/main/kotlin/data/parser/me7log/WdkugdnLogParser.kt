package data.parser.me7log

import data.contract.Me7LogFileContract
import org.apache.commons.csv.CSVFormat
import org.apache.commons.csv.CSVRecord
import java.io.File
import java.io.FileInputStream
import java.io.InputStreamReader

/**
 * Reads the columns the WDKUGDN calculation takes from the logs of its tool: nmot, wdkba and the intake cam angle (°KW).
 * Every column is found through Setup → Log Headers ([data.contract.LogHeaderConfig]), none by a fixed name, as
 * [Me7LogParser] does. The cam angle is [Me7LogFileContract.Header.INTAKE_CAM_ANGLE_HEADER]
 * (default wnwsrm_w, the variable the ECU addresses KFURL and KFPRG by); a user who logs wnwi_w names it there.
 *
 * A file that lacks the configured intake cam column is excluded (listed in [Parsed.excluded]) so standard logs without
 * cam logging do not block WDKUGDN; files that do carry the cam column are included. A file that carries the cam column
 * yet lacks nmot or wdkba is listed in [Parsed.lacking] and refused via [Parsed.refusal]. The header row is found by
 * scanning, since an ME7Logger file starts with a preamble.
 */
object WdkugdnLogParser {
    class Sample(val rpm: Double, val throttle: Double, val cam: Double)

    /** The usable rows of one file. */
    class Log(val name: String, val samples: List<Sample>)

    class Parsed(
        /** The files that carry every column, in order. */
        val logs: List<Log>,
        /** File name to the headers it lacks, for every file read that lacks one. */
        val lacking: Map<String, List<Me7LogFileContract.Header>>,
        /** Files that failed I/O or CSV parsing (distinct from healthy logs lacking wnwsrm_w). */
        val parseErrors: Map<String, String> = emptyMap(),
        private val headers: Map<Me7LogFileContract.Header, String> = Me7LogFileContract.DEFAULT_HEADERS,
    ) {
        /** Files excluded because they do not contain the configured intake cam column. */
        val excluded: List<String>
            get() = lacking.entries
                .filter { (_, missing) -> Me7LogFileContract.Header.INTAKE_CAM_ANGLE_HEADER in missing }
                .map { it.key }

        /**
         * Why a cam-bearing log cannot be used (parse error, or carries the cam column yet lacks nmot/wdkba),
         * or null when no log is broken. Logs that simply lack the cam column are excluded rather than refused.
         */
        val refusal: String?
            get() {
                val errMsg = if (parseErrors.isNotEmpty()) {
                    parseErrors.entries.take(3).joinToString(" ") { (f, e) -> "$f could not be read ($e)." }
                } else null
                val colMsg = refusalReason(
                    lacking.filterValues { Me7LogFileContract.Header.INTAKE_CAM_ANGLE_HEADER !in it },
                    headers,
                )
                return listOfNotNull(errMsg, colMsg).joinToString(" ").ifEmpty { null }
            }

        /** Informational note naming excluded non-cam log(s), or null when none were excluded. */
        fun excludedNote(
            camColumn: String = headers[Me7LogFileContract.Header.INTAKE_CAM_ANGLE_HEADER]
                ?: Me7LogFileContract.Header.INTAKE_CAM_ANGLE_HEADER.defaultHeader,
        ): String? {
            val skipped = excluded
            if (skipped.isEmpty()) return null
            val names = if (skipped.size <= 3) skipped.joinToString(", ")
            else "${skipped.take(3).joinToString(", ")} and ${skipped.size - 3} more"
            val noun = if (skipped.size == 1) "log" else "logs"
            return "Excluded $noun without $camColumn: $names. Name another cam column in Setup → Log Headers if you log one."
        }
    }

    private val required = listOf(
        Me7LogFileContract.Header.RPM_COLUMN_HEADER,
        Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER,
        Me7LogFileContract.Header.INTAKE_CAM_ANGLE_HEADER,
    )

    fun parse(
        files: List<File>,
        headers: Map<Me7LogFileContract.Header, String> = Me7LogFileContract.DEFAULT_HEADERS,
    ): Parsed {
        val logs = ArrayList<Log>()
        val lacking = linkedMapOf<String, List<Me7LogFileContract.Header>>()
        val parseErrors = linkedMapOf<String, String>()
        for (file in files) {
            val outcome = runCatching { read(file, headers) }
            if (outcome.isFailure) {
                parseErrors[file.name] = outcome.exceptionOrNull()?.message ?: "unreadable CSV"
            } else {
                val (samples, missing) = outcome.getOrThrow()
                if (missing.isNotEmpty()) {
                    lacking[file.name] = missing
                } else {
                    logs.add(Log(file.name, samples))
                }
            }
        }
        return Parsed(logs, lacking, parseErrors, headers)
    }

    fun refusalReason(
        lacking: Map<String, List<Me7LogFileContract.Header>>,
        headers: Map<Me7LogFileContract.Header, String> = Me7LogFileContract.DEFAULT_HEADERS,
    ): String? {
        if (lacking.isEmpty()) return null
        val detail = lacking.entries.take(3).joinToString(" ") { (file, missing) ->
            "$file lacks ${missing.joinToString { "${headers[it] ?: it.defaultHeader} (${it.title})" }}."
        } + if (lacking.size > 3) " ${lacking.size - 3} more files lack columns." else ""
        return "$detail The cam angle is read from the logs of this tool: name the columns in Setup → Log Headers, or remove the file."
    }

    /** The samples of [file] and the required headers its header row lacks. */
    private fun read(
        file: File,
        headers: Map<Me7LogFileContract.Header, String>,
    ): Pair<List<Sample>, List<Me7LogFileContract.Header>> {
        val rawText = file.readText(Charsets.ISO_8859_1).removePrefix("\uFEFF")
        val delimiter = detectDelimiter(rawText)
        val format = CSVFormat.RFC4180.withDelimiter(delimiter)
        java.io.StringReader(rawText).use { reader ->
            val names = required.map { headers[it] ?: it.defaultHeader }
            val iterator = format.parse(reader).iterator()
            val seen = BooleanArray(required.size)
            var at: IntArray? = null
            while (iterator.hasNext() && at == null) {
                val record = iterator.next()
                val found = IntArray(required.size) { -1 }
                for (i in 0 until record.size()) {
                    val cell = record.get(i).removePrefix("\uFEFF").trim()
                    val k = names.indexOfFirst { it.equals(cell, ignoreCase = true) }
                    if (k >= 0 && found[k] < 0) found[k] = i
                }
                found.forEachIndexed { k, i -> if (i >= 0) seen[k] = true }
                // Require at least 2 columns in the row so single-column preamble text containing "nmot" never matches
                if (found[0] >= 0 && record.size() >= 2) at = found
            }
            val header = at
            if (header == null || header.any { it < 0 }) {
                val missing = if (header == null) required.filterIndexed { k, _ -> !seen[k] } else required.filterIndexed { k, _ -> header[k] < 0 }
                return emptyList<Sample>() to missing.ifEmpty { required }
            }
            val samples = ArrayList<Sample>()
            while (iterator.hasNext()) {
                val record = iterator.next()
                val rpm = number(record, header[0], delimiter == ';') ?: continue
                val throttle = number(record, header[1], delimiter == ';') ?: continue
                val cam = number(record, header[2], delimiter == ';') ?: continue
                samples.add(Sample(rpm, throttle, cam))
            }
            return samples to emptyList()
        }
    }

    private fun detectDelimiter(text: String): Char {
        for (line in text.lineSequence().take(25)) {
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
            val semis = trimmed.count { it == ';' }
            val commas = trimmed.count { it == ',' }
            if (semis > commas && semis >= 2) return ';'
            if (commas >= 2) return ','
        }
        return ','
    }

    private fun number(record: CSVRecord, at: Int, commaDecimal: Boolean): Double? {
        if (at >= record.size()) return null
        val raw = record.get(at).trim()
        val normalized = if (commaDecimal) raw.replace(',', '.') else raw
        return normalized.toDoubleOrNull()?.takeIf { it.isFinite() }
    }
}
