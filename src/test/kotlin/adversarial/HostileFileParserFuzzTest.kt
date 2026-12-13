package adversarial

import data.logger.kwp2000.Kwp2000NativeLogger
import data.logs.LogDetector
import data.logs.LogKind
import data.parser.a2l.A2lParser
import data.parser.a2l.EcuEntry
import data.parser.bin.BinParser
import data.parser.bin.EquationEvaluator
import data.parser.csv.WinOlsCsvParser
import data.parser.ecu.CfgFileParser
import data.parser.ecu.EcuFileParser
import data.parser.hex.IntelHexParser
import data.parser.kp.KpHintParser
import data.parser.me7log.Me7LogParser
import data.parser.med17log.Med17LogParser
import data.parser.ols.OlsParser
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import data.writer.AxisSpec
import data.writer.BinWriter
import data.writer.XdfGenerator
import data.writer.XdfPatchWriter
import domain.math.map.Map3d
import domain.model.optimizer.MapDelta
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Hostile file, parser, writer, and logger fuzzing & regression suite.
 *
 * Targets the bug classes found in real European/tuner workflows:
 * - European decimal commas in XDF equations (`0,75 * X - 48`)
 * - 8-bit signed ECU logger channels (`raw = 0xFE` -> `-2`, not `+254`)
 * - Unsigned 32-bit hex XDF addresses (`>= 0x80000000`) & `<DEFAULTS signed="1">`
 * - UTF-8 BOM + Windows-1252 high-byte XDFs
 * - XML escaping and `mmedtypeflags`/stride round-trip in `XdfPatchWriter` & `XdfGenerator`
 * - Whole-identifier `varId` substitution in `BinWriter` (`Math.exp(x)`, `1.5e-2 * e`)
 * - Malformed / sparse / BOM Intel HEX records and truncated OLS headers
 * - Non-finite `"NaN"`/`"Infinity"` timestamps in CSV logs
 * - A2L `FLOAT32_IEEE` and signed X/Y axes
 * - Real-file truncation, byte-flip, BOM, Windows-1252, and garbage mutation fuzzing across
 *   XDF, KP, WinOLS CSV, A2L, ECU, CFG, Intel HEX, OLS, ME7Logger CSV, and Zeitronix CSV
 */
class HostileFileParserFuzzTest {

    @TempDir
    lateinit var tempDir: File

    // ─────────────────────────────────────────────────────────────────────
    // 1. European comma-decimal equations & BinWriter whole-identifier varId
    // ─────────────────────────────────────────────────────────────────────

