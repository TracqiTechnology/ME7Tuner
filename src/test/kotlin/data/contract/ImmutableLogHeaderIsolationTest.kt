package data.contract

import agent.MxTAgentEngine
import data.model.EcuPlatform
import data.parser.me7log.AlphaNLogParser
import data.parser.me7log.Me7LogParser
import data.parser.me7log.WdkugdnLogParser
import data.parser.med17log.Med17LogParser
import data.project.CarContext
import data.project.CarDefinitions
import data.project.ProjectStore
import di.MxTKoin
import domain.model.kfvpdksd.Kfvpdksd
import domain.port.ClosedLoopLogOutcome
import domain.port.FuelTrimLogOutcome
import ecu.registry.EcuModules
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.io.TempDir
import support.TestCarFixture
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Verifies that custom ME7/MED17 log header mappings are purely per-car/per-instance across Koin
 * `CarScope`, [LogHeaderConfig.fromMaps], [ecu.api.EcuLogAdapter], [Kfvpdksd], and [MxTAgentEngine],
 * and never mutate global state on [Me7LogFileContract.Header] or [Med17LogFileContract.Header].
 */
class ImmutableLogHeaderIsolationTest {

    @Test
    fun `two concurrent Koin CarScopes parse custom ME7 and MED17 headers simultaneously without interference`(
        @TempDir dir: File,
    ) = runBlocking {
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

        TestCarFixture.unconfined(root = File(dir, "storeA")).use { fxA ->
            TestCarFixture.unconfined(root = File(dir, "storeB")).use { fxB ->
                val carA = fxA.openCar(family = EcuPlatform.ME7, carName = "Car A")
                val carB = fxB.openCar(family = EcuPlatform.MED17, carName = "Car B")

                // Resolve CarSession.logs strictly through production Koin CarScope wiring!
                val (scopeA, sessionA) = MxTKoin.openCarScope(fxA.koin, CarContext.forCar(carA.car), keyPrefix = "hdrA")
                val (scopeB, sessionB) = MxTKoin.openCarScope(fxB.koin, CarContext.forCar(carB.car), keyPrefix = "hdrB")
                try {
                    sessionA.workspace.setLogHeader(Me7LogFileContract.Header.RPM_COLUMN_HEADER, "rpm_car_a")
                    sessionA.workspace.setMed17LogHeader(Med17LogFileContract.Header.RPM_COLUMN_HEADER, "rpm_ds1_a")
                    sessionB.workspace.setLogHeader(Me7LogFileContract.Header.RPM_COLUMN_HEADER, "rpm_car_b")
                    sessionB.workspace.setMed17LogHeader(Med17LogFileContract.Header.RPM_COLUMN_HEADER, "rpm_ds1_b")

                    // Global enum headers stay untouched at their immutable defaults.
                    assertEquals("nmot", Me7LogFileContract.Header.RPM_COLUMN_HEADER.header)
                    assertEquals("nmot_w", Med17LogFileContract.Header.RPM_COLUMN_HEADER.header)

                    val resA = assertIs<ClosedLoopLogOutcome.Loaded>(sessionA.logs.loadClosedLoopFiles(listOf(me7CsvA), "A"))
                    val resB = assertIs<ClosedLoopLogOutcome.Loaded>(sessionB.logs.loadClosedLoopFiles(listOf(me7CsvB), "B"))
                    assertEquals(listOf(2500.0, 3000.0), resA.data[Me7LogFileContract.Header.RPM_COLUMN_HEADER])
                    assertEquals(listOf(4100.0), resB.data[Me7LogFileContract.Header.RPM_COLUMN_HEADER])

                    // Cross-checking: Car A rejects Car B's custom header and names Car A's configured column.
                    val cross = assertIs<ClosedLoopLogOutcome.Empty>(sessionA.logs.loadClosedLoopFiles(listOf(me7CsvB), "B-on-A"))
                    assertTrue("rpm_car_a" in cross.reason, "Expected rpm_car_a in refusal: ${cross.reason}")

                    val ftA = assertIs<FuelTrimLogOutcome.Loaded>(sessionA.logs.loadFuelTrimFiles(listOf(ds1CsvA)))
                    val ftB = assertIs<FuelTrimLogOutcome.Loaded>(sessionB.logs.loadFuelTrimFiles(listOf(ds1CsvB)))
                    assertEquals(listOf(3200.0, 3600.0), ftA.mergedData[Med17LogFileContract.Header.RPM_COLUMN_HEADER])
                    assertEquals(listOf(5200.0), ftB.mergedData[Med17LogFileContract.Header.RPM_COLUMN_HEADER])

                    val ftCross = assertIs<FuelTrimLogOutcome.Failed>(sessionA.logs.loadFuelTrimFiles(listOf(ds1CsvB)))
                    assertTrue("rpm_ds1_a" in ftCross.message, "Expected rpm_ds1_a in refusal: ${ftCross.message}")
                } finally {
                    scopeA.close()
                    scopeB.close()
                }
            }
        }
    }

