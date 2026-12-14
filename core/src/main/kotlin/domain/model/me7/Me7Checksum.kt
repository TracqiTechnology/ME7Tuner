package domain.model.me7

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import java.util.zip.CRC32

/**
 * Native Bosch Motronic ME7.1 / ME7.5 flash checksum verifier and corrector (512 KB and 1 MB ROMs).
 *
 * Dynamically discovers all three Bosch ME7 checksum layers directly from the binary without
 * hardcoded calibration offsets:
 * 1. **Calibration IEEE 802.3 CRC32 blocks** — discovered by matching the C167 CRC state-machine
 *    range setup (`start`/`end` in `0x10000..0x1FFFF`) paired with its stored CRC32 check address.
 * 2. **Main ROM 32-bit word-sum + complement** (`size - 0x20`, e.g. `0xFFFE0` on 1 MB ROMs) —
 *    computed over the two flash address ranges stored immediately preceding the IEEE 802.3 CRC32
 *    lookup table in ROM.
 * 3. **Multipoint 16 KB block checksum table** — discovered in calibration space (`0x10000..0x1FFFF`)
 *    as contiguous 16-byte `[start32, end32, sum32, ~sum32]` descriptors covering flash `0x800000..`.
 *
 * **Ordering invariant:** Calibration CRC32s live in code space, so fixing ALWAYS runs in strict order:
 * (1) CRC32s → (2) Main ROM checksum → (3) Multipoint block checksums, followed by a mandatory
 * full re-verification pass.
 *
 * **Fail-closed safety:** Refuses to claim flash-readiness or write partial checksums on unsupported
 * layouts (e.g. non-512KB/1MB sizes, missing multipoint/main tables, or RSA-signed ME7.1.1 / ME7.5
 * images).
 */
object Me7Checksum {

    private const val FLASH_BASE = 0x0080_0000L
    private const val SIZE_512K = 524_288
    private const val SIZE_1M = 1_048_576

    /** First 8 entries (32 bytes) of the standard IEEE 802.3 CRC32 lookup table (poly 0xEDB88320). */
    private val IEEE_CRC32_TABLE_PREFIX = intArrayOf(
        0x00000000, 0x77073096, 0xEE0E612C.toInt(), 0x990951BA.toInt(),
        0x076DC419, 0x706AF48F, 0xE963A535.toInt(), 0x9E6495A3.toInt()
    ).let { words ->
        ByteArray(words.size * 4).also { out ->
            words.forEachIndexed { idx, w -> writeU32Le(out, idx * 4, w.toLong() and 0xFFFF_FFFFL) }
        }
    }

    data class Crc32Block(
        val storedOffset: Int,
        val rangeStart: Int,
        val rangeEndInclusive: Int,
        val stored: Long,
        val calculated: Long,
    ) {
        val valid: Boolean get() = stored == calculated
    }

    data class MainChecksumBlock(
        val storedOffset: Int,
        val ranges: List<IntRange>,
        val stored: Long,
        val storedComplement: Long,
        val calculated: Long,
    ) {
        val valid: Boolean get() = stored == calculated && ((stored xor storedComplement) and 0xFFFF_FFFFL) == 0xFFFF_FFFFL
    }

    data class MultipointBlock(
        val tableOffset: Int,
        val rangeStart: Int,
        val rangeEndInclusive: Int,
        val stored: Long,
        val storedComplement: Long,
        val calculated: Long,
    ) {
        val valid: Boolean get() = stored == calculated && ((stored xor storedComplement) and 0xFFFF_FFFFL) == 0xFFFF_FFFFL
    }

