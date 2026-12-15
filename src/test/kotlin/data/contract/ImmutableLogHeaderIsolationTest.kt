package data.contract

import data.adapter.ParserLogSessionRepository
import data.model.EcuPlatform
import data.parser.me7log.AlphaNLogParser
import data.parser.me7log.Me7LogParser
import data.parser.me7log.WdkugdnLogParser
import data.parser.med17log.Med17LogParser
import domain.port.ClosedLoopLogOutcome
import domain.port.DefaultDispatcherProvider
import domain.port.FuelTrimLogOutcome
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.io.TempDir
import support.TestCarFixture
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Verifies that custom ME7/MED17 log header mappings are purely per-car/per-instance and never
 * mutate global state on [Me7LogFileContract.Header] or [Med17LogFileContract.Header].
 */
class ImmutableLogHeaderIsolationTest {

    @Test
    fun `two concurrent cars parse custom ME7 and MED17 headers simultaneously without interference`(@TempDir dir: File) =
        runBlocking {
            val me7CsvA = File(dir, "carA_me7.csv").apply {
                writeText(
                    """
                    TIME,rpm_car_a,fr_w,fra_w,uhfm_w,wdkba,B_lr,rl_w
                    0.0,2500,1.02,1.01,2.1,25.0,1.0,55.0
                    0.1,3000,0.98,1.00,2.4,30.0,1.0,62.0
                    """.trimIndent()
                )
            }
            val me7CsvB = File(dir, "carB_me7.csv").apply {
                writeText(
                    """
                    TIME,rpm_car_b,fr_w,fra_w,uhfm_w,wdkba,B_lr,rl_w
                    0.0,4100,1.00,1.00,3.1,45.0,1.0,85.0
                    """.trimIndent()
                )
            }
            val ds1CsvA = File(dir, "carA_ds1.csv").apply {
                writeText(
                    """
                    DS1 firmware:test,MED17_1_62
                    Time(s),Eng spd(rpm_ds1_a) (1/min),Load rel(rl_w) (%),STFT(frm_w) (-)
                    0.0,3200,70.0,1.03
                    0.1,3600,75.0,1.01
                    """.trimIndent()
                )
            }
            val ds1CsvB = File(dir, "carB_ds1.csv").apply {
                writeText(
                    """
                    DS1 firmware:test,MED17_1_62
                    Time(s),Eng spd(rpm_ds1_b) (1/min),Load rel(rl_w) (%),STFT(frm_w) (-)
                    0.0,5200,90.0,0.99
                    """.trimIndent()
                )
            }

            TestCarFixture.unconfined().use { fxA ->
                TestCarFixture.unconfined().use { fxB ->
                    fxA.openCar(family = EcuPlatform.ME7, carName = "Car A")
                    fxB.openCar(family = EcuPlatform.MED17, carName = "Car B")

                    fxA.workspace.setLogHeader(Me7LogFileContract.Header.RPM_COLUMN_HEADER, "rpm_car_a")
                    fxA.workspace.setMed17LogHeader(Med17LogFileContract.Header.RPM_COLUMN_HEADER, "rpm_ds1_a")
                    fxB.workspace.setLogHeader(Me7LogFileContract.Header.RPM_COLUMN_HEADER, "rpm_car_b")
                    fxB.workspace.setMed17LogHeader(Med17LogFileContract.Header.RPM_COLUMN_HEADER, "rpm_ds1_b")

                    // Global enum headers stay untouched at their immutable defaults.
                    assertEquals("nmot", Me7LogFileContract.Header.RPM_COLUMN_HEADER.header)
                    assertEquals("nmot_w", Med17LogFileContract.Header.RPM_COLUMN_HEADER.header)

                    val logsA = ParserLogSessionRepository(DefaultDispatcherProvider) {
                        val s = fxA.workspace.state.value
                        LogHeaderConfig(s.logHeaders, s.med17LogHeaders)
                    }
                    val logsB = ParserLogSessionRepository(DefaultDispatcherProvider) {
                        val s = fxB.workspace.state.value
                        LogHeaderConfig(s.logHeaders, s.med17LogHeaders)
                    }
                    try {
                        val resA = assertIs<ClosedLoopLogOutcome.Loaded>(logsA.loadClosedLoopFiles(listOf(me7CsvA), "A"))
                        val resB = assertIs<ClosedLoopLogOutcome.Loaded>(logsB.loadClosedLoopFiles(listOf(me7CsvB), "B"))
                        assertEquals(listOf(2500.0, 3000.0), resA.data[Me7LogFileContract.Header.RPM_COLUMN_HEADER])
                        assertEquals(listOf(4100.0), resB.data[Me7LogFileContract.Header.RPM_COLUMN_HEADER])

                        // Cross-checking: Car A rejects Car B's custom header and names Car A's configured column.
                        val cross = assertIs<ClosedLoopLogOutcome.Empty>(logsA.loadClosedLoopFiles(listOf(me7CsvB), "B-on-A"))
                        assertTrue("rpm_car_a" in cross.reason, "Expected rpm_car_a in refusal: ${cross.reason}")

                        val ftA = assertIs<FuelTrimLogOutcome.Loaded>(logsA.loadFuelTrimFiles(listOf(ds1CsvA)))
                        val ftB = assertIs<FuelTrimLogOutcome.Loaded>(logsB.loadFuelTrimFiles(listOf(ds1CsvB)))
                        assertEquals(listOf(3200.0, 3600.0), ftA.mergedData[Med17LogFileContract.Header.RPM_COLUMN_HEADER])
                        assertEquals(listOf(5200.0), ftB.mergedData[Med17LogFileContract.Header.RPM_COLUMN_HEADER])

                        val ftCross = assertIs<FuelTrimLogOutcome.Failed>(logsA.loadFuelTrimFiles(listOf(ds1CsvB)))
                        assertTrue("rpm_ds1_a" in ftCross.message, "Expected rpm_ds1_a in refusal: ${ftCross.message}")
                    } finally {
                        logsA.close()
                        logsB.close()
                    }
                }
            }
        }

