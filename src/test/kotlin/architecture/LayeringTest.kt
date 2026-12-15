package architecture

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The layering rules in docs/architecture-rules.md, checked against the source text across every
 * production Gradle module (`src/main/kotlin`, `core/src/main/kotlin`, `ecu-<family>/src/main/kotlin`).
 *
 * - L1 `cli` and `agent` are headless: no `ui.*` and no UI toolkit or AWT import.
 * - L2 `data`, `domain`, and `ecu` do not depend on `ui` or on Compose, Skia, Swing, or AWT.
 * - L3 `ui`, `domain`, `ecu`, `cli`, and `agent` never write BIN bytes themselves; BIN bytes change
 *   only inside `BinWriter` (ADR 0004, ADR 0007). Explicit non-BIN / checksum-CLI exemptions are
 *   named in [L3_EXEMPT_FILES].
 */
class LayeringTest {

    private val sourceRoots = listOf(
        File("src/main/kotlin"),
        File("core/src/main/kotlin"),
        File("ecu-me7/src/main/kotlin"),
        File("ecu-med17/src/main/kotlin"),
        File("ecu-med9/src/main/kotlin"),
        File("ecu-motronic/src/main/kotlin"),
    )

    private fun kotlinFiles(layer: String): List<File> {
        val files = sourceRoots.flatMap { root ->
            val dir = File(root, layer)
            if (dir.isDirectory) {
                dir.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
            } else {
                emptyList()
            }
        }
        assertTrue(
            files.isNotEmpty(),
            "no Kotlin files found for layer '$layer' across ${sourceRoots.map { it.path }}: update LayeringTest and docs/architecture-rules.md"
        )
        return files
    }

    private fun check(
        layers: List<String>,
        rule: String,
        exemptFiles: Set<String> = emptySet(),
        finder: (String) -> String?,
    ): List<String> =
        layers.flatMap { layer ->
            kotlinFiles(layer)
                .filterNot { it.path.replace('\\', '/') in exemptFiles }
                .flatMap { file ->
                    file.readLines().mapIndexedNotNull { index, line ->
                        finder(line)?.let { what -> "${file.path}:${index + 1}: $what ($rule)" }
                    }
                }
        }

    private fun assertNoViolations(violations: List<String>) {
        assertTrue(violations.isEmpty(), "Layering violations (docs/architecture-rules.md):\n" + violations.joinToString("\n"))
    }

    @Test
    fun `L1 cli and agent are headless`() {
        assertNoViolations(
            check(listOf("cli", "agent"), "L1: cli and agent are headless") {
                forbiddenImport(it, UI_PACKAGE + TOOLKITS + AWT)
            },
        )
    }

    @Test
    fun `L2 data domain and ecu do not depend on ui or a UI toolkit`() {
        assertNoViolations(
            check(listOf("data", "domain", "ecu"), "L2: data, domain, and ecu are UI-free") {
                forbiddenImport(it, UI_PACKAGE + TOOLKITS + AWT)
            },
        )
    }

    @Test
    fun `L3 ui domain ecu cli and agent write no BIN bytes themselves`() {
        assertNoViolations(
            check(
                layers = listOf("ui", "domain", "ecu", "cli", "agent"),
                rule = "L3: BIN bytes change only inside BinWriter",
                exemptFiles = L3_EXEMPT_FILES,
            ) { byteWriter(it) },
        )
    }

    // The matchers themselves, so a rule cannot go quiet by matching nothing.

    @Test
    fun `matcher flags each forbidden import form and ignores comments and allowed imports`() {
        assertEquals("imports ui.theme.TqTheme", forbiddenImport("import ui.theme.TqTheme", UI_PACKAGE))
        assertEquals("imports androidx.compose.runtime.Composable", forbiddenImport("import androidx.compose.runtime.Composable", TOOLKITS))
        assertEquals("imports org.jetbrains.compose.resources.painterResource", forbiddenImport("  import org.jetbrains.compose.resources.painterResource", TOOLKITS))
        assertEquals("imports javax.swing.JFileChooser", forbiddenImport("import javax.swing.JFileChooser", TOOLKITS))
        assertEquals("imports java.awt.Color", forbiddenImport("import java.awt.Color", AWT))
        assertEquals(null, forbiddenImport("import data.parser.bin.BinParser", UI_PACKAGE + TOOLKITS + AWT))
        assertEquals(null, forbiddenImport("import domain.math.map.Map3d", UI_PACKAGE + TOOLKITS + AWT))
        assertEquals(null, forbiddenImport("// import ui.theme.TqTheme", UI_PACKAGE))
        assertEquals(null, forbiddenImport(" * see ui.screens for the screen", UI_PACKAGE))
    }

    @Test
    fun `matcher flags each byte-level writer and ignores comments and text writers`() {
        assertEquals("uses RandomAccessFile", byteWriter("val f = RandomAccessFile(bin, \"rw\")"))
        assertEquals("uses FileOutputStream", byteWriter("FileOutputStream(bin).use { it.write(bytes) }"))
        assertEquals("uses FileChannel", byteWriter("FileChannel.open(path, StandardOpenOption.WRITE)"))
        assertEquals("uses ATOMIC_MOVE", byteWriter("Files.move(a, b, StandardCopyOption.ATOMIC_MOVE)"))
        assertEquals("uses Files.write(", byteWriter("Files.write(path, bytes)"))
        assertEquals("uses .writeBytes(", byteWriter("bin.writeBytes(bytes)"))
        assertEquals("uses .outputStream()", byteWriter("bin.outputStream().use { }"))
        assertEquals(null, byteWriter("outFile.writeText(xml)"))
        assertEquals(null, byteWriter("BinWriter.writeBatch(bin, writes)"))
        assertEquals(null, byteWriter("// Files.write(path, bytes) is BinWriter's job"))
    }

    private companion object {
        val UI_PACKAGE = listOf("ui.")
        val TOOLKITS = listOf("androidx.", "org.jetbrains.compose.", "org.jetbrains.skia.", "javax.swing.")
        val AWT = listOf("java.awt.")

        val BYTE_WRITERS = listOf("RandomAccessFile", "FileOutputStream", "FileChannel", "ATOMIC_MOVE", "Files.write(", ".writeBytes(", ".outputStream()")

        /**
         * Narrow, explicitly documented L3 exemptions:
         * - `InteractiveLogChart.kt`: exports a rendered Skia PNG screenshot (`outputFile.writeBytes(...)`), never a BIN.
         * - `Me7Checksum.kt`: standalone ME7 checksum-repair utility (`fixFile`) using temp-file + atomic move; calibration
         *   writes go exclusively through `BinWriter.writeBatch` (which invokes `Me7Checksum` in memory during staging).
         */
        val L3_EXEMPT_FILES = setOf(
            "src/main/kotlin/ui/components/InteractiveLogChart.kt",
            "core/src/main/kotlin/domain/model/me7/Me7Checksum.kt",
        )

        fun forbiddenImport(line: String, prefixes: List<String>): String? {
            val trimmed = line.trim()
            if (!trimmed.startsWith("import ")) return null
            val imported = trimmed.removePrefix("import ").trim()
            return prefixes.firstOrNull { imported.startsWith(it) }?.let { "imports $imported" }
        }

        fun byteWriter(line: String): String? {
            val trimmed = line.trim()
            if (trimmed.startsWith("//") || trimmed.startsWith("*") || trimmed.startsWith("/*")) return null
            return BYTE_WRITERS.firstOrNull { trimmed.contains(it) }?.let { "uses $it" }
        }
    }
}
