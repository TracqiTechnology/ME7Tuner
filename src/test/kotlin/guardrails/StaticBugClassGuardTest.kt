package guardrails

import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertTrue

/**
 * Build-time static guardrails that prevent previously fixed high-impact bug classes
 * from being re-introduced into `src/main/kotlin/`.
 *
 * Runs automatically as part of `./gradlew test` and `./gradlew releaseCheck`.
 */
class StaticBugClassGuardTest {

    private val mainKotlinRoot = File("src/main/kotlin")
    private val coreKotlinRoot = File("core/src/main/kotlin")
    private val allMainKotlinRoots = listOf(
        mainKotlinRoot,
        coreKotlinRoot,
        File("ecu-me7/src/main/kotlin"),
        File("ecu-med17/src/main/kotlin"),
        File("ecu-med9/src/main/kotlin"),
        File("ecu-motronic/src/main/kotlin")
    )

    private fun mainKotlinFiles(): List<File> =
        allMainKotlinRoots
            .filter { it.isDirectory }
            .flatMap { root -> root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList() }
            .sortedBy { it.path }

    /** Strips line comments (`// ...`) and block comments (`/* ... */`) while preserving line numbers. */
    private fun stripCommentsPreservingLines(source: String): String {
        val out = StringBuilder(source.length)
        var i = 0
        var inString = false
        var inRawString = false
        var inChar = false
        while (i < source.length) {
            val c = source[i]
            val next = if (i + 1 < source.length) source[i + 1] else '\u0000'
            if (inRawString) {
                if (c == '"' && i + 2 < source.length && source[i + 1] == '"' && source[i + 2] == '"') {
                    out.append("\"\"\"")
                    i += 3
                    inRawString = false
                } else {
                    out.append(c)
                    i++
                }
            } else if (inString) {
                out.append(c)
                if (c == '\\' && i + 1 < source.length) {
                    out.append(source[i + 1])
                    i += 2
                } else {
                    if (c == '"') inString = false
                    i++
                }
            } else if (inChar) {
                out.append(c)
                if (c == '\\' && i + 1 < source.length) {
                    out.append(source[i + 1])
                    i += 2
                } else {
                    if (c == '\'') inChar = false
                    i++
                }
            } else if (c == '"' && i + 2 < source.length && source[i + 1] == '"' && source[i + 2] == '"') {
                out.append("\"\"\"")
                i += 3
                inRawString = true
            } else if (c == '"') {
                out.append(c)
                inString = true
                i++
            } else if (c == '\'') {
                out.append(c)
                inChar = true
                i++
            } else if (c == '/' && next == '/') {
                while (i < source.length && source[i] != '\n') i++
            } else if (c == '/' && next == '*') {
                i += 2
                while (i + 1 < source.length && !(source[i] == '*' && source[i + 1] == '/')) {
                    if (source[i] == '\n') out.append('\n')
                    i++
                }
                i = minOf(i + 2, source.length)
            } else {
                out.append(c)
                i++
            }
        }
        return out.toString()
    }

    /** Extract balanced parenthesized argument text starting at `openParenIndex` (`(`). */
    private fun extractParenArgs(text: String, openParenIndex: Int): String {
        var depth = 0
        var inString = false
        var i = openParenIndex
        while (i < text.length) {
            val c = text[i]
            if (inString) {
                if (c == '\\') {
                    i += 2
                    continue
                }
                if (c == '"') inString = false
            } else {
                when (c) {
                    '"' -> inString = true
                    '(' -> depth++
                    ')' -> {
                        depth--
                        if (depth == 0) return text.substring(openParenIndex + 1, i)
                    }
                }
            }
            i++
        }
        return text.substring(openParenIndex + 1)
    }

    private fun lineOf(text: String, offset: Int): Int =
        text.substring(0, offset).count { it == '\n' } + 1

    @Test
    fun `no unlocalized String_format, str_format, DecimalFormat, SimpleDateFormat, or DateTimeFormatter in src main`() {
        val violations = mutableListOf<String>()

        val stringFormatRegex = Regex("""\bString\.format\s*\(""")
        val literalFormatRegex = Regex(""""[^"]*%[0-9.\-+]*[dfegxsoDFEGXSO][^"]*"\s*\.format\s*\(""")
        val decimalFormatRegex = Regex("""\bDecimalFormat\s*\(""")
        val simpleDateFormatRegex = Regex("""\bSimpleDateFormat\s*\(""")
        val dateTimePatternRegex = Regex("""\bDateTimeFormatter\.ofPattern\s*\(""")
        val localeArgRegex = Regex("""\bLocale\.(ROOT|US|ENGLISH)\b""")

        for (file in mainKotlinFiles()) {
            val clean = stripCommentsPreservingLines(file.readText())

            for (m in stringFormatRegex.findAll(clean)) {
                val args = extractParenArgs(clean, m.range.last)
                if (!localeArgRegex.containsMatchIn(args)) {
                    violations += "${file.path}:${lineOf(clean, m.range.first)} — String.format(...) missing Locale.ROOT/US/ENGLISH"
                }
            }

            for (m in literalFormatRegex.findAll(clean)) {
                val args = extractParenArgs(clean, m.range.last)
                if (!localeArgRegex.containsMatchIn(args)) {
                    violations += "${file.path}:${lineOf(clean, m.range.first)} — \"...\".format(...) missing Locale.ROOT/US/ENGLISH"
                }
            }

            for (m in decimalFormatRegex.findAll(clean)) {
                val args = extractParenArgs(clean, m.range.last)
                if (!args.contains("DecimalFormatSymbols")) {
                    violations += "${file.path}:${lineOf(clean, m.range.first)} — DecimalFormat(...) missing DecimalFormatSymbols(Locale.ROOT)"
                }
            }

            for (m in simpleDateFormatRegex.findAll(clean)) {
                val args = extractParenArgs(clean, m.range.last)
                if (!localeArgRegex.containsMatchIn(args)) {
                    violations += "${file.path}:${lineOf(clean, m.range.first)} — SimpleDateFormat(...) missing Locale.ROOT/US/ENGLISH"
                }
            }

            for (m in dateTimePatternRegex.findAll(clean)) {
                val args = extractParenArgs(clean, m.range.last)
                if (!localeArgRegex.containsMatchIn(args)) {
                    violations += "${file.path}:${lineOf(clean, m.range.first)} — DateTimeFormatter.ofPattern(...) missing Locale.ROOT/US/ENGLISH"
                }
            }
        }

        assertTrue(
            violations.isEmpty(),
            "Found ${violations.size} locale-sensitive formatting call(s) in src/main/kotlin (breaks European sv_SE/de_DE decimal-comma locales):\n" +
                violations.joinToString("\n")
        )
    }

    @Test
    fun `every UI file reading profiles or profileVersion observes reactive state`() {
        val uiRoot = File(mainKotlinRoot, "ui")
        val violations = mutableListOf<String>()
        val staticProfileLookupRegex = Regex("""\bProfileCatalog\.(loadBundledProfiles|profileFor)\s*\(""")
        val reactiveProfileVersionRegex = Regex("""profileVersion\s*\.\s*(collect|collectAsState)\b|combine\s*\([^)]*profileVersion""")

        for (file in uiRoot.walkTopDown().filter { it.isFile && it.extension == "kt" }.sortedBy { it.path }) {
            val clean = stripCommentsPreservingLines(file.readText())
            for (m in staticProfileLookupRegex.findAll(clean)) {
                violations += "${file.path}:${lineOf(clean, m.range.first)} calls static ProfileCatalog lookup directly instead of observing reactive repository flows"
            }
            if (clean.contains("profileVersion.value") && !reactiveProfileVersionRegex.containsMatchIn(clean)) {
                violations += "${file.path} reads profileVersion.value without observing profileVersion reactively"
            }
        }

        assertTrue(
            violations.isEmpty(),
            "UI files must read profiles and profileVersion reactively so profile switches refresh state:\n" +
                violations.joinToString("\n")
        )
    }

    @Test
    fun `no raw substring replace of varId in src main`() {
        val rawReplaceRegex = Regex("""\.replace\s*\(\s*[A-Za-z0-9_.]*varId\s*,""")
        val violations = mutableListOf<String>()

        for (file in mainKotlinFiles()) {
            val clean = stripCommentsPreservingLines(file.readText())
            for (m in rawReplaceRegex.findAll(clean)) {
                violations += "${file.path}:${lineOf(clean, m.range.first)} — raw .replace(varId, ...) corrupts scientific notation (1.5e-4) and Math.exp(x); use whole-identifier regex"
            }
        }

        assertTrue(
            violations.isEmpty(),
            "Found raw substring varId replacement(s) in src/main/kotlin:\n" + violations.joinToString("\n")
        )
    }

    @Test
    fun `native loggers guard samplesPerSecond against divide-by-zero`() {
        val loggerRoot = File(coreKotlinRoot, "data/logger")
        assertTrue(loggerRoot.isDirectory, "Expected ${loggerRoot.path} directory")
        val violations = mutableListOf<String>()

        for (file in loggerRoot.walkTopDown().filter { it.isFile && it.extension == "kt" }.sortedBy { it.path }) {
            val clean = stripCommentsPreservingLines(file.readText())
            if (clean.contains("1000L / samplesPerSecond") && !clean.contains("coerceAtLeast(1)")) {
                violations += "${file.path} divides by samplesPerSecond without coerceAtLeast(1)"
            }
        }

        assertTrue(
            violations.isEmpty(),
            "Native loggers must guard samplesPerSecond with coerceAtLeast(1):\n" + violations.joinToString("\n")
        )
    }

    @Test
    fun `app and CLI entrypoints pin JVM default locale for deterministic number formatting`() {
        val entrypoints = listOf(
            File(mainKotlinRoot, "Main.kt"),
            File(mainKotlinRoot, "cli/MxTCli.kt")
        )
        for (file in entrypoints) {
            assertTrue(file.isFile, "Expected entrypoint ${file.path}")
            val text = stripCommentsPreservingLines(file.readText())
            val localeSetRegex = Regex("""(?:java\.util\.)?Locale\.setDefault\s*\(\s*(?:java\.util\.)?Locale\.(ENGLISH|ROOT|US)\s*\)""")
            assertTrue(
                localeSetRegex.containsMatchIn(text),
                "${file.path} must call Locale.setDefault(Locale.ENGLISH) or Locale.ROOT at startup"
            )
        }
    }

    @Test
    fun `no OutlinedTextField or ParameterField caps vertical height below Material 3 minimum`() {
        val uiRoot = File(mainKotlinRoot, "ui")
        val callRegex = Regex("""\b(OutlinedTextField|ParameterField)\s*\(""")
        val heightRegex = Regex("""\.height\(\s*(\d+(?:\.\d+)?)\.dp\s*\)""")
        val violations = mutableListOf<String>()

        for (file in uiRoot.walkTopDown().filter { it.isFile && it.extension == "kt" }.sortedBy { it.path }) {
            val clean = stripCommentsPreservingLines(file.readText())
            for (m in callRegex.findAll(clean)) {
                val openIdx = clean.indexOf('(', m.range.first)
                val args = extractParenArgs(clean, openIdx)
                for (hm in heightRegex.findAll(args)) {
                    val dp = hm.groupValues[1].toDoubleOrNull() ?: continue
                    if (dp < 64.0) {
                        violations += "${file.path}:${lineOf(clean, m.range.first)} — ${m.groupValues[1]} forces .height(${hm.groupValues[1]}.dp) which clips text vertically; remove fixed height"
                    }
                }
            }
        }

        assertTrue(
            violations.isEmpty(),
            "Found fixed-height OutlinedTextField/ParameterField call(s) that clip text:\n" + violations.joinToString("\n")
        )
    }
}
