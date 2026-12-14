package data.parser

import data.parser.bin.EquationEvaluator
import data.parser.xdf.XdfParser
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.File

class ParserSecurityTddTest {

    // ── 5. XdfParser XXE hardening across all SAXBuilder paths ──

    private fun buildXxeXdf(secretUri: String, extraBody: String = ""): String =
        """
        <?xml version="1.0" encoding="UTF-8"?>
        <!DOCTYPE XDFFORMAT [
          <!ENTITY xxe SYSTEM "$secretUri">
        ]>
        <XDFFORMAT version="1.60">
          <XDFHEADER>
            <deftitle>Test</deftitle>
          </XDFHEADER>
          <XDFTABLE uniqueid="0x1">
            <title>&xxe;</title>
            <XDFAXIS id="z">
              <EMBEDDEDDATA mmedaddress="0x100" mmedelementsizebits="8" mmedrowcount="1" mmedcolcount="1"/>
              <MATH equation="X"><VAR id="X"/></MATH>
            </XDFAXIS>
          </XDFTABLE>
          $extraBody
        </XDFFORMAT>
        """.trimIndent()

    @Test
    fun `XdfParser rejects XXE DOCTYPE external entity on UTF-8, ISO-8859-1 fallback, and premature-close repair paths`() {
        val secretFile = File.createTempFile("mxt_xxe_secret_", ".txt").apply {
            writeText("MXT_XXE_SECRET_SENTINEL_94827")
            deleteOnExit()
        }
        val secretUri = secretFile.toURI().toString()

        // Path A: standard UTF-8 SAXBuilder
        val utf8Payload = buildXxeXdf(secretUri).toByteArray(Charsets.UTF_8)
        assertThrows(Exception::class.java, {
            val (_, tables) = XdfParser.parseToList(ByteArrayInputStream(utf8Payload))
            assertTrue(
                tables.none { it.tableName.contains("MXT_XXE_SECRET_SENTINEL_94827") },
                "XXE leaked secret file contents via UTF-8 path!"
            )
        }, "XdfParser must reject DOCTYPE / XXE payloads on standard UTF-8 path")

        // Path B: ISO-8859-1 fallback (contains raw non-UTF-8 Latin-1 byte 0xB0 degree sign)
        val isoBytes = buildXxeXdf(secretUri, extraBody = "<!-- \u00B0C -->").toByteArray(Charsets.ISO_8859_1)
        assertThrows(Exception::class.java, {
            val (_, tables) = XdfParser.parseToList(ByteArrayInputStream(isoBytes))
            assertTrue(
                tables.none { it.tableName.contains("MXT_XXE_SECRET_SENTINEL_94827") },
                "XXE leaked secret file contents via ISO-8859-1 fallback path!"
            )
        }, "XdfParser must reject DOCTYPE / XXE payloads on ISO-8859-1 fallback path")

        // Path C: premature </XDFFORMAT> repair path
        val prematureCloseBytes = buildXxeXdf(
            secretUri,
            extraBody = "</XDFFORMAT><XDFCONSTANT uniqueid=\"0x2\"><title>After</title><EMBEDDEDDATA mmedaddress=\"0x101\" mmedelementsizebits=\"8\"/><MATH equation=\"X\"><VAR id=\"X\"/></MATH></XDFCONSTANT>"
        ).toByteArray(Charsets.ISO_8859_1)
        assertThrows(Exception::class.java, {
            val (_, tables) = XdfParser.parseToList(ByteArrayInputStream(prematureCloseBytes))
            assertTrue(
                tables.none { it.tableName.contains("MXT_XXE_SECRET_SENTINEL_94827") },
                "XXE leaked secret file contents via premature-close repair path!"
            )
        }, "XdfParser must reject DOCTYPE / XXE payloads on premature-close repair path")
    }

    // ── 6. EquationEvaluator: varId injection, Java host-access sandbox, and JS statement-limit DoS guard ──

    @Test
    fun `EquationEvaluator rejects malformed or injected varId`() {
        assertThrows(IllegalArgumentException::class.java) {
            EquationEvaluator.compileWithGraalJs("X + 1", "X) { return 999; } function __injected(X")
        }
        assertThrows(IllegalArgumentException::class.java) {
            EquationEvaluator.evaluate(10.0, "X * 2", "1bad")
        }
        assertThrows(IllegalArgumentException::class.java) {
            EquationEvaluator.compile("X * 2", "X; alert(1)")
        }
    }

    @Test
    fun `EquationEvaluator enforces GraalJS statement limit on runaway loops and recovers cleanly`() {
        // 500,000-iteration loop (~1.5M JS statements) runs in <100ms when unguarded (returning 124999750000.0),
        // proving the statement limit is absent without hanging the test JVM; when guarded by ResourceLimits,
        // it must abort immediately with IllegalArgumentException.
        val runawayLoop = "(() => { let s = 0; for (let i = 0; i < 500000; i++) s += i; return s; })()"
        assertThrows(IllegalArgumentException::class.java, {
            EquationEvaluator.evaluate(1.0, runawayLoop, "X")
        }, "Runaway loop equation must be aborted by GraalJS ResourceLimits statement limit")

        // After aborting a runaway equation, legitimate GraalJS equations must continue working cleanly
        assertEquals(3.0, EquationEvaluator.evaluate(9.0, "Math.sqrt(X)", "X"), 1e-12)
        assertEquals(24.0, EquationEvaluator.evaluate(12.0, "X > 10 ? X * 2 : X + 1", "X"), 1e-12)
        // Host Java access must remain strictly disabled in the Polyglot sandbox
        assertThrows(Exception::class.java) {
            EquationEvaluator.evaluate(1.0, "Java.type('java.lang.System').currentTimeMillis()", "X")
        }
        assertThrows(Exception::class.java) {
            EquationEvaluator.evaluate(1.0, "Packages.java.lang.System.currentTimeMillis()", "X")
        }
    }
}