    data class Me7ChecksumReport(
        val fileSize: Int,
        val supported: Boolean,
        val unsupportedReason: String?,
        val crcTableOffset: Int?,
        val multipointTableOffset: Int?,
        val crcBlocks: List<Crc32Block>,
        val mainChecksum: MainChecksumBlock?,
        val multipointBlocks: List<MultipointBlock>,
        val warnings: List<String> = emptyList(),
    ) {
        val totalBlocks: Int
            get() = crcBlocks.size + (if (mainChecksum != null) 1 else 0) + multipointBlocks.size

        val invalidCrcBlocks: List<Crc32Block> get() = crcBlocks.filterNot { it.valid }
        val invalidMultipointBlocks: List<MultipointBlock> get() = multipointBlocks.filterNot { it.valid }
        val invalidBlocks: Int
            get() = invalidCrcBlocks.size +
                (if (mainChecksum != null && !mainChecksum.valid) 1 else 0) +
                invalidMultipointBlocks.size

        val allValid: Boolean get() = supported && totalBlocks > 0 && invalidBlocks == 0

        fun formatSummary(): String = buildString {
            if (!supported) {
                appendLine("ME7 Checksum: UNSUPPORTED (${unsupportedReason ?: "unknown layout"})")
                return@buildString
            }
            val status = if (allValid) "VALID" else "INVALID ($invalidBlocks/$totalBlocks blocks failed)"
            appendLine("ME7 Checksum: $status (${fileSize / 1024} KB ROM)")
            appendLine("  CRC32 blocks     : ${crcBlocks.count { it.valid }}/${crcBlocks.size} valid")
            mainChecksum?.let { m ->
                appendLine(
                    String.format(
                        Locale.ROOT,
                        "  Main ROM checksum: %s @ 0x%05X (stored=0x%08X, calc=0x%08X)",
                        if (m.valid) "OK" else "BAD", m.storedOffset, m.stored, m.calculated
                    )
                )
            }
            appendLine("  Multipoint blocks: ${multipointBlocks.count { it.valid }}/${multipointBlocks.size} valid")
            for (c in invalidCrcBlocks) {
                appendLine(
                    String.format(
                        Locale.ROOT,
                        "    [BAD CRC32] @ 0x%05X (0x%05X..0x%05X): stored=0x%08X calc=0x%08X",
                        c.storedOffset, c.rangeStart, c.rangeEndInclusive, c.stored, c.calculated
                    )
                )
            }
            for (mp in invalidMultipointBlocks.take(10)) {
                appendLine(
                    String.format(
                        Locale.ROOT,
                        "    [BAD MP]    @ 0x%05X (0x%05X..0x%05X): stored=0x%08X calc=0x%08X",
                        mp.tableOffset, mp.rangeStart, mp.rangeEndInclusive, mp.stored, mp.calculated
                    )
                )
            }
            if (invalidMultipointBlocks.size > 10) {
                appendLine("    ... and ${invalidMultipointBlocks.size - 10} more bad multipoint blocks")
            }
            for (w in warnings) appendLine("  WARNING: $w")
        }.trimEnd()
    }

    data class Me7ChecksumFixResult(
        val bytes: ByteArray,
        val before: Me7ChecksumReport,
        val after: Me7ChecksumReport,
        val fixedBlocks: Int,
        val bytesModified: Int,
    )

    private data class DiscoveredLayout(
        val supported: Boolean,
        val unsupportedReason: String?,
        val crcTableOffset: Int?,
        val mainRanges: List<IntRange>,
        val mainChecksumOffset: Int?,
        val multipointTableOffset: Int?,
        val multipointDescriptors: List<Triple<Int, Int, Int>>, // (tableOffset, rangeStart, rangeEndInclusive)
        val crcDescriptors: List<Triple<Int, Int, Int>>,        // (storedOffset, rangeStart, rangeEndInclusive)
        val warnings: List<String>,
    )

    /** Verifies all dynamically discovered Bosch ME7 checksums in [bytes] without modifying it. */
    fun verify(bytes: ByteArray): Me7ChecksumReport {
        val layout = discoverLayout(bytes)
        if (!layout.supported) {
            return Me7ChecksumReport(
                fileSize = bytes.size,
                supported = false,
                unsupportedReason = layout.unsupportedReason,
                crcTableOffset = layout.crcTableOffset,
                multipointTableOffset = layout.multipointTableOffset,
                crcBlocks = emptyList(),
                mainChecksum = null,
                multipointBlocks = emptyList(),
                warnings = layout.warnings,
            )
        }
        return evaluate(bytes, layout)
    }

    /** Verifies all dynamically discovered Bosch ME7 checksums in [file]. */
    fun verifyFile(file: File): Me7ChecksumReport {
        require(file.isFile) { "BIN file not found: ${file.absolutePath}" }
        return verify(file.readBytes())
    }

    /**
     * Returns the exact mutable checksum byte ranges (`CRC32` slots, `Main ROM` sum/~sum slot, and
     * `Multipoint` table sum/~sum slots) for a supported ME7 binary, or empty if unsupported.
     *
     * Useful for diff/spill checks that verify a calibration write touched only the target map and
     * its corresponding ME7 checksum slots.
     */
    fun checksumByteRanges(bytes: ByteArray): List<IntRange> {
        val layout = discoverLayout(bytes)
        if (!layout.supported) return emptyList()
        val ranges = mutableListOf<IntRange>()
        for ((storedOffset, _, _) in layout.crcDescriptors) {
            ranges += storedOffset until (storedOffset + 4)
        }
        layout.mainChecksumOffset?.let { mainOff ->
            ranges += mainOff until (mainOff + 8)
        }
        for ((tableOffset, _, _) in layout.multipointDescriptors) {
            ranges += (tableOffset + 8) until (tableOffset + 16)
        }
        return ranges
    }