    @Test
    fun `European decimal commas in XDF equations evaluate and invert accurately without JS comma operator bug`() {
        // Without normalization, GraalJS interprets `0,75 * X - 48` via the JS comma operator as `75 * X - 48`!
        assertEquals(0.75 * 100.0 - 48.0, EquationEvaluator.evaluate(100.0, "0,75 * X - 48"), 1e-12)
        assertEquals((200.0 + 1.5) * 0.25, EquationEvaluator.evaluate(200.0, "(X + 1,5) * 0,25"), 1e-12)
        assertEquals(1.5e-2 * 40.0 + 3.5, EquationEvaluator.evaluate(40.0, "1,5e-2 * X + 3,5"), 1e-12)

        // Multi-argument JS calls must NOT have their argument separator rewritten into a decimal point.
        assertEquals(10.0, EquationEvaluator.evaluate(25.0, "Math.min(X, 10)"), 1e-12)
        assertEquals(5.0, EquationEvaluator.evaluate(2.0, "Math.max(X,5)"), 1e-12)

        // BinWriter round-trip with European comma-decimal equation.
        val bin = File(tempDir, "eu_eq.bin").apply { writeBytes(ByteArray(32)) }
        val zAxis = AxisDefinition(
            id = "z", type = 0, address = 0x04, indexCount = 2, sizeBits = 8,
            rowCount = 1, columnCount = 2, unit = "deg", equation = "0,75 * X - 48",
            varId = "X", axisValues = emptyList()
        )
        val tableDef = TableDefinition("EU_TABLE", "European decimal comma test", null, null, zAxis)
        val targetMap = Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(-48.0, 27.0)))
        BinWriter.write(bin, tableDef, targetMap)
        val decoded = bin.inputStream().use { BinParser.parseToList(it, listOf(tableDef)) }.single().second
        assertEquals(-48.0, decoded.zAxis[0][0], 1e-9)
        assertEquals(27.0, decoded.zAxis[0][1], 1e-9)
    }

    @Test
    fun `BinWriter replaces varId only as a whole identifier so scientific notation and Math calls stay intact`() {
        // varId = "e" with scientific notation `1.5e-2 * e + 3.0`:
        // raw `.replace("e", "X")` corrupted `1.5e-2` into `1.5X-2`!
        val bin = File(tempDir, "varid_e.bin").apply { writeBytes(ByteArray(32)) }
        val zAxis = AxisDefinition(
            id = "z", type = 0, address = 0x04, indexCount = 2, sizeBits = 16,
            rowCount = 1, columnCount = 2, unit = "ms", equation = "1.5e-2 * e + 3.0",
            varId = "e", axisValues = emptyList(), lsbFirst = true
        )
        val tableDef = TableDefinition("SCI_VAR_E", "", null, null, zAxis)
        val target = Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(3.0, 4.5))) // raw 0 and raw 100
        BinWriter.write(bin, tableDef, target)
        val decoded = bin.inputStream().use { BinParser.parseToList(it, listOf(tableDef)) }.single().second
        assertEquals(3.0, decoded.zAxis[0][0], 1e-6)
        assertEquals(4.5, decoded.zAxis[0][1], 1e-6)

        // varId = "x" with `Math.exp(x)`: must fail cleanly as non-linear (IllegalArgumentException),
        // NOT crash GraalJS with `ReferenceError: Math.eXp` or silently corrupt!
        val ex = assertFailsWith<IllegalArgumentException> {
            BinWriter.buildInverseEquation("Math.exp(x)", "x")
        }
        assertTrue(
            ex.message!!.contains("non-linear", ignoreCase = true) ||
                ex.message!!.contains("non-invertible", ignoreCase = true),
            "Expected non-linear rejection, got: ${ex.message}"
        )
    }

    // ─────────────────────────────────────────────────────────────────────
    // 2. Native logger 8-bit signed conversion
    // ─────────────────────────────────────────────────────────────────────

    @Test
    fun `Kwp2000NativeLogger convert sign-extends 8-bit signed channels instead of treating them as positive`() {
        fun entry(size: Int, signed: Int, factor: Double = 0.75, offset: Double = 0.0) = EcuEntry(
            name = "zwout", alias = "Ignition", address = 0x380000, size = size,
            bitmask = 0, unit = "deg", signed = signed, inverse = 0,
            factor = factor, offset = offset, comment = ""
        )

        // 8-bit signed: 0xFE = 254 unsigned -> -2 signed -> -2 * 0.75 = -1.5 deg
        assertEquals(-1.5, Kwp2000NativeLogger.convert(0xFE, entry(size = 1, signed = 1)), 1e-9)
        // 8-bit signed min: 0x80 = 128 unsigned -> -128 signed -> -96.0 deg
        assertEquals(-96.0, Kwp2000NativeLogger.convert(0x80, entry(size = 1, signed = 1)), 1e-9)
        // 8-bit signed max: 0x7F = +127 -> +95.25 deg
        assertEquals(95.25, Kwp2000NativeLogger.convert(0x7F, entry(size = 1, signed = 1)), 1e-9)
        // 8-bit unsigned: 0xFE = +254 -> +190.5
        assertEquals(190.5, Kwp2000NativeLogger.convert(0xFE, entry(size = 1, signed = 0)), 1e-9)
        // 16-bit signed: 0xFFFF = -1 -> -0.75
        assertEquals(-0.75, Kwp2000NativeLogger.convert(0xFFFF, entry(size = 2, signed = 1)), 1e-9)
    }

    // ─────────────────────────────────────────────────────────────────────
    // 3. XdfParser, XdfPatchWriter, and XdfGenerator round-trip contracts
    // ─────────────────────────────────────────────────────────────────────

    @Test
    fun `XdfParser handles 32-bit unsigned hex addresses, DEFAULTS signed=1, and UTF-8 BOM + Windows-1252 bytes`() {
        val xmlTemplate = """
            <?xml version="1.0" encoding="UTF-8"?>
            <XDFFORMAT version="1.60">
              <XDFHEADER>
                <deftitle>Hostile XDF — TEMP_DEG_PLACEHOLDER</deftitle>
                <BASEOFFSET offset="0x80000000" subtract="1" />
                <DEFAULTS datasizeinbits="16" sigdigits="2" outputtype="1" signed="1" lsbfirst="0" float="0" />
              </XDFHEADER>
              <XDFTABLE uniqueid="0x1">
                <title>SIGNED_DEFAULT_MAP</title>
                <XDFAXIS id="z">
                  <EMBEDDEDDATA mmedaddress="0x80012340" mmedelementsizebits="16" mmedrowcount="2" mmedcolcount="2" />
                  <units>deg</units>
                  <MATH equation="0,75 * X"><VAR id="X" /></MATH>
                </XDFAXIS>
              </XDFTABLE>
            </XDFFORMAT>
        """.trimIndent()

        // Inject UTF-8 BOM (EF BB BF) AND Windows-1252 non-UTF8 bytes (0xB0 degree, 0xE4 ä, 0xF6 ö)
        val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
        val raw = xmlTemplate.toByteArray(Charsets.ISO_8859_1)
        val placeholder = "TEMP_DEG_PLACEHOLDER".toByteArray(Charsets.ISO_8859_1)
        val idx = indexOf(raw, placeholder)
        assertTrue(idx >= 0)
        val win1252Bytes = byteArrayOf(0xB0.toByte(), 'C'.code.toByte(), ' '.code.toByte(), 0xE4.toByte(), 0xF6.toByte())
        val hostileBytes = bom + raw.copyOfRange(0, idx) + win1252Bytes + raw.copyOfRange(idx + placeholder.size, raw.size)

        val (header, defs) = XdfParser.parseToList(ByteArrayInputStream(hostileBytes))
        assertTrue(header.defaultSigned, "DEFAULTS signed=1 must be parsed")
        assertFalse(header.defaultLsbFirst, "DEFAULTS lsbfirst=0 must be parsed")
        assertEquals(1, defs.size)

        val def = defs.single()
        assertEquals("SIGNED_DEFAULT_MAP", def.tableName)
        // 0x80012340 - 0x80000000 = 0x12340 (unsigned 32-bit hex decoded cleanly via Long.decode)
        assertEquals(0x12340, def.zAxis.address)
        // Inherited from DEFAULTS signed="1" and lsbfirst="0" when mmedtypeflags attribute is absent!
        assertTrue(def.zAxis.isSigned, "mmedtypeflags omitted must inherit header.defaultSigned = true")
        assertFalse(def.zAxis.lsbFirst, "mmedtypeflags omitted must inherit header.defaultLsbFirst = false")
    }

    @Test
    fun `XdfPatchWriter escapes XML special chars and preserves signed, lsbFirst, colMajor, float, and strides`() {
        val xAxis = AxisDefinition(
            id = "x", type = 0x01, address = 0x100, indexCount = 2, sizeBits = 16,
            rowCount = 1, columnCount = 2, unit = "°C & <K>", equation = "X * 0.5",
            varId = "X", axisValues = emptyList(), majorStrideBits = 16, minorStrideBits = 0,
            lsbFirst = true, isFloat = false, isColumnMajor = false
        )
        val zAxis = AxisDefinition(
            id = "z", type = 0x0F, address = 0x200, indexCount = 4, sizeBits = 32,
            rowCount = 2, columnCount = 2, unit = "Nm > \"max\"", equation = "X + 1",
            varId = "X", axisValues = emptyList(), majorStrideBits = 64, minorStrideBits = 32,
            lsbFirst = true, isFloat = true, isColumnMajor = true
        )
        val table = TableDefinition("KF<A>&\"B\"--TEST", "Desc with -- and <tag> & \"quotes\"", xAxis, null, zAxis)
        val zeroMap = Map3d(arrayOf(0.0, 1.0), arrayOf(0.0, 1.0), arrayOf(arrayOf(1.0, 2.0), arrayOf(3.0, 4.0)))
        val delta = MapDelta(
            mapName = table.tableName,
            current = zeroMap,
            suggested = zeroMap,
            delta = Map3d(arrayOf(0.0, 1.0), arrayOf(0.0, 1.0), arrayOf(arrayOf(1.0, 0.0), arrayOf(0.0, 1.5))),
            deltaPercent = zeroMap,
            sampleCounts = arrayOf(intArrayOf(5, 0), intArrayOf(0, 5)),
            cellsWithData = 2,
            totalCells = 4,
            avgSamplesPerModifiedCell = 5.0
        )

        val patchFile = File(tempDir, "patch.xdf")
        XdfPatchWriter.write(patchFile, listOf(table to delta), originalXdfTitle = "R&D <404E> -- \"test\"")

        val (_, reparsed) = patchFile.inputStream().use { XdfParser.parseToList(it) }
        assertEquals(1, reparsed.size)
        val out = reparsed.single()
        assertEquals("KF<A>&\"B\"--TEST (Optimizer Corrected)", out.tableName)
        assertTrue(out.zAxis.isSigned, "signed flag must survive XdfPatchWriter round-trip")
        assertTrue(out.zAxis.lsbFirst, "lsbFirst flag must survive XdfPatchWriter round-trip")
        assertTrue(out.zAxis.isColumnMajor, "isColumnMajor flag must survive XdfPatchWriter round-trip")
        assertTrue(out.zAxis.isFloat, "isFloat flag must survive XdfPatchWriter round-trip")
        assertEquals(64, out.zAxis.majorStrideBits)
        assertEquals(32, out.zAxis.minorStrideBits)
        assertNotNull(out.xAxis)
        assertTrue(out.xAxis!!.isSigned)
        assertTrue(out.xAxis!!.lsbFirst)
        assertEquals("°C & <K>", out.xAxis!!.unit)
    }

    @Test
    fun `XdfGenerator BASEOFFSET, big-endian unsigned flags, and escaped virtual labels round-trip via XdfParser`() {
        val gen = XdfGenerator(
            title = "MED9 Big-Endian Test",
            baseOffset = 0x1000,
            baseOffsetSubtract = true,
            defaultLsbFirst = true, // intentionally opposite of the table's big-endian setting!
            defaultSigned = false
        )
        gen.addTable(
            name = "BE_UNSIGNED_MAP",
            yAxis = AxisSpec(count = 2, labels = listOf("A & B", "<C> \"D\"")),
            zAxis = AxisSpec(
                address = 0x2000,
                rowCount = 2,
                colCount = 1,
                sizeBits = 16,
                signed = false,
                lsbFirst = false, // typeFlags == 0x00! Must still emit mmedtypeflags="0x00"
                unit = "mbar",
                equation = "0.0390625 * X"
            )
        )

        val xdfText = gen.generate()
        val (header, defs) = XdfParser.parseToList(ByteArrayInputStream(xdfText.toByteArray(Charsets.UTF_8)))
        assertEquals(0x1000, header.baseOffsetValue)
        assertTrue(header.baseOffsetSubtract)
        assertEquals(1, defs.size)
        val table = defs.single()
        // 0x2000 - 0x1000 = 0x1000 via BASEOFFSET
        assertEquals(0x1000, table.zAxis.address)
        // Explicit mmedtypeflags="0x00" prevents inheriting defaultLsbFirst = true!
        assertFalse(table.zAxis.lsbFirst, "Big-endian unsigned table must NOT inherit defaultLsbFirst=true")
        assertFalse(table.zAxis.isSigned)
    }

    // ─────────────────────────────────────────────────────────────────────
    // 4. Intel HEX, OLS, LogDetector, and A2L edge cases
    // ─────────────────────────────────────────────────────────────────────

    @Test
    fun `IntelHexParser handles UTF-8 BOM, truncated records, non-hex garbage, and rejects sparse OOM spans`() {
        // UTF-8 BOM + valid data + truncated 02/04 + non-hex line
        val hostileHex = "\uFEFF:020000040080FA\r\n" +
            ":03000000112233B7\r\n" +
            ":0100000400\r\n" +          // truncated 04 record (only 2 hex chars, < 4)
            ":0100000200\r\n" +          // truncated 02 record
            ":ZZZZZZZZZZZZ\r\n" +        // non-hex garbage
            ":08000300AA\r\n" +          // truncated data record (claims 8 bytes, only 1 present)
            ":00000001FF\r\n"

        val (base, data) = IntelHexParser.parseWithBaseAddress(hostileHex)
        assertEquals(0x800000L, base)
        assertEquals(3, data.size)
        assertEquals(0x11.toByte(), data[0])
        assertEquals(0x22.toByte(), data[1])
        assertEquals(0x33.toByte(), data[2])

        // Sparse span > 64 MiB must throw IllegalArgumentException cleanly (never OOM / NegativeArraySizeException)
        val sparseOom = """
            :020000040000FA
            :01000000AA55
            :020000047FFF7A
            :01000000BB44
            :00000001FF
        """.trimIndent()
        assertFailsWith<IllegalArgumentException> {
            IntelHexParser.parseWithBaseAddress(sparseOom)
        }
    }

    @Test
    fun `OlsParser survives truncated header with huge innerBlockLen`() {
        val header = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN)
        header.putInt(12)
        header.put("WinOLS File\u0000".toByteArray(Charsets.US_ASCII))
        header.putInt(5000) // innerBlockLen >> raw.size (32)
        header.putInt(1)
        header.putInt(100)  // fieldLen >> remaining bytes
        val f = File(tempDir, "truncated.ols").apply { writeBytes(header.array()) }

        val result = OlsParser.parseFile(f)
        assertTrue(result.maps.isEmpty())
    }

    @Test
    fun `LogDetector ignores NaN and Infinity timestamps instead of leaking non-finite durations`() {
        val me7 = File(tempDir, "nan_me7.csv").apply {
            writeText(
                "TimeStamp, nmot, wdkba\n" +
                    "  sec.ms , rpm , DK\n" +
                    "NaN, 2000, 10\n" +
                    "Infinity, 2500, 20\n" +
                    "-Infinity, 3000, 30\n" +
                    "1.0, 3200, 40\n" +
                    "2.5, 3400, 50\n"
            )
        }
        val me7Facts = LogDetector.inspect(me7)
        assertEquals(LogKind.ME7LOGGER_CSV, me7Facts.kind)
        assertEquals(2, me7Facts.rows)
        assertEquals(1.5, me7Facts.durationSeconds!!, 1e-9)

        val zeit = File(tempDir, "nan_zeit.csv").apply {
            writeText(
                "Time,Zt-2 RPM,Zt-2 TPS,Zt-2 AFR,Zt-2 Boost\n" +
                    "NaN:00:00.0,3000,90,11.5,15.0\n" +
                    "12:Infinity:00.0,3500,95,11.4,16.0\n" +
                    "12:00:00.0,4000,98,11.3,17.0\n"
            )
        }
        val zeitFacts = LogDetector.inspect(zeit)
        assertEquals(LogKind.WIDEBAND_CSV, zeitFacts.kind)
        assertEquals(1, zeitFacts.rows)
        assertNull(zeitFacts.durationSeconds)
    }

    @Test
    fun `A2lParser preserves FLOAT32_IEEE isFloat and signed X Y axes for STD_AXIS and COM_AXIS`() {
        val a2l = """
            /begin COMPU_METHOD CM_ID "id" RAT_FUNC "%6.2" "deg" COEFFS 0 1 0 0 0 1 /end COMPU_METHOD
            /begin RECORD_LAYOUT RL_FLOAT
                FNC_VALUES 1 FLOAT32_IEEE ROW_DIR DIRECT
            /end RECORD_LAYOUT
            /begin RECORD_LAYOUT RL_SIGNED_MAP
                AXIS_PTS_X 1 SWORD INDEX_INCR DIRECT
                AXIS_PTS_Y 2 SBYTE INDEX_INCR DIRECT
                FNC_VALUES 3 SWORD ROW_DIR DIRECT
            /end RECORD_LAYOUT
            /begin RECORD_LAYOUT RL_COM_SIGNED
                NO_AXIS_PTS_X 1 UBYTE
                AXIS_PTS_X 2 SWORD INDEX_INCR DIRECT
            /end RECORD_LAYOUT
            /begin AXIS_PTS AX_SIGNED_TEMP "Signed temp axis" 0x1000 NO_INPUT_QUANTITY RL_COM_SIGNED 0 CM_ID 4 -40 150
            /end AXIS_PTS
            /begin CHARACTERISTIC FLOAT_SCALAR "Float param" VALUE 0x2000 RL_FLOAT 0 CM_ID -100 100
            /end CHARACTERISTIC
            /begin CHARACTERISTIC SIGNED_MAP "Signed axes map" MAP 0x3000 RL_SIGNED_MAP 0 CM_ID -100 100
                /begin AXIS_DESCR COM_AXIS NO_INPUT_QUANTITY CM_ID 4 -40 150
                    AXIS_PTS_REF AX_SIGNED_TEMP
                /end AXIS_DESCR
                /begin AXIS_DESCR STD_AXIS NO_INPUT_QUANTITY CM_ID 3 -50 50
                /end AXIS_DESCR
            /end CHARACTERISTIC
        """.trimIndent()

        val defs = A2lParser.parse(a2l).toTableDefinitions().associateBy { it.tableName }

        val floatScalar = defs["FLOAT_SCALAR"]!!
        assertTrue(floatScalar.zAxis.isFloat, "FLOAT32_IEEE must set AxisDefinition.isFloat = true")
        assertEquals(32, floatScalar.zAxis.sizeBits)

        val signedMap = defs["SIGNED_MAP"]!!
        assertTrue(signedMap.xAxis!!.isSigned, "COM_AXIS SWORD X-axis must be signed")
        assertEquals(16, signedMap.xAxis!!.sizeBits)
        assertTrue(signedMap.yAxis!!.isSigned, "STD_AXIS SBYTE Y-axis must be signed")
        assertEquals(8, signedMap.yAxis!!.sizeBits)
        assertTrue(signedMap.zAxis.isSigned, "SWORD Z-axis must be signed")
    }

    // ─────────────────────────────────────────────────────────────────────
    // 5. Real-file hostile mutation fuzzer across all parser formats
    // ─────────────────────────────────────────────────────────────────────

    @Test
    fun `real-file hostile mutation fuzzing never triggers unhandled JVM errors across all parsers`() {
        val rng = Random(20261211L)

        fun assertSafeParse(label: String, block: () -> Unit) {
            try {
                block()
            } catch (t: Throwable) {
                if (t is Error ||
                    t is NullPointerException ||
                    t is IndexOutOfBoundsException ||
                    t is NegativeArraySizeException ||
                    t is ArithmeticException ||
                    t is ClassCastException
                ) {
                    throw AssertionError("Unhandled fatal/programming crash in $label: ${t::class.simpleName}: ${t.message}", t)
                }
                // Expected parser rejections (IllegalArgumentException, IllegalStateException,
                // IOException, JDOMException, NumberFormatException, etc.) are acceptable.
            }
        }

        fun mutateBytes(original: ByteArray, trial: Int): ByteArray = when (trial % 6) {
            0 -> original.copyOf(rng.nextInt(0, maxOf(1, original.size))) // random truncation
            1 -> byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + original // UTF-8 BOM
            2 -> original.copyOf().also { buf -> // random byte flips
                repeat(minOf(16, maxOf(1, buf.size / 100))) {
                    if (buf.isNotEmpty()) buf[rng.nextInt(buf.size)] = rng.nextInt(256).toByte()
                }
            }
            3 -> original.copyOf().also { buf -> // Windows-1252 high bytes & NULs injected
                repeat(minOf(10, buf.size)) {
                    val pos = rng.nextInt(buf.size)
                    buf[pos] = listOf(0x00, 0xB0, 0xE4, 0xF6, 0xFC, 0xFF)[rng.nextInt(6)].toByte()
                }
            }
            4 -> original.copyOfRange(rng.nextInt(0, maxOf(1, original.size / 2)), original.size) // slice tail
            else -> ByteArray(rng.nextInt(0, 256)) { rng.nextInt(256).toByte() } // pure random noise
        }

        // 1) Real ME7 XDF
        val realXdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
        assertTrue(realXdf.isFile, "Expected public XDF fixture: ${realXdf.path}")
        val xdfBytes = realXdf.readBytes()
        repeat(18) { trial ->
            val mutated = mutateBytes(xdfBytes, trial)
            assertSafeParse("XdfParser trial=$trial") {
                XdfParser.parseToList(ByteArrayInputStream(mutated))
            }
        }

        // 2) Real WinOLS KP
        val realKp = File("example/me7/kp/8D0907551M-20190711.kp")
        assertTrue(realKp.isFile, "Expected public KP fixture: ${realKp.path}")
        val kpBytes = realKp.readBytes()
        repeat(18) { trial ->
            val f = File(tempDir, "fuzz_$trial.kp").apply { writeBytes(mutateBytes(kpBytes, trial)) }
            assertSafeParse("KpHintParser trial=$trial") {
                KpHintParser.parseFileFull(f)
            }
        }

        // 3) Real WinOLS CSV
        val realWinOlsCsv = File("example/me7/kp/8D0907551M-20190711.csv")
        assertTrue(realWinOlsCsv.isFile, "Expected public WinOLS CSV fixture")
        val csvBytes = realWinOlsCsv.readBytes()
        repeat(12) { trial ->
            val f = File(tempDir, "fuzz_winols_$trial.csv").apply { writeBytes(mutateBytes(csvBytes, trial)) }
            assertSafeParse("WinOlsCsvParser trial=$trial") {
                WinOlsCsvParser.parseFile(f)
            }
        }

        // 4) Real MED9 A2L slice
        val a2lBytes = javaClass.getResource("/a2l/med9_sample.a2l")!!.readBytes()
        repeat(18) { trial ->
            val mutated = String(mutateBytes(a2lBytes, trial), Charsets.ISO_8859_1)
            assertSafeParse("A2lParser trial=$trial") {
                A2lParser.parse(mutated).toTableDefinitions()
            }
        }

        // 5) Real ECU & CFG files
        val ecuBytes = File("example/med9/MED9_0261S02469.ecu").readBytes()
        val cfgBytes = File("example/med9/MED9_0261S02469_basic.cfg").readBytes()
        repeat(12) { trial ->
            assertSafeParse("EcuFileParser trial=$trial") {
                EcuFileParser.parse(String(mutateBytes(ecuBytes, trial), Charsets.ISO_8859_1))
            }
            assertSafeParse("CfgFileParser trial=$trial") {
                CfgFileParser.parse(String(mutateBytes(cfgBytes, trial), Charsets.ISO_8859_1))
            }
        }

        // 6) Synthetic Intel HEX & OLS fuzzing
        val validHex = ":020000040080FA\n:10000000000102030405060708090A0B0C0D0E0F78\n:00000001FF\n".toByteArray()
        repeat(18) { trial ->
            val mutated = String(mutateBytes(validHex, trial), Charsets.ISO_8859_1)
            assertSafeParse("IntelHexParser trial=$trial") {
                IntelHexParser.parseWithBaseAddress(mutated)
            }
        }

        val syntheticOls = ByteBuffer.allocate(128).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(12)
            put("WinOLS File\u0000".toByteArray(Charsets.US_ASCII))
            putInt(40)
            putInt(1)
            putInt(2); put("VW\u0000".toByteArray(Charsets.US_ASCII))
        }.array()
        repeat(18) { trial ->
            val f = File(tempDir, "fuzz_$trial.ols").apply { writeBytes(mutateBytes(syntheticOls, trial)) }
            assertSafeParse("OlsParser trial=$trial") {
                OlsParser.parseFile(f)
            }
        }

        // 7) Real ME7Logger & Zeitronix CSV logs through LogDetector, Me7LogParser, and Med17LogParser
        val me7LogBytes = File("example/me7/logs/me7/log_typical_20180722_131032.csv").readBytes()
        val zeitLogBytes = File("example/me7/logs/ziet/zeitronix.csv").readBytes()
        val me7Parser = Me7LogParser()
        val med17Parser = Med17LogParser()
        repeat(18) { trial ->
            val fMe7 = File(tempDir, "fuzz_me7_$trial.csv").apply { writeBytes(mutateBytes(me7LogBytes, trial)) }
            assertSafeParse("LogDetector(ME7) trial=$trial") {
                val facts = LogDetector.inspect(fMe7)
                facts.durationSeconds?.let { assertTrue(it.isFinite(), "LogDetector leaked non-finite duration: $it") }
            }
            assertSafeParse("Me7LogParser trial=$trial") {
                me7Parser.parseLogFile(Me7LogParser.LogType.OPTIMIZER, fMe7)
            }
            assertSafeParse("Med17LogParser trial=$trial") {
                med17Parser.parseLogFile(Med17LogParser.LogType.OPTIMIZER, fMe7)
            }

            val fZeit = File(tempDir, "fuzz_zeit_$trial.csv").apply { writeBytes(mutateBytes(zeitLogBytes, trial)) }
            assertSafeParse("LogDetector(Zeit) trial=$trial") {
                val facts = LogDetector.inspect(fZeit)
                facts.durationSeconds?.let { assertTrue(it.isFinite(), "LogDetector leaked non-finite duration: $it") }
            }
        }
    }

    private fun indexOf(haystack: ByteArray, needle: ByteArray): Int {
        outer@ for (i in 0..haystack.size - needle.size) {
            for (j in needle.indices) if (haystack[i + j] != needle[j]) continue@outer
            return i
        }
        return -1
    }
}
