package ui.components

import domain.math.map.Map3d
import domain.model.kfzw.Kfzw
import ui.screens.axisrescaler.MapClipboardParser
import ui.screens.kfzw.kfzwUpwardExtrapolationWarning
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DecimalInputAndKfzwSafetyTest {

    // ── parseDecimalOrNull ───────────────────────────────────────────────

    @Test
    fun `parseDecimalOrNull accepts standard dot and European comma decimals`() {
        assertEquals(14.7, "14.7".parseDecimalOrNull())
        assertEquals(14.7, "14,7".parseDecimalOrNull())
        assertEquals(0.785, "0,785".parseDecimalOrNull())
        assertEquals(-13.5, "-13,5".parseDecimalOrNull())
        assertEquals(0.75, ",75".parseDecimalOrNull())
        assertEquals(150.0, "1,5e2".parseDecimalOrNull())
        assertEquals(5.25, " \u00A05,25\u202F ".parseDecimalOrNull())
    }

    @Test
    fun `parseDecimalOrNull rejects ambiguous or non-finite inputs`() {
        assertNull("".parseDecimalOrNull())
        assertNull("   ".parseDecimalOrNull())
        assertNull("1,2,3".parseDecimalOrNull())
        assertNull("1.2.3".parseDecimalOrNull())
        assertNull("1.234,5".parseDecimalOrNull())
        assertNull("1,234.5".parseDecimalOrNull())
        assertNull("NaN".parseDecimalOrNull())
        assertNull("Infinity".parseDecimalOrNull())
        assertNull("-Infinity".parseDecimalOrNull())
        assertNull("abc".parseDecimalOrNull())
    }

    // ── MapClipboardParser European comma-decimal TSV ────────────────────

    @Test
    fun `MapClipboardParser parses Swedish and European comma-decimal TSV maps`() {
        val swedishTsv = """
            	10,5	100,25	200,5
            1000,0	12,75	8,25	-2,25
            6000,0	18,00	11,25	-5,25
        """.trimIndent()

        val parsed = MapClipboardParser.parseTsvOrThrow(swedishTsv)
        assertEquals(listOf(10.5, 100.25, 200.5), parsed.xAxis.toList())
        assertEquals(listOf(1000.0, 6000.0), parsed.yAxis.toList())
        assertEquals(12.75, parsed.zAxis[0][0], 1e-9)
        assertEquals(-2.25, parsed.zAxis[0][2], 1e-9)
        assertEquals(-5.25, parsed.zAxis[1][2], 1e-9)
    }

    @Test
    fun `MapClipboardParser handles comma-decimal TSV without top-left header label`() {
        val noCornerHeader = """
            50,5	150,5
            2000,0	9,75	4,50
            5000,0	14,25	6,75
        """.trimIndent()

        val parsed = MapClipboardParser.parseTsvOrThrow(noCornerHeader)
        assertEquals(listOf(50.5, 150.5), parsed.xAxis.toList())
        assertEquals(listOf(2000.0, 5000.0), parsed.yAxis.toList())
        assertEquals(4.50, parsed.zAxis[0][1], 1e-9)
        assertEquals(6.75, parsed.zAxis[1][1], 1e-9)
    }

    @Test
    fun `MapClipboardParser still rejects malformed mixed comma-dot numbers`() {
        val bad = "\t10,5\t1,2.3\n1000\t1,0\t2,0"
        assertFailsWith<IllegalArgumentException> {
            MapClipboardParser.parseTsvOrThrow(bad)
        }
    }

    // ── kfzwUpwardExtrapolationWarning ───────────────────────────────────

    @Test
    fun `kfzwUpwardExtrapolationWarning returns null for normal high-load retard slopes`() {
        val source = Map3d(
            xAxis = arrayOf(100.0, 168.0, 191.23),
            yAxis = arrayOf(3000.0, 6520.0),
            zAxis = arrayOf(
                arrayOf(12.0, 6.0, 4.5),
                arrayOf(15.0, 9.0, 8.25)
            )
        )
        val stretchedX = arrayOf(100.0, 168.0, 390.0)
        val output = Map3d(stretchedX, source.yAxis, Kfzw.generateKfzw(source.xAxis, source.zAxis, stretchedX))

        assertNull(kfzwUpwardExtrapolationWarning(source, output), "Safe negative slope must not warn")
    }

    @Test
    fun `kfzwUpwardExtrapolationWarning flags runaway positive ignition extrapolation`() {
        val source = Map3d(
            xAxis = arrayOf(100.0, 168.0, 191.23),
            yAxis = arrayOf(3000.0, 6520.0),
            zAxis = arrayOf(
                arrayOf(12.0, 6.0, 4.5),     // safe negative slope
                arrayOf(15.0, 2.25, 11.25)   // positive slope -> projects +88 deg at 390% load!
            )
        )
        val stretchedX = arrayOf(100.0, 168.0, 390.0)
        val output = Map3d(stretchedX, source.yAxis, Kfzw.generateKfzw(source.xAxis, source.zAxis, stretchedX))

        val warning = kfzwUpwardExtrapolationWarning(source, output)
        assertNotNull(warning, "Runaway positive slope at 390% load must trigger safety warning")
        assertTrue("1 extrapolated high-load cell" in warning, "Expected cell count in: $warning")
        assertTrue("+88." in warning, "Expected extreme advance value in: $warning")
        assertTrue("verify KFZW (Calculated)" in warning, "Expected tuner guidance in: $warning")
    }
}
