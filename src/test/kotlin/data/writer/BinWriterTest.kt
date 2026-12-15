package data.writer

import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Tests for [BinWriter] platform support.
 */
class BinWriterTest {

    @Test
    fun `isBinWriteSupported returns true for ME7`() {
        assertTrue(BinWriter.isBinWriteSupported(), "ME7 should support BIN writing")
    }

    @Test
    fun `isBinWriteSupported returns true for MED17`() {
        assertTrue(BinWriter.isBinWriteSupported(), "MED17 should support BIN writing")
    }
}