    /**
     * Outcome of attempting an automatic ME7 checksum update during a BIN write.
     * Non-ME7 binaries (MED17, MED9, Motronic, small test fixtures) return [NotApplicable]
     * without modifying any bytes; RSA-signed or unrecognized 512KB/1MB ME7 images return
     * [SkippedUnsupported] without failing the map write.
     */
    sealed interface AutoFixOutcome {
        data class Updated(val result: Me7ChecksumFixResult) : AutoFixOutcome
        data class SkippedUnsupported(val reason: String) : AutoFixOutcome
        data object NotApplicable : AutoFixOutcome
    }

    /**
     * Attempts to recompute ME7 checksums on [bytes] if it is a supported 512 KB / 1 MB Bosch ME7
     * image. Never throws on non-ME7 or unsupported/RSA images.
     */
    fun autoFixIfSupported(bytes: ByteArray): AutoFixOutcome {
        if (bytes.size != SIZE_512K && bytes.size != SIZE_1M) return AutoFixOutcome.NotApplicable
        val layout = discoverLayout(bytes)
        if (!layout.supported) {
            // Only surface an unsupported warning if it actually looks like an ME7 image (has a
            // multipoint table or IEEE CRC32 table); otherwise treat as another 512KB/1MB ECU family.
            return if (layout.multipointTableOffset != null || layout.crcTableOffset != null) {
                AutoFixOutcome.SkippedUnsupported(layout.unsupportedReason ?: "unsupported ME7 layout")
            } else {
                AutoFixOutcome.NotApplicable
            }
        }
        return AutoFixOutcome.Updated(fix(bytes))
    }

    /**
     * Recomputes and updates all Bosch ME7 checksums on a copy of [bytes], then runs a mandatory
     * post-fix verification pass. Throws [IllegalArgumentException] if the binary layout is
     * unsupported (e.g. RSA-signed ME7.5 / ME7.1.1 or non-ME7 image).
     */
    fun fix(bytes: ByteArray): Me7ChecksumFixResult {
        val layout = discoverLayout(bytes)
        require(layout.supported) {
            "Cannot fix ME7 checksums: ${layout.unsupportedReason ?: "unsupported ROM layout"}"
        }
        val before = evaluate(bytes, layout)
        val out = bytes.copyOf()

        // 1. Calibration IEEE 802.3 CRC32 blocks (live in code space — must be updated FIRST!)
        for ((storedOffset, rangeStart, rangeEndInclusive) in layout.crcDescriptors) {
            val calc = crc32(out, rangeStart, rangeEndInclusive - rangeStart + 1)
            writeU32Le(out, storedOffset, calc)
        }

        // 2. Main ROM checksum (sums code space, including the freshly updated CRC32s!)
        val mainOff = layout.mainChecksumOffset
            ?: error("Main ROM checksum offset missing in supported layout")
        val mainSum = computeMainSum(out, layout.mainRanges, mainOff)
        writeU32Le(out, mainOff, mainSum)
        writeU32Le(out, mainOff + 4, mainSum xor 0xFFFF_FFFFL)

        // 3. Multipoint 16 KB block checksums (including blocks covering CRC32s, MP table, and Main CS)
        // First pass: update every entry outside the block containing the MP table itself.
        var selfContainingEntry: Triple<Int, Int, Int>? = null
        for (entry in layout.multipointDescriptors) {
            val (tableOffset, rangeStart, rangeEndInclusive) = entry
            if (tableOffset in rangeStart..rangeEndInclusive) {
                selfContainingEntry = entry
                continue
            }
            val sum = sum16Words(out, rangeStart, rangeEndInclusive)
            writeU32Le(out, tableOffset + 8, sum)
            writeU32Le(out, tableOffset + 12, sum xor 0xFFFF_FFFFL)
        }
        // Final pass: update the multipoint block that contains the multipoint table itself.
        // Pre-seed its own (sum, ~sum) slot to (0x00000000, 0xFFFFFFFF) whose 16-bit word sum is 0x1FFFE,
        // identical to any valid (sum, ~sum) pair so the sum is an exact fixed point.
        selfContainingEntry?.let { (tableOffset, rangeStart, rangeEndInclusive) ->
            writeU32Le(out, tableOffset + 8, 0L)
            writeU32Le(out, tableOffset + 12, 0xFFFF_FFFFL)
            val sum = sum16Words(out, rangeStart, rangeEndInclusive)
            writeU32Le(out, tableOffset + 8, sum)
            writeU32Le(out, tableOffset + 12, sum xor 0xFFFF_FFFFL)
        }

        val after = evaluate(out, layout)
        check(after.allValid) {
            "Post-fix ME7 checksum self-verification failed: ${after.formatSummary()}"
        }

        var bytesModified = 0
        for (i in bytes.indices) {
            if (bytes[i] != out[i]) bytesModified++
        }
        return Me7ChecksumFixResult(
            bytes = out,
            before = before,
            after = after,
            fixedBlocks = before.invalidBlocks,
            bytesModified = bytesModified,
        )
    }

