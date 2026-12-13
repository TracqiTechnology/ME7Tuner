package domain.model.me7

import agent.MxTAgentEngine
import cli.runCli
import kotlinx.serialization.json.*
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream

class Me7ChecksumTest {

    private val stockBin = File("example/me7/bin/8D0907551M-0002.bin")
    private val nyet5120Bin = File("example/me7/bin/8D0907551M-002_5120-stock_map-nyet.bin")
    private val kfzw16Bin = File("example/me7/bin/8D0907551M-0002 (16Bit KFZW).bin")
    private val stock5120Bin = File("example/me7/bin/8D0907551M-0002 (stock MAP 5120).bin")
    private val brokenRef16Bin = File("example/me7/xdf/8D0907551M-0002 (stock MAP 5120 16Bit KFZW).bin")

    @Test
    fun `OEM stock and known-good ME7 1M binaries verify 68 of 68 checksums with zero drift`() {
        for (bin in listOf(stockBin, nyet5120Bin, kfzw16Bin, stock5120Bin)) {
            assertTrue(bin.isFile, "Missing test fixture: ${bin.path}")
            val report = Me7Checksum.verifyFile(bin)
            assertTrue(report.supported, "${bin.name} must be supported: ${report.unsupportedReason}")
            assertTrue(report.allValid, "${bin.name} should pass all checksums:\n${report.formatSummary()}")
            assertEquals(3, report.crcBlocks.size, "${bin.name} should dynamically discover 3 CRC32 blocks")
            assertNotNull(report.mainChecksum, "${bin.name} should discover Main ROM checksum")
            assertEquals(64, report.multipointBlocks.size, "${bin.name} should discover 64 multipoint blocks")
            assertEquals(68, report.totalBlocks)
            assertEquals(0, report.invalidBlocks)

            // Re-running fix() on an already-valid BIN must be a 0-byte no-op
            val orig = bin.readBytes()
            val fixed = Me7Checksum.fix(orig)
            assertEquals(0, fixed.bytesModified, "${bin.name}: fix() must not change any byte on a valid BIN")
            assertEquals(0, fixed.fixedBlocks)
            assertArrayEquals(orig, fixed.bytes)
        }
    }

    @Test
    fun `wiping all 68 checksum slots and fixing reproduces OEM and me7sum binaries byte-for-byte`() {
        for (bin in listOf(stockBin, nyet5120Bin, kfzw16Bin)) {
            val orig = bin.readBytes()
            val report = Me7Checksum.verify(orig)
            assertTrue(report.allValid)

            val wiped = orig.copyOf()
            val deadbeef = byteArrayOf(0xDE.toByte(), 0xAD.toByte(), 0xBE.toByte(), 0xEF.toByte())
            for (c in report.crcBlocks) {
                System.arraycopy(deadbeef, 0, wiped, c.storedOffset, 4)
            }
            val mainOff = report.mainChecksum!!.storedOffset
            System.arraycopy(deadbeef, 0, wiped, mainOff, 4)
            System.arraycopy(deadbeef, 0, wiped, mainOff + 4, 4)
            for (mp in report.multipointBlocks) {
                System.arraycopy(deadbeef, 0, wiped, mp.tableOffset + 8, 4)
                System.arraycopy(deadbeef, 0, wiped, mp.tableOffset + 12, 4)
            }

            val badReport = Me7Checksum.verify(wiped)
            assertFalse(badReport.allValid)
            assertEquals(68, badReport.invalidBlocks, "All 68 blocks should report invalid after wipe")

            val rebuilt = Me7Checksum.fix(wiped)
            assertTrue(rebuilt.after.allValid)
            assertEquals(68, rebuilt.fixedBlocks)
            assertArrayEquals(orig, rebuilt.bytes, "${bin.name}: rebuilt BIN must match OEM/me7sum byte-for-byte!")
        }
    }

    @Test
    fun `single-byte edits in each calibration region and code space are detected and cleanly fixed`() {
        val stock = stockBin.readBytes()

        // 1. Calibration block 1 (0x10500): breaks CRC1 + MP[0x1FC12]; fixing also updates Main ROM + MP[0x1FDB2]
        val modCal1 = stock.copyOf().also { it[0x10500] = (it[0x10500].toInt() xor 0x5A).toByte() }
        val r1 = Me7Checksum.verify(modCal1)
        assertFalse(r1.allValid)
        assertEquals(1, r1.invalidCrcBlocks.size)
        assertEquals(1, r1.invalidMultipointBlocks.size)
        assertTrue(r1.mainChecksum!!.valid, "Calibration edit alone does not invalidate Main ROM before CRC update")
        val f1 = Me7Checksum.fix(modCal1)
        assertTrue(f1.after.allValid)
        assertTrue(Me7Checksum.verify(f1.bytes).allValid)
        assertNotEquals(
            Me7Checksum.verify(stock).mainChecksum!!.stored,
            f1.after.mainChecksum!!.stored,
            "Updating CRC1 in code space must also update Main ROM checksum!"
        )

        // 2. Calibration blocks 2, 3, 4 (0x14500, 0x19000, 0x1C500) + code space (0x50BF4)
        for (addr in intArrayOf(0x14500, 0x19000, 0x1C500, 0x50BF4)) {
            val mutated = stock.copyOf().also { it[addr] = (it[addr].toInt() xor 0x33).toByte() }
            assertFalse(Me7Checksum.verify(mutated).allValid, "Mutation at 0x${addr.toString(16)} must fail verify")
            val fixed = Me7Checksum.fix(mutated)
            assertTrue(fixed.after.allValid, "Mutation at 0x${addr.toString(16)} must pass after fix")
            assertEquals(mutated[addr], fixed.bytes[addr], "Fix must preserve user calibration/code byte")
        }

        // 3. Un-rechecksummed ref16 binary (known broken CRC1, Main ROM, and 2 MP entries) fixes cleanly to 68/68
        val refReport = Me7Checksum.verifyFile(brokenRef16Bin)
        assertFalse(refReport.allValid, "Un-rechecksummed ref16 fixture should report invalid blocks")
        val refFixed = Me7Checksum.fix(brokenRef16Bin.readBytes())
        assertTrue(refFixed.after.allValid)
        assertEquals(0, refFixed.after.invalidBlocks)
    }

