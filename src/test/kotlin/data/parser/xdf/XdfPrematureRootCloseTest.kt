package data.parser.xdf

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.ByteArrayInputStream
import kotlin.test.assertEquals

/**
 * Verifies [XdfParser] handles real-world TunerPro / Dyno Spectrum XDF files that contain
 * a premature `</XDFFORMAT>` tag in the middle of the file before appended tables/constants
 * and a second closing `</XDFFORMAT>` at EOF (e.g. official MED17 DTC XDFs), while still
 * refusing genuinely corrupt XML.
 */
class XdfPrematureRootCloseTest {

    @Test
    fun `parses tables and constants on both sides of a premature XDFFORMAT close tag`() {
        val xdf = """
            <XDFFORMAT version="1.60">
              <XDFHEADER>
                <deftitle>Premature Close Test</deftitle>
                <BASEOFFSET offset="0" subtract="0" />
              </XDFHEADER>
              <XDFTABLE uniqueid="0x1">
                <title>Before Close</title>
                <XDFAXIS id="x"><indexcount>1</indexcount></XDFAXIS>
                <XDFAXIS id="y"><indexcount>1</indexcount></XDFAXIS>
                <XDFAXIS id="z">
                  <EMBEDDEDDATA mmedaddress="0x100" mmedelementsizebits="16" mmedrowcount="1" mmedcolcount="1" />
                  <MATH equation="X"><VAR id="X" /></MATH>
                </XDFAXIS>
              </XDFTABLE>
            </XDFFORMAT>  <XDFCONSTANT uniqueid="0x2">
                <title>After Premature Close</title>
                <EMBEDDEDDATA mmedaddress="0x200" mmedelementsizebits="16" />
                <MATH equation="X"><VAR id="X" /></MATH>
              </XDFCONSTANT>
            </XDFFORMAT>
        """.trimIndent()

        val (header, tables) = XdfParser.parseToList(ByteArrayInputStream(xdf.toByteArray(Charsets.ISO_8859_1)))
        assertEquals("Premature Close Test", header.deftitle)
        assertEquals(listOf("After Premature Close", "Before Close"), tables.map { it.tableName }.sorted())
    }

    @Test
    fun `still refuses genuinely truncated or garbage-suffixed XDF with a single root close`() {
        val corrupt = """
            <XDFFORMAT version="1.60">
              <XDFHEADER><deftitle>Corrupt</deftitle></XDFHEADER>
            </XDFFORMAT>
            <STRAY_UNCLOSED>
        """.trimIndent()

        assertThrows<Exception> {
            XdfParser.parseToList(ByteArrayInputStream(corrupt.toByteArray(Charsets.UTF_8)))
        }
    }
}