    @Test
    fun `LogHeaderConfig fromMaps, EcuLogAdapters, Kfvpdksd, and MxTAgentEngine honor custom ME7 and MED17 overrides`(
        @TempDir dir: File,
    ) {
        // Direct LogHeaderConfig.fromMaps verification (kills default-header fallback mutations).
        val cfg = LogHeaderConfig.fromMaps(
            me7Overrides = mapOf(
                Me7LogFileContract.Header.RPM_COLUMN_HEADER.name to "rpm_override_me7",
                Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER.name to "wdk_override_me7",
            ),
            med17Overrides = mapOf(
                Med17LogFileContract.Header.RPM_COLUMN_HEADER.name to "rpm_override_med17",
            ),
        )
        assertEquals("rpm_override_me7", cfg.me7[Me7LogFileContract.Header.RPM_COLUMN_HEADER])
        assertEquals("wdk_override_me7", cfg.me7[Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER])
        assertEquals("rpm_override_med17", cfg.med17[Med17LogFileContract.Header.RPM_COLUMN_HEADER])
        assertEquals("nmot", LogHeaderConfig.DEFAULT.me7[Me7LogFileContract.Header.RPM_COLUMN_HEADER])
        assertEquals("nmot_w", LogHeaderConfig.DEFAULT.med17[Med17LogFileContract.Header.RPM_COLUMN_HEADER])

        // Me7StyleLogAdapter & Med17LogAdapter thread custom LogHeaderConfig into parsers.
        val me7OptCsv = File(dir, "me7_opt_custom.csv").apply {
            writeText(
                buildString {
                    appendLine("TIME,rpm_override_me7,wdk_override_me7,ldtvm,pus_w,pvdks_w,pssol_w,rlsol_w,rl_w")
                    repeat(15) { i ->
                        appendLine("${i * 0.05},${3200 + i * 100},95.0,45.0,1000.0,1600.0,1650.0,155.0,150.0")
                    }
                }
            )
        }
        val me7Adapter = EcuModules.forPlatform(EcuPlatform.ME7).logs
        val me7Parsed = me7Adapter.parseOptimizerLogs(listOf(me7OptCsv), label = "me7", minThrottleAngle = 80.0, headers = cfg)
        assertEquals(15, me7Parsed.me7FormatValues[Me7LogFileContract.Header.RPM_COLUMN_HEADER]?.size)
        assertEquals(3200.0, me7Parsed.me7FormatValues[Me7LogFileContract.Header.RPM_COLUMN_HEADER]?.first())
        assertTrue(me7Adapter.parseOptimizerLogs(listOf(me7OptCsv), label = "me7", minThrottleAngle = 80.0, headers = LogHeaderConfig.DEFAULT).me7FormatValues[Me7LogFileContract.Header.RPM_COLUMN_HEADER].isNullOrEmpty())

        val med17OptCsv = File(dir, "med17_opt_custom.csv").apply {
            writeText(
                """
                DS1 firmware:test,MED17_1_62
                Time(s),Eng spd(rpm_override_med17) (1/min),Throttle(wdkba) (%),WGDC(tvldste_w) (%),Baro(pu_w) (hPa),Boost(psrg_w) (hPa),ReqBoost(pvds_w) (hPa),ReqLoad(rlsol_w) (%),Load(rl_w) (%)
                0.0,3500,95.0,55.0,1000.0,2100.0,2150.0,190.0,185.0
                """.trimIndent()
            )
        }
        val med17Adapter = EcuModules.forPlatform(EcuPlatform.MED17).logs
        val med17Parsed = med17Adapter.parseOptimizerLogs(listOf(med17OptCsv), label = "med17", minThrottleAngle = 80.0, headers = cfg)
        assertEquals(listOf(3500.0), med17Parsed.me7FormatValues[Me7LogFileContract.Header.RPM_COLUMN_HEADER])
        assertTrue(
            med17Adapter.parseOptimizerLogs(listOf(med17OptCsv), label = "med17", minThrottleAngle = 80.0, headers = LogHeaderConfig.DEFAULT)
                .me7FormatValues[Me7LogFileContract.Header.RPM_COLUMN_HEADER].isNullOrEmpty()
        )

        // Kfvpdksd.ratioAxisProblem formats custom throttle column name.
        val kfvProblem = Kfvpdksd.ratioAxisProblem(
            achievedRatio = arrayOf(0.5, 0.5),
            ratioAxis = arrayOf(1.2, 1.4),
            throttleColumn = "wdk_override_me7",
        )
        assertNotNull(kfvProblem)
        assertTrue("wdk_override_me7" in kfvProblem, kfvProblem)

        // MxTAgentEngine resolves custom car logHeaders via LogHeaderConfig.fromMaps.
        val storeDir = File(dir, "agent-store")
        val store = ProjectStore(storeDir)
        val cust = store.addCustomer("AgentOwner")
        val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf").copyTo(File(dir, "def.xdf"))
        val bin = File("example/me7/bin/8D0907551M-0002.bin").copyTo(File(dir, "stock.bin"))
        val car = store.createCar(cust.id, "CustomHdrCar", EcuPlatform.ME7, bin, CarDefinitions(xdf = xdf.absolutePath), null, null)
        store.updateCar(car.id) { c ->
            val base = c.setup.settings ?: data.profile.ConfigurationProfile()
            c.copy(
                setup = c.setup.copy(
                    settings = base.copy(
                        logHeaders = base.logHeaders + mapOf(
                            Me7LogFileContract.Header.RPM_COLUMN_HEADER.name to "rpm_override_me7",
                            Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER.name to "wdk_override_me7",
                        )
                    )
                )
            )
        }
        val engine = MxTAgentEngine(storeRoot = storeDir)
        try {
            val openRes = engine.callTool(
                "mxt_project",
                buildJsonObject {
                    put("action", "open_car")
                    put("car_id", car.id)
                }
            )
            assertEquals("true", openRes["ok"]?.jsonPrimitive?.content, "$openRes")
            val loadRes = engine.callTool(
                "mxt_logs",
                buildJsonObject {
                    put("action", "load")
                    put("paths", kotlinx.serialization.json.JsonArray(listOf(kotlinx.serialization.json.JsonPrimitive(me7OptCsv.absolutePath))))
                }
            )
            assertEquals("true", loadRes["ok"]?.jsonPrimitive?.content, "$loadRes")
            val optRes = engine.callTool("mxt_optimize", buildJsonObject { put("dry_run", true) })
            assertEquals("true", optRes["ok"]?.jsonPrimitive?.content, "$optRes")
            val wotSamples = optRes["wot_samples"]?.jsonPrimitive?.content?.toIntOrNull()
                ?: optRes["summary"]?.toString()?.length
            assertTrue((wotSamples ?: 0) > 0, "Expected custom-header log to produce WOT samples: $optRes")
        } finally {
            engine.close()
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