    @Test
    fun `AlphaNLogParser, WdkugdnLogParser, Me7LogParser, and Med17LogParser honor explicit immutable header maps`(@TempDir dir: File) {
        val alphaCsv = File(dir, "alphan.csv").apply {
            writeText("rpm_custom,maf_custom,msdk_custom\n3000,120.5,118.0\n")
        }
        val alphaHeaders = Me7LogFileContract.DEFAULT_HEADERS + mapOf(
            Me7LogFileContract.Header.RPM_COLUMN_HEADER to "rpm_custom",
            Me7LogFileContract.Header.MAF_GRAMS_PER_SECOND_HEADER to "maf_custom",
            Me7LogFileContract.Header.THROTTLE_MODEL_AIRFLOW_HEADER to "msdk_custom",
        )
        val alphaParsed = AlphaNLogParser.parseLogFile(alphaCsv, alphaHeaders)
        assertEquals(listOf(3000.0), alphaParsed[Me7LogFileContract.Header.RPM_COLUMN_HEADER])
        assertEquals(listOf(120.5), alphaParsed[Me7LogFileContract.Header.MAF_GRAMS_PER_SECOND_HEADER])
        assertEquals(emptyMap(), AlphaNLogParser.parseLogFile(alphaCsv))

        val wdkCsv = File(dir, "wdk.csv").apply {
            writeText("rpm_x,wdk_x,cam_x\n4000,95,22.5\n")
        }
        val wdkHeaders = Me7LogFileContract.DEFAULT_HEADERS + mapOf(
            Me7LogFileContract.Header.RPM_COLUMN_HEADER to "rpm_x",
            Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER to "wdk_x",
            Me7LogFileContract.Header.INTAKE_CAM_ANGLE_HEADER to "cam_x",
        )
        val wdkParsed = WdkugdnLogParser.parse(listOf(wdkCsv), wdkHeaders)
        assertNull(wdkParsed.refusal)
        assertEquals(22.5, wdkParsed.logs.single().samples.single().cam)
        // Missing cam column error message uses configured header name
        val missingCam = File(dir, "nocam.csv").apply { writeText("rpm_x,wdk_x\n4000,95\n") }
        val excluded = WdkugdnLogParser.parse(listOf(missingCam), wdkHeaders)
        assertTrue("cam_x" in (excluded.excludedNote() ?: ""))

        // Me7LogParser and Med17LogParser format errors using their injected headers
        val badMe7 = File(dir, "bad_me7.csv").apply { writeText("TIME,foo\n0.0,1.0\n") }
        val me7Parser = Me7LogParser(alphaHeaders)
        me7Parser.parseLogFile(Me7LogParser.LogType.KFVPDKSD, badMe7)
        val reason = Me7LogParser.noUsableDataReason("test", me7Parser.filesWithoutColumns, alphaHeaders)
        assertTrue("rpm_custom" in reason, reason)

        val badMed17 = File(dir, "bad_med17.csv").apply { writeText("DS1 firmware:test\nTime(s),foo\n0.0,1.0\n") }
        val med17Headers = Med17LogFileContract.DEFAULT_HEADERS +
            (Med17LogFileContract.Header.RPM_COLUMN_HEADER to "rpm_custom_med17")
        val med17Err = kotlin.runCatching {
            Med17LogParser(med17Headers).parseLogFile(Med17LogParser.LogType.FUEL_TRIM, badMed17)
        }.exceptionOrNull()?.message.orEmpty()
        assertTrue("rpm_custom_med17" in med17Err, med17Err)
    }
}