    @Test
    fun `fail-closed safety rejects unsupported sizes, missing tables, and RSA-signed images`() {
        // Wrong size
        val tiny = Me7Checksum.verify(ByteArray(65536))
        assertFalse(tiny.supported)
        assertFalse(tiny.allValid)
        assertThrows(IllegalArgumentException::class.java) { Me7Checksum.fix(ByteArray(65536)) }

        // Blank 1MB image (no multipoint table)
        val blank = Me7Checksum.verify(ByteArray(1_048_576) { 0xFF.toByte() })
        assertFalse(blank.supported)
        assertThrows(IllegalArgumentException::class.java) { Me7Checksum.fix(ByteArray(1_048_576) { 0xFF.toByte() }) }

        // Synthetic RSA signature block at 0x1F800..0x1F87F must trigger fail-closed refusal
        val rsaSim = stockBin.readBytes()
        for (i in 0x1F800 until 0x1F880) rsaSim[i] = ((i * 37) and 0x7F).toByte()
        val rsaReport = Me7Checksum.verify(rsaSim)
        assertFalse(rsaReport.supported, "RSA block must be refused fail-closed")
        assertTrue(rsaReport.unsupportedReason!!.contains("RSA", ignoreCase = true))
        assertThrows(IllegalArgumentException::class.java) { Me7Checksum.fix(rsaSim) }
    }

    @Test
    fun `MCP mxt_checksum and CLI checksum command verify, protect revisions, and fix drafts`(@TempDir tmpDir: File) {
        val revDir = File(tmpDir, "revisions").apply { mkdirs() }
        val immutableRev = File(revDir, "R1.bin").also {
            val b = stockBin.readBytes()
            b[0x14500] = (b[0x14500].toInt() xor 0x11).toByte()
            it.writeBytes(b)
        }
        val fixedOut = File(tmpDir, "R1-fixed.bin")
        val engine = MxTAgentEngine(File(tmpDir, "store"))

        // 1. Verify reports invalid
        val v1 = engine.callTool("mxt_checksum", buildJsonObject {
            put("action", "verify")
            put("bin_path", immutableRev.absolutePath)
        })
        assertEquals(true, v1["ok"]?.jsonPrimitive?.boolean)
        assertEquals(false, v1["all_valid"]?.jsonPrimitive?.boolean)
        assertEquals(2, v1["invalid_blocks"]?.jsonPrimitive?.int)

        // 2. Refuses in-place overwrite of revisions/R1.bin
        val refused = engine.callTool("mxt_checksum", buildJsonObject {
            put("action", "fix")
            put("bin_path", immutableRev.absolutePath)
        })
        assertEquals(false, refused["ok"]?.jsonPrimitive?.boolean)
        assertEquals("immutable_bin", refused["code"]?.jsonPrimitive?.content)

        // 3. Succeeds when writing to explicit output_path
        val fixed = engine.callTool("mxt_checksum", buildJsonObject {
            put("action", "fix")
            put("bin_path", immutableRev.absolutePath)
            put("output_path", fixedOut.absolutePath)
        })
        assertEquals(true, fixed["ok"]?.jsonPrimitive?.boolean)
        assertEquals(true, fixed["all_valid"]?.jsonPrimitive?.boolean)
        assertEquals(68, fixed["total_blocks"]?.jsonPrimitive?.int)
        assertEquals(0, fixed["invalid_blocks"]?.jsonPrimitive?.int)
        assertTrue(Me7Checksum.verifyFile(fixedOut).allValid)

        // 4. CLI `checksum verify --json` works cleanly
        val outBuf = ByteArrayOutputStream()
        val prevOut = System.out
        try {
            System.setOut(PrintStream(outBuf))
            runCli(arrayOf("checksum", "verify", fixedOut.absolutePath, "--json"), engine)
        } finally {
            System.setOut(prevOut)
        }
        val cliJson = Json.parseToJsonElement(outBuf.toString().trim()).jsonObject
        assertEquals(true, cliJson["all_valid"]?.jsonPrimitive?.boolean)
        assertEquals(68, cliJson["total_blocks"]?.jsonPrimitive?.int)
    }
}