    /**
     * Atomically fixes ME7 checksums from [inputFile] and writes the verified image to [outputFile].
     * Uses a sibling temp file + atomic move so [outputFile] is never left partially written.
     */
    fun fixFile(inputFile: File, outputFile: File = inputFile): Me7ChecksumFixResult {
        require(inputFile.isFile) { "BIN file not found: ${inputFile.absolutePath}" }
        val result = fix(inputFile.readBytes())
        outputFile.parentFile?.mkdirs()
        val tmp = File(outputFile.parentFile, ".${outputFile.name}.me7sum.tmp")
        try {
            tmp.writeBytes(result.bytes)
            try {
                Files.move(tmp.toPath(), outputFile.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: Exception) {
                Files.move(tmp.toPath(), outputFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
        return result
    }

    // ── Dynamic Structure Discovery ─────────────────────────────────────────

    private fun discoverLayout(buf: ByteArray): DiscoveredLayout {
        val sz = buf.size
        if (sz != SIZE_512K && sz != SIZE_1M) {
            return unsupported(
                "Unsupported BIN size: $sz bytes (ME7.1/ME7.5 requires 524,288 or 1,048,576 bytes)"
            )
        }

        val warnings = mutableListOf<String>()

        // 1. Discover Multipoint Checksum Table in calibration space (0x10000..0x1FFFF)
        val mpMagic = ByteArray(8).also {
            writeU32Le(it, 0, FLASH_BASE)
            writeU32Le(it, 4, FLASH_BASE + 0x3FFFL)
        }
        val mpStart = indexOf(buf, mpMagic, 0x10000, 0x20000)
        if (mpStart < 0) {
            return unsupported("Multipoint checksum table not found in 0x10000..0x1FFFF")
        }

        val mpDescriptors = mutableListOf<Triple<Int, Int, Int>>()
        var off = mpStart
        var prevEnd = -1
        while (off + 16 <= 0x20000) {
            val s = readU32Le(buf, off)
            val e = readU32Le(buf, off + 4)
            if (s == 0xFFFF_FFFFL && e == 0xFFFF_FFFFL) break
            if (s >= FLASH_BASE && e >= s && e < FLASH_BASE + sz) {
                val startOff = (s - FLASH_BASE).toInt()
                val endOff = (e - FLASH_BASE).toInt()
                if ((startOff and 1) != 0 || (endOff and 1) == 0 || ((endOff - startOff + 1) and 1) != 0) {
                    return unsupported("Multipoint entry at 0x${off.toString(16)} has invalid alignment or odd length", mpOff = mpStart)
                }
                if (startOff <= prevEnd) {
                    return unsupported("Multipoint table at 0x${mpStart.toString(16)} has overlapping or non-monotonic entry at 0x${off.toString(16)}", mpOff = mpStart)
                }
                mpDescriptors += Triple(off, startOff, endOff)
                prevEnd = endOff
                off += 16
            } else {
                break
            }
        }
        val mpEndOff = off
        if (mpDescriptors.isEmpty() || mpDescriptors.first().second != 0 || mpDescriptors.last().third != sz - 1) {
            return unsupported(
                "Multipoint table at 0x${mpStart.toString(16)} does not span 0x00000..0x${(sz - 1).toString(16)} (found ${mpDescriptors.size} entries)",
                mpOff = mpStart
            )
        }

        // Fail-closed RSA detection (1 MB & 512 KB ME7.5 / ME7.1.1):
        // Check standard Bosch 128-byte RSA-1024 signature zones at 0x1F800 (1 MB) and 0x7F800 (512 KB).
        val rsaZoneEnd = (mpStart - 32).coerceAtMost(0x1FBB0)
        if (rsaZoneEnd >= 0x1F880) {
            val rsaBlockNonFf = (0x1F800 until 0x1F880).count { (buf[it].toInt() and 0xFF) != 0xFF }
            if (rsaBlockNonFf >= 96) {
                return unsupported(
                    "RSA signature block detected at 0x1F800 (ME7.5 / ME7.1.1 RSA signing is not yet supported — use ME7Sum for RSA-signed binaries)",
                    mpOff = mpStart
                )
            }
        }
        if (sz == SIZE_512K) {
            val rsa512NonFf = (0x7F800 until 0x7F880).count { (buf[it].toInt() and 0xFF) != 0xFF }
            if (rsa512NonFf >= 96) {
                return unsupported(
                    "RSA signature block detected at 0x7F800 (512 KB ME7.5 RSA signing is not yet supported — use ME7Sum for RSA-signed binaries)",
                    mpOff = mpStart
                )
            }
        }

        // Fail-closed check for an unmanaged secondary Bosch (sum, ~sum) checksum in the 0x1FFE0..0x1FFFD
        // footer tail after the multipoint table (present on some non-551M ME7.1/ME7.5 variants).
        var tail = maxOf(mpEndOff, 0x1FFE0)
        while (tail + 8 <= 0x1FFFE) {
            val v = readU32Le(buf, tail)
            val comp = readU32Le(buf, tail + 4)
            if (v != 0xFFFF_FFFFL && v != 0L && ((v xor comp) and 0xFFFF_FFFFL) == 0xFFFF_FFFFL) {
                return unsupported(
                    "Secondary checksum slot detected at 0x${tail.toString(16)} outside multipoint table (unsupported ME7 variant — use ME7Sum)",
                    mpOff = mpStart
                )
            }
            tail += 2
        }

        // 2. Discover IEEE 802.3 CRC32 lookup table + preceding Main ROM range table
        val crcTableOffset = indexOf(buf, IEEE_CRC32_TABLE_PREFIX, 0, sz)
        val mainRanges = mutableListOf<IntRange>()
        if (crcTableOffset >= 16) {
            val r1s = readU32Le(buf, crcTableOffset - 16)
            val r1e = readU32Le(buf, crcTableOffset - 12)
            val r2s = readU32Le(buf, crcTableOffset - 8)
            val r2e = readU32Le(buf, crcTableOffset - 4)
            if (r1s == FLASH_BASE && r1s < r1e && r1e < r2s && r2e == FLASH_BASE + sz - 1) {
                mainRanges += ((r1s - FLASH_BASE).toInt()..(r1e - FLASH_BASE).toInt())
                mainRanges += ((r2s - FLASH_BASE).toInt()..(r2e - FLASH_BASE).toInt())
            }
        }
        val mainChecksumOffset = sz - 0x20
        if (mainRanges.isEmpty()) {
            return unsupported(
                "Main ROM checksum range table not found (cannot safely compute main ROM checksum at 0x${mainChecksumOffset.toString(16)})",
                crcOff = crcTableOffset.takeIf { it >= 0 },
                mpOff = mpStart
            )
        }

        // 3. Discover Bosch calibration CRC32 blocks via C167 state-machine pairing + completeness check
        val crcDiscovery = discoverCrc32Blocks(buf)
        if (crcDiscovery.incompleteReason != null) {
            return unsupported(
                crcDiscovery.incompleteReason,
                crcOff = crcTableOffset.takeIf { it >= 0 },
                mpOff = mpStart
            )
        }
        val crcDescriptors = crcDiscovery.blocks
        if (crcTableOffset >= 0 && crcDescriptors.isEmpty()) {
            return unsupported(
                "IEEE CRC32 table found at 0x${crcTableOffset.toString(16)}, but calibration CRC32 check blocks could not be located — refusing partial checksum fix",
                crcOff = crcTableOffset,
                mpOff = mpStart
            )
        }

        // 4. Verify no discovered checksum byte slots overlap each other
        val slotRanges = mutableListOf<IntRange>()
        crcDescriptors.forEach { (cOff, _, _) -> slotRanges += cOff until (cOff + 4) }
        slotRanges += mainChecksumOffset until (mainChecksumOffset + 8)
        mpDescriptors.forEach { (tOff, _, _) -> slotRanges += (tOff + 8) until (tOff + 16) }
        val sortedSlots = slotRanges.sortedBy { it.first }
        for (i in 1 until sortedSlots.size) {
            if (sortedSlots[i].first <= sortedSlots[i - 1].last) {
                return unsupported(
                    "Discovered checksum slots overlap at 0x${sortedSlots[i].first.toString(16)}",
                    crcOff = crcTableOffset.takeIf { it >= 0 },
                    mpOff = mpStart
                )
            }
        }

        return DiscoveredLayout(
            supported = true,
            unsupportedReason = null,
            crcTableOffset = crcTableOffset.takeIf { it >= 0 },
            mainRanges = mainRanges,
            mainChecksumOffset = mainChecksumOffset,
            multipointTableOffset = mpStart,
            multipointDescriptors = mpDescriptors,
            crcDescriptors = crcDescriptors,
            warnings = warnings,
        )
    }

    private data class CrcDiscoveryResult(
        val blocks: List<Triple<Int, Int, Int>>,
        val incompleteReason: String? = null,
    )

    /**
     * Discovers Bosch ME7.1 calibration CRC32 blocks directly from C167 machine code:
     * - Setup block: `E6 F8 <sLo> E6 F9 <sHi>` ... `E6 F4 <eLo> E6 F5 <eHi>` ... `E7 F8 <stateVal> F7 F8 <stateVar>`
     * - Check block: `F3 F8 <stateVar> 47 F8 <stateVal>` ... `E6 F4 <cLo> E6 F5 <cHi> DA <seg> <lo> <hi>`
     *
     * Also cross-checks that EVERY `E6 F4 <cLo> E6 F5 <cHi> DA <helper>` call in the discovered
     * CRC routine window matched a setup range, failing closed if any compare block went unmatched.
     */
    private fun discoverCrc32Blocks(buf: ByteArray): CrcDiscoveryResult {
        val sz = buf.size
        data class Setup(val startOff: Int, val endOff: Int, val codePos: Int)
        val setups = LinkedHashMap<Pair<Int, Int>, Setup>()

        var pos = 0x20000
        while (pos < sz - 96) {
            val idx = indexOfBytes(buf, 0xE6, 0xF8, pos, sz - 96)
            if (idx < 0) break
            if (u8(buf, idx + 4) == 0xE6 && u8(buf, idx + 5) == 0xF9) {
                val sAddr = (readU16Le(buf, idx + 6).toLong() shl 16) or readU16Le(buf, idx + 2).toLong()
                if (sAddr in (FLASH_BASE + 0x10000L) until (FLASH_BASE + 0x20000L)) {
                    val eIdx = indexOfBytes(buf, 0xE6, 0xF4, idx + 8, (idx + 64).coerceAtMost(sz - 12))
                    if (eIdx >= 0 && u8(buf, eIdx + 4) == 0xE6 && u8(buf, eIdx + 5) == 0xF5) {
                        val eAddr = (readU16Le(buf, eIdx + 6).toLong() shl 16) or readU16Le(buf, eIdx + 2).toLong()
                        if (eAddr in (sAddr + 1) until (FLASH_BASE + 0x20000L)) {
                            val stIdx = indexOfBytes(buf, 0xE7, 0xF8, eIdx + 8, (eIdx + 48).coerceAtMost(sz - 10))
                            if (stIdx >= 0 && u8(buf, stIdx + 4) == 0xF7 && u8(buf, stIdx + 5) == 0xF8) {
                                val stVal = readU16Le(buf, stIdx + 2)
                                val stVar = readU16Le(buf, stIdx + 6)
                                setups[stVar to stVal] = Setup(
                                    startOff = (sAddr - FLASH_BASE).toInt(),
                                    endOff = (eAddr - FLASH_BASE).toInt(),
                                    codePos = idx
                                )
                            }
                        }
                    }
                }
            }
            pos = idx + 2
        }

        val blocks = mutableListOf<Triple<Int, Int, Int>>()
        val compareCallSites = mutableListOf<Int>()
        val helperTargets = mutableSetOf<Int>()
        for ((key, setup) in setups.entries.sortedBy { it.value.startOff }) {
            val (stVar, stVal) = key
            val pat = byteArrayOf(
                0xF3.toByte(), 0xF8.toByte(),
                (stVar and 0xFF).toByte(), ((stVar ushr 8) and 0xFF).toByte(),
                0x47.toByte(), 0xF8.toByte(),
                (stVal and 0xFF).toByte(), ((stVal ushr 8) and 0xFF).toByte(),
            )
            val cmpIdx = indexOf(buf, pat, setup.codePos, (setup.codePos + 1024).coerceAtMost(sz - 64))
            if (cmpIdx >= 0) {
                var p = cmpIdx + pat.size
                val hi = (cmpIdx + 96).coerceAtMost(sz - 12)
                while (p < hi) {
                    val ci = indexOfBytes(buf, 0xE6, 0xF4, p, hi)
                    if (ci < 0) break
                    if (u8(buf, ci + 4) == 0xE6 && u8(buf, ci + 5) == 0xF5 && u8(buf, ci + 8) == 0xDA) {
                        val cAddr = (readU16Le(buf, ci + 6).toLong() shl 16) or readU16Le(buf, ci + 2).toLong()
                        if (cAddr in FLASH_BASE until (FLASH_BASE + sz - 4)) {
                            blocks += Triple((cAddr - FLASH_BASE).toInt(), setup.startOff, setup.endOff)
                            compareCallSites += ci
                            val helper = (u8(buf, ci + 9) shl 16) or readU16Le(buf, ci + 10)
                            helperTargets += helper
                            break
                        }
                    }
                    p = ci + 2
                }
            }
        }

        // Completeness cross-check: count every flash-pointer `E6 F4 .. E6 F5 .. DA <helper>` call
        // in the CRC routine window. If more compare calls exist than matched blocks, refuse partial fix.
        if (blocks.isNotEmpty() && helperTargets.isNotEmpty()) {
            val winStart = (setups.values.minOf { it.codePos } - 64).coerceAtLeast(0x20000)
            val winEnd = (compareCallSites.max() + 256).coerceAtMost(sz - 12)
            var totalCompareCalls = 0
            var p = winStart
            while (p < winEnd) {
                val ci = indexOfBytes(buf, 0xE6, 0xF4, p, winEnd)
                if (ci < 0) break
                if (u8(buf, ci + 4) == 0xE6 && u8(buf, ci + 5) == 0xF5 && u8(buf, ci + 8) == 0xDA) {
                    val h = (u8(buf, ci + 9) shl 16) or readU16Le(buf, ci + 10)
                    val cAddr = (readU16Le(buf, ci + 6).toLong() shl 16) or readU16Le(buf, ci + 2).toLong()
                    if (h in helperTargets && cAddr in FLASH_BASE until (FLASH_BASE + sz - 4)) {
                        totalCompareCalls++
                    }
                }
                p = ci + 2
            }
            if (totalCompareCalls != blocks.size) {
                return CrcDiscoveryResult(
                    blocks = emptyList(),
                    incompleteReason = "Found $totalCompareCalls Bosch CRC32 compare calls in routine window but only matched ${blocks.size} range setups — refusing partial checksum fix"
                )
            }
        }

        return CrcDiscoveryResult(blocks)
    }

    private fun evaluate(buf: ByteArray, layout: DiscoveredLayout): Me7ChecksumReport {
        val crcBlocks = layout.crcDescriptors.map { (storedOff, start, endIncl) ->
            val stored = readU32Le(buf, storedOff)
            val calc = crc32(buf, start, endIncl - start + 1)
            Crc32Block(storedOff, start, endIncl, stored, calc)
        }

        val mainOff = layout.mainChecksumOffset!!
        val mainStored = readU32Le(buf, mainOff)
        val mainComp = readU32Le(buf, mainOff + 4)
        val mainCalc = computeMainSum(buf, layout.mainRanges, mainOff)
        val mainBlock = MainChecksumBlock(mainOff, layout.mainRanges, mainStored, mainComp, mainCalc)

        val mpBlocks = layout.multipointDescriptors.map { (tableOff, start, endIncl) ->
            val stored = readU32Le(buf, tableOff + 8)
            val comp = readU32Le(buf, tableOff + 12)
            // If this multipoint block contains its own (sum, ~sum) words, sum excluding its 8 checksum
            // bytes and add 0x1FFFE (exact sum of any valid sum + ~sum pair) so verification detects
            // corrupted complement/sum pairs accurately without circular drift.
            val calc = if (tableOff in start..endIncl) {
                (sum16Words(buf, start, tableOff + 7) +
                    0x0001_FFFEL +
                    sum16Words(buf, tableOff + 16, endIncl)) and 0xFFFF_FFFFL
            } else {
                sum16Words(buf, start, endIncl)
            }
            MultipointBlock(tableOff, start, endIncl, stored, comp, calc)
        }

        return Me7ChecksumReport(
            fileSize = buf.size,
            supported = true,
            unsupportedReason = null,
            crcTableOffset = layout.crcTableOffset,
            multipointTableOffset = layout.multipointTableOffset,
            crcBlocks = crcBlocks,
            mainChecksum = mainBlock,
            multipointBlocks = mpBlocks,
            warnings = layout.warnings,
        )
    }

    private fun computeMainSum(buf: ByteArray, ranges: List<IntRange>, mainChecksumOffset: Int): Long {
        var total = 0L
        for (range in ranges) {
            if (mainChecksumOffset in range) {
                total = (total + sum16Words(buf, range.first, mainChecksumOffset - 1)) and 0xFFFF_FFFFL
                // Valid (sum, ~sum) 8-byte slot ALWAYS sums to 0x1FFFE as 4 little-endian 16-bit words
                total = (total + 0x0001_FFFEL) and 0xFFFF_FFFFL
                total = (total + sum16Words(buf, mainChecksumOffset + 8, range.last)) and 0xFFFF_FFFFL
            } else {
                total = (total + sum16Words(buf, range.first, range.last)) and 0xFFFF_FFFFL
            }
        }
        return total and 0xFFFF_FFFFL
    }

    private fun unsupported(reason: String, crcOff: Int? = null, mpOff: Int? = null) = DiscoveredLayout(
        supported = false,
        unsupportedReason = reason,
        crcTableOffset = crcOff,
        mainRanges = emptyList(),
        mainChecksumOffset = null,
        multipointTableOffset = mpOff,
        multipointDescriptors = emptyList(),
        crcDescriptors = emptyList(),
        warnings = emptyList(),
    )

    // ── Low-Level Primitives ────────────────────────────────────────────────

    private fun crc32(buf: ByteArray, offset: Int, length: Int): Long {
        val crc = CRC32()
        crc.update(buf, offset, length)
        return crc.value and 0xFFFF_FFFFL
    }

    private fun sum16Words(buf: ByteArray, startInclusive: Int, endInclusive: Int): Long {
        if (endInclusive < startInclusive) return 0L
        var sum = 0L
        var i = startInclusive
        while (i + 1 <= endInclusive) {
            val lo = buf[i].toInt() and 0xFF
            val hi = buf[i + 1].toInt() and 0xFF
            sum = (sum + ((hi shl 8) or lo)) and 0xFFFF_FFFFL
            i += 2
        }
        return sum
    }

    private fun u8(buf: ByteArray, off: Int): Int = buf[off].toInt() and 0xFF

    private fun readU16Le(buf: ByteArray, off: Int): Int =
        (buf[off].toInt() and 0xFF) or ((buf[off + 1].toInt() and 0xFF) shl 8)

    private fun readU32Le(buf: ByteArray, off: Int): Long =
        (buf[off].toLong() and 0xFFL) or
            ((buf[off + 1].toLong() and 0xFFL) shl 8) or
            ((buf[off + 2].toLong() and 0xFFL) shl 16) or
            ((buf[off + 3].toLong() and 0xFFL) shl 24)

    private fun writeU32Le(buf: ByteArray, off: Int, value: Long) {
        buf[off] = (value and 0xFFL).toByte()
        buf[off + 1] = ((value ushr 8) and 0xFFL).toByte()
        buf[off + 2] = ((value ushr 16) and 0xFFL).toByte()
        buf[off + 3] = ((value ushr 24) and 0xFFL).toByte()
    }

    private fun indexOfBytes(buf: ByteArray, b0: Int, b1: Int, from: Int, toExclusive: Int): Int {
        val bb0 = b0.toByte()
        val bb1 = b1.toByte()
        val limit = (toExclusive - 1).coerceAtMost(buf.size - 1)
        var i = from.coerceAtLeast(0)
        while (i < limit) {
            if (buf[i] == bb0 && buf[i + 1] == bb1) return i
            i++
        }
        return -1
    }

    private fun indexOf(buf: ByteArray, needle: ByteArray, from: Int, toExclusive: Int): Int {
        if (needle.isEmpty()) return from
        val limit = (toExclusive - needle.size).coerceAtMost(buf.size - needle.size)
        val first = needle[0]
        var i = from.coerceAtLeast(0)
        outer@ while (i <= limit) {
            if (buf[i] == first) {
                for (j in 1 until needle.size) {
                    if (buf[i + j] != needle[j]) {
                        i++
                        continue@outer
                    }
                }
                return i
            }
            i++
        }
        return -1
    }
}
