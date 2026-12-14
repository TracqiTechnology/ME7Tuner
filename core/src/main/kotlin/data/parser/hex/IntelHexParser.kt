package data.parser.hex

import java.io.File

/**
 * Parses Intel HEX format files into a flat byte array.
 *
 * Supports record types:
 * - 00: Data
 * - 01: End of File
 * - 02: Extended Segment Address
 * - 04: Extended Linear Address
 *
 * The output byte array is zero-indexed from the lowest data address found.
 */
object IntelHexParser {

    /** Safety cap on the decoded address span (64 MiB) to prevent OOM on corrupt sparse HEX files. */
    private const val MAX_IMAGE_BYTES = 64L * 1024L * 1024L

    fun parse(file: File): ByteArray = parse(file.readText())

    fun parse(text: String): ByteArray = parseWithBaseAddress(text).second

    /** Returns the base (minimum) address found in the HEX file. */
    fun parseWithBaseAddress(file: File): Pair<Long, ByteArray> = parseWithBaseAddress(file.readText())

    fun parseWithBaseAddress(text: String, verifyChecksums: Boolean = false): Pair<Long, ByteArray> {
        var extendedAddress: Long = 0
        var minAddress = Long.MAX_VALUE
        var maxAddress = Long.MIN_VALUE
        val dataRecords = mutableListOf<Triple<Long, Int, String>>() // absoluteAddr, byteCount, hexData

        var lineNumber = 0
        for (line in text.lines()) {
            lineNumber++
            val trimmed = line.removePrefix("\uFEFF").trim().trimEnd('\r')
            if (!trimmed.startsWith(":")) continue

            val hex = trimmed.substring(1)
            if (hex.length < 10) {
                if (verifyChecksums) throw IllegalArgumentException("Truncated Intel HEX record at line $lineNumber")
                continue
            }

            val byteCount = hex.substring(0, 2).toIntOrNull(16)
            val address = hex.substring(2, 6).toIntOrNull(16)
            val recordType = hex.substring(6, 8).toIntOrNull(16)
            if (byteCount == null || address == null || recordType == null) {
                if (verifyChecksums) throw IllegalArgumentException("Invalid Intel HEX header at line $lineNumber")
                continue
            }
            val dataEnd = 8 + byteCount * 2
            val minLen = if (verifyChecksums) dataEnd + 2 else dataEnd
            if (hex.length < minLen) {
                if (verifyChecksums) throw IllegalArgumentException("Truncated Intel HEX record at line $lineNumber")
                continue
            }

            if (verifyChecksums) {
                var sum = 0
                var pos = 0
                while (pos < dataEnd + 2) {
                    val b = hex.substring(pos, pos + 2).toIntOrNull(16)
                        ?: throw IllegalArgumentException("Invalid hex byte in Intel HEX record at line $lineNumber")
                    sum = (sum + b) and 0xFF
                    pos += 2
                }
                require(sum == 0) { "Intel HEX checksum mismatch at line $lineNumber" }
            }

            val dataHex = hex.substring(8, dataEnd)

            when (recordType) {
                0x00 -> { // Data — ignore zero-length records so minAddress is never corrupted
                    if (byteCount == 0) continue
                    val absoluteAddr = extendedAddress + address
                    dataRecords.add(Triple(absoluteAddr, byteCount, dataHex))
                    if (absoluteAddr < minAddress) minAddress = absoluteAddr
                    val end = absoluteAddr + byteCount
                    if (end > maxAddress) maxAddress = end
                }
                0x01 -> break // EOF
                0x02 -> { // Extended Segment Address
                    if (dataHex.length < 4) continue
                    val seg = dataHex.substring(0, 4).toLongOrNull(16) ?: continue
                    extendedAddress = seg shl 4
                }
                0x04 -> { // Extended Linear Address
                    if (dataHex.length < 4) continue
                    val upper = dataHex.substring(0, 4).toLongOrNull(16) ?: continue
                    extendedAddress = upper shl 16
                }
            }
        }

        if (dataRecords.isEmpty()) return Pair(0L, ByteArray(0))

        val span = maxAddress - minAddress
        require(span in 0L..MAX_IMAGE_BYTES) {
            "Intel HEX address span ($span bytes) exceeds maximum supported image size ($MAX_IMAGE_BYTES bytes)"
        }
        val size = span.toInt()
        val result = ByteArray(size)

        for ((absoluteAddr, byteCount, dataHex) in dataRecords) {
            val offset = (absoluteAddr - minAddress).toInt()
            for (i in 0 until byteCount) {
                val byteVal = dataHex.substring(i * 2, i * 2 + 2).toIntOrNull(16)
                    ?: throw IllegalArgumentException("Invalid hex byte in Intel HEX data record at 0x${(absoluteAddr + i).toString(16)}")
                result[offset + i] = byteVal.toByte()
            }
        }

        return Pair(minAddress, result)
    }
}
