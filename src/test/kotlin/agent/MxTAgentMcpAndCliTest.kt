package agent

import cli.runCli
import data.model.EcuPlatform
import data.project.CarDefinitions
import data.project.ProjectStore
import domain.model.logplotter.VehicleDynoProfile
import kotlinx.serialization.json.*
import org.junit.jupiter.api.io.TempDir
import support.PrivateTestData
import support.RequiresPrivateTestData
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.nio.charset.StandardCharsets
import java.nio.file.Path
import kotlin.math.PI
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class MxTAgentMcpAndCliTest {

    private val json = Json { ignoreUnknownKeys = true }

    private fun fixtureFile(relPath: String): File {
        val f = File(System.getProperty("user.dir"), relPath)
        assertTrue(f.isFile, "Expected bundled fixture at ${f.absolutePath}")
        return f
    }

    /** Sends one MCP `tools/call` JSON-RPC 2.0 request and parses the returned tool JSON payload. */
    private fun mcpCallTool(
        server: MxTMcpServer,
        id: Int,
        toolName: String,
        args: JsonObject = buildJsonObject {},
    ): JsonObject {
        val req = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", id)
            put("method", "tools/call")
            putJsonObject("params") {
                put("name", toolName)
                put("arguments", args)
            }
        }
        val rawReply = server.handleMessage(json.encodeToString(JsonObject.serializer(), req))
        assertNotNull(rawReply, "Expected JSON-RPC reply for tool $toolName")
        val envelope = json.parseToJsonElement(rawReply).jsonObject
        assertEquals("2.0", envelope["jsonrpc"]?.jsonPrimitive?.content)
        assertEquals(id, envelope["id"]?.jsonPrimitive?.int)
        assertTrue("error" !in envelope, "Unexpected JSON-RPC protocol error: $envelope")
        val result = envelope["result"]!!.jsonObject
        val text = result["content"]!!.jsonArray.first().jsonObject["text"]!!.jsonPrimitive.content
        return json.parseToJsonElement(text).jsonObject
    }

    @Test
    fun `MCP stdio JSON-RPC protocol handles handshake, 13 tools, 4 resources, 3 prompts, and error codes cleanly`(@TempDir tempDir: Path) {
        val engine = MxTAgentEngine(storeRoot = File(tempDir.toFile(), "store"))
        val server = MxTMcpServer(engine)

        val requests = listOf(
            """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2024-11-05","capabilities":{},"clientInfo":{"name":"test-client","version":"1.0"}}}""",
            """{"jsonrpc":"2.0","method":"notifications/initialized"}""",
            """{"jsonrpc":"2.0","id":2,"method":"ping"}""",
            """{"jsonrpc":"2.0","id":3,"method":"tools/list"}""",
            """{"jsonrpc":"2.0","id":4,"method":"resources/list"}""",
            """{"jsonrpc":"2.0","id":5,"method":"resources/read","params":{"uri":"mxt://cars"}}""",
            """{"jsonrpc":"2.0","id":6,"method":"resources/read","params":{"uri":"mxt://session/status"}}""",
            """{"jsonrpc":"2.0","id":7,"method":"prompts/list"}""",
            """{"jsonrpc":"2.0","id":8,"method":"prompts/get","params":{"name":"tune-me7-workflow","arguments":{"goal":"Stage 3 2.7T"}}}""",
            """{"jsonrpc":"2.0","id":9,"method":"nonexistent/method"}""",
            """not valid json at all""",
        ).joinToString("\n") + "\n"

        val outBytes = ByteArrayOutputStream()
        server.serve(ByteArrayInputStream(requests.toByteArray(StandardCharsets.UTF_8)), outBytes)

        val lines = outBytes.toString(StandardCharsets.UTF_8)
            .lines()
            .filter { it.isNotBlank() }

        // 11 input lines minus 1 notification = exactly 10 JSON-RPC responses, zero stray stdout lines!
        assertEquals(10, lines.size, "Expected exactly 10 JSON-RPC response lines, got:\n${lines.joinToString("\n")}")

        val replies = lines.map { json.parseToJsonElement(it).jsonObject }
        // 1. initialize
        val initRes = replies[0]["result"]!!.jsonObject
        assertEquals("2024-11-05", initRes["protocolVersion"]?.jsonPrimitive?.content)
        assertEquals(MxTMcpServer.SERVER_NAME, initRes["serverInfo"]!!.jsonObject["name"]?.jsonPrimitive?.content)

        // 2. ping (id=2)
        assertEquals(2, replies[1]["id"]?.jsonPrimitive?.int)
        assertTrue("result" in replies[1])

        // 3. tools/list -> all 14 tools with valid inputSchema
        val tools = replies[2]["result"]!!.jsonObject["tools"]!!.jsonArray
        assertEquals(14, tools.size, "Expected 14 MCP tools")
        val toolNames = tools.map { it.jsonObject["name"]!!.jsonPrimitive.content }.toSet()
        assertTrue("mxt_status" in toolNames)
        assertTrue("mxt_project" in toolNames)
        assertTrue("mxt_dyno" in toolNames)
        assertTrue("mxt_aggregate_sets" in toolNames)
        assertTrue("mxt_calibrate_me7" in toolNames)
        assertTrue("mxt_calibrate_med17" in toolNames)
        assertTrue("mxt_optimize" in toolNames)
        assertTrue("mxt_simulate" in toolNames)
        assertTrue("mxt_write_map" in toolNames)
        assertTrue("mxt_checksum" in toolNames)
        tools.forEach { t ->
            assertEquals("object", t.jsonObject["inputSchema"]!!.jsonObject["type"]?.jsonPrimitive?.content)
        }

        // 4. resources/list -> 4 resources
        val resources = replies[3]["result"]!!.jsonObject["resources"]!!.jsonArray
        assertEquals(4, resources.size)
        // 5-6. resources/read
        assertEquals("mxt://cars", replies[4]["result"]!!.jsonObject["contents"]!!.jsonArray.first().jsonObject["uri"]?.jsonPrimitive?.content)
        assertEquals("mxt://session/status", replies[5]["result"]!!.jsonObject["contents"]!!.jsonArray.first().jsonObject["uri"]?.jsonPrimitive?.content)

        // 7-8. prompts/list & prompts/get
        val prompts = replies[6]["result"]!!.jsonObject["prompts"]!!.jsonArray
        assertEquals(3, prompts.size)
        val promptMsgs = replies[7]["result"]!!.jsonObject["messages"]!!.jsonArray
        assertTrue(promptMsgs.isNotEmpty())
        assertTrue(promptMsgs.first().jsonObject["content"]!!.jsonObject["text"]!!.jsonPrimitive.content.contains("Stage 3 2.7T"))

        // 9. unknown method -> -32601
        assertEquals(-32601, replies[8]["error"]!!.jsonObject["code"]?.jsonPrimitive?.int)
        // 10. parse error -> -32700
        assertEquals(-32700, replies[9]["error"]!!.jsonObject["code"]?.jsonPrimitive?.int)
    }

    @Test
    fun `ME7 autonomous agent workflow over MCP enforces draft safety, calibrates maps, simulates plant, diffs, finishes, and exports`(@TempDir tempDir: Path) {
        val storeDir = File(tempDir.toFile(), "mxt-store")
        val workDir = File(tempDir.toFile(), "fixtures").apply { mkdirs() }

        // Copy real bundled ME7 fixtures to temp so repo files are never touched
        val xdfCopy = fixtureFile("example/me7/xdf/8D0907551M-20190711.xdf").copyTo(File(workDir, "8D0907551M-20190711.xdf"))
        val binCopy = fixtureFile("example/me7/bin/8D0907551M-0002.bin").copyTo(File(workDir, "8D0907551M-0002.bin"))
        val logCopy = fixtureFile("example/me7/logs/me7/log_typical_20200922_105012.csv").copyTo(File(workDir, "s4_pull.csv"))
        val originalBytes = binCopy.readBytes()

        // Populate a local MxT project car with R0
        val store = ProjectStore(storeDir)
        val customer = store.addCustomer("Test Tuner")
        val car = store.createCar(
            customerId = customer.id,
            name = "2000 Audi S4 2.7T",
            family = EcuPlatform.ME7,
            stockBin = binCopy,
            definitions = CarDefinitions(xdf = xdfCopy.absolutePath),
            profileName = null,
            partNumber = "8D0907551M",
        )
        val r0Bin = store.revisionBin(car.id, 0)
        assertTrue(r0Bin.isFile)
        val r0BytesBefore = r0Bin.readBytes()

        val engine = MxTAgentEngine(storeRoot = storeDir)
        val server = MxTMcpServer(engine)
        var reqId = 1

        // 1. List cars & open car at R0
        val carsRes = mcpCallTool(server, reqId++, "mxt_project", buildJsonObject { put("action", "list_cars") })
        assertTrue(carsRes["ok"]!!.jsonPrimitive.boolean)
        assertEquals(1, carsRes["cars"]!!.jsonArray.size)

        val openRes = mcpCallTool(server, reqId++, "mxt_project", buildJsonObject {
            put("action", "open_car")
            put("car_name", "2000 Audi S4")
        })
        assertTrue(openRes["ok"]!!.jsonPrimitive.boolean)
        assertTrue(openRes["maps_loaded"]!!.jsonPrimitive.int > 50, "Expected >50 ME7 maps loaded")

        // 2. Safety check: writing directly to R0 MUST be refused with draft_required!
        val refusedWrite = mcpCallTool(server, reqId++, "mxt_calibrate_me7", buildJsonObject {
            put("calculator", "kfmiop")
            put("target_map_mbar", 3000.0)
            put("target_boost_mbar", 2600.0)
            put("apply_to_draft", true)
        })
        val refusedInner = refusedWrite["write_result"]!!.jsonObject
        assertFalse(refusedInner["ok"]!!.jsonPrimitive.boolean)
        assertEquals("draft_required", refusedInner["code"]?.jsonPrimitive?.content)
        assertTrue(r0Bin.readBytes().contentEquals(r0BytesBefore), "R0.bin must NEVER be modified")

        // 3. Create draft R1
        val draftRes = mcpCallTool(server, reqId++, "mxt_project", buildJsonObject { put("action", "create_draft") })
        assertTrue(draftRes["ok"]!!.jsonPrimitive.boolean)
        assertEquals(1, draftRes["draft_number"]!!.jsonPrimitive.int)
        assertEquals(0, draftRes["parent_revision"]!!.jsonPrimitive.int)

        // 4. Load real ME7 log, check limits & Virtual Dyno + custom 60-90 mph ET
        val logRes = mcpCallTool(server, reqId++, "mxt_logs", buildJsonObject {
            put("action", "load")
            putJsonArray("paths") { add(logCopy.absolutePath) }
        })
        assertTrue(logRes["ok"]!!.jsonPrimitive.boolean)
        assertEquals(1, logRes["ecu_logs_loaded"]!!.jsonPrimitive.int)

        val limitsRes = mcpCallTool(server, reqId++, "mxt_logs", buildJsonObject { put("action", "limits") })
        assertTrue(limitsRes["ok"]!!.jsonPrimitive.boolean)
        assertNotNull(limitsRes["mechanical_limits"])

        val dynoRes = mcpCallTool(server, reqId++, "mxt_dyno", buildJsonObject {
            put("vehicle_preset", "B5 S4")
            put("tire_size", "225/45R17")
            put("drivetrain_loss_pct", 20.0)
            put("correction_standard", "UNCORRECTED")
            putJsonArray("et_ranges") {
                addJsonObject { put("label", "4200-6500 RPM"); put("unit", "rpm"); put("start", 4200); put("end", 6500) }
                addJsonObject { put("label", "60-90 mph"); put("unit", "mph"); put("start", 60); put("end", 90) }
            }
        })
        assertTrue(dynoRes["ok"]!!.jsonPrimitive.boolean)
        val pulls = dynoRes["pulls"]!!.jsonArray
        assertTrue(pulls.isNotEmpty(), "Expected WOT pull detected from bundled ME7 log")
        val firstPull = pulls.first().jsonObject
        val peakWhp = firstPull["peak_whp"]!!.jsonPrimitive.double
        val peakCrank = firstPull["peak_crank_hp"]!!.jsonPrimitive.double
        assertTrue(peakWhp > 150.0, "Expected plausible WHP from S4 pull, got $peakWhp")
        assertTrue(peakCrank > peakWhp * 1.2, "Expected crank HP > wheel HP with 20% drivetrain loss")

        // 5. Run ME7 calibrators: KRKTE, MAP 5120, Protection audit, KFMIOP dry-run + apply-to-draft, KFMIRL apply-to-draft
        val krkteRes = mcpCallTool(server, reqId++, "mxt_calibrate_me7", buildJsonObject {
            put("calculator", "krkte")
            put("displacement_cc", 2671.0)
            put("cylinders", 6)
            put("injector_cc", 630.0)
            put("stoich_afr", 14.7)
        })
        assertTrue(krkteRes["ok"]!!.jsonPrimitive.boolean)
        val krkteVal = krkteRes["calculated_krkte"]!!.jsonPrimitive.double
        assertTrue(krkteVal in 0.03..0.09, "Expected plausible 630cc KRKTE, got $krkteVal")

        val map5120Res = mcpCallTool(server, reqId++, "mxt_calibrate_me7", buildJsonObject {
            put("calculator", "map_5120")
            put("v1", 0.4)
            put("p1_hpa", 200.0)
            put("v2", 4.65)
            put("p2_hpa", 4000.0)
            put("hack_5120", true)
        })
        assertTrue(map5120Res["ok"]!!.jsonPrimitive.boolean)
        val physGrad = map5120Res["physical_dslgrad_hpa_v"]!!.jsonPrimitive.double
        val ecuGrad = map5120Res["ecu_dslgrad"]!!.jsonPrimitive.double
        assertEquals(physGrad / 2.0, ecuGrad, 0.01, "5120-hack ECU DSLGRAD must be half of physical slope")

        // Dry-run KFMIOP rescale — must validate round-trip & report shared-axis siblings without writing!
        val kfmiopDry = mcpCallTool(server, reqId++, "mxt_calibrate_me7", buildJsonObject {
            put("calculator", "kfmiop")
            put("target_map_mbar", 3000.0)
            put("target_boost_mbar", 2600.0)
            put("dry_run", true)
        })
        assertTrue(kfmiopDry["ok"]!!.jsonPrimitive.boolean)
        val dryWrite = kfmiopDry["write_result"]!!.jsonObject
        assertTrue(dryWrite["ok"]!!.jsonPrimitive.boolean)
        assertTrue(dryWrite["dry_run"]!!.jsonPrimitive.boolean)
        assertFalse(dryWrite["written"]!!.jsonPrimitive.boolean)
        assertTrue(dryWrite["round_trip_valid"]!!.jsonPrimitive.boolean)
        val siblings = dryWrite["shared_axis_siblings"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertTrue(siblings.isNotEmpty(), "Rescaling KFMIOP load axis must detect shared-axis siblings (KFZWOP/KFZWOP2/KFMDS)")

        // Apply KFMIOP + shared-axis siblings atomically to draft R1!
        val kfmiopWrite = mcpCallTool(server, reqId++, "mxt_calibrate_me7", buildJsonObject {
            put("calculator", "kfmiop")
            put("target_map_mbar", 3000.0)
            put("target_boost_mbar", 2600.0)
            put("apply_to_draft", true)
        })
        assertTrue(kfmiopWrite["ok"]!!.jsonPrimitive.boolean)
        assertTrue(kfmiopWrite["write_result"]!!.jsonObject["written"]!!.jsonPrimitive.boolean)
        assertTrue(kfmiopWrite["write_result"]!!.jsonObject["bytes_changed"]!!.jsonPrimitive.int > 0)

        // Apply inverse KFMIRL chained from KFMIOP!
        val kfmirlWrite = mcpCallTool(server, reqId++, "mxt_calibrate_me7", buildJsonObject {
            put("calculator", "kfmirl")
            put("apply_to_draft", true)
        })
        assertTrue(kfmirlWrite["ok"]!!.jsonPrimitive.boolean)
        assertTrue(kfmirlWrite["write_result"]!!.jsonObject["written"]!!.jsonPrimitive.boolean)

        // 8-bit KFZW load overflow guard: pushing 8-bit KFZW past 191.25% must refuse cleanly
        val kfzwOverflow = mcpCallTool(server, reqId++, "mxt_calibrate_me7", buildJsonObject {
            put("calculator", "kfzw")
            putJsonArray("new_x_axis") {
                listOf(10.0, 25.0, 45.0, 65.0, 85.0, 105.0, 130.0, 155.0, 180.0, 205.0, 225.0, 245.0).forEach { add(it) }
            }
            put("apply_to_draft", true)
        })
        assertFalse(kfzwOverflow["ok"]!!.jsonPrimitive.boolean, "8-bit KFZW > 191.25% load must be refused")

        // Torque monitor protection audit
        val protRes = mcpCallTool(server, reqId++, "mxt_calibrate_me7", buildJsonObject { put("calculator", "protection") })
        assertTrue(protRes["ok"]!!.jsonPrimitive.boolean)

        // 6. Run 6-phase optimizer
        val optRes = mcpCallTool(server, reqId++, "mxt_optimize", buildJsonObject { put("dry_run", true) })
        assertTrue(optRes["ok"]!!.jsonPrimitive.boolean, "mxt_optimize failed: $optRes")
        assertTrue(optRes["wot_samples"]!!.jsonPrimitive.int > 0, "optRes=$optRes")

        // 7. Run 50 Hz Closed-Loop Plant Simulator comparing Base R0 vs Draft R1, plus Static & PID simulators
        val plantRes = mcpCallTool(server, reqId++, "mxt_simulate", buildJsonObject { put("mode", "plant") })
        assertTrue(plantRes["ok"]!!.jsonPrimitive.boolean)
        assertTrue(plantRes["changed_maps_count"]!!.jsonPrimitive.int >= 2)
        assertNotNull(plantRes["base"])
        assertNotNull(plantRes["candidate"])

        val staticRes = mcpCallTool(server, reqId++, "mxt_simulate", buildJsonObject {
            put("mode", "static"); put("rpm", 5500.0); put("load", 180.0)
        })
        assertTrue(staticRes["ok"]!!.jsonPrimitive.boolean)
        assertTrue(staticRes["pssol_mbar"]!!.jsonPrimitive.double > 1500.0)

        val pidRes = mcpCallTool(server, reqId++, "mxt_simulate", buildJsonObject {
            put("mode", "pid"); put("target_mbar", 2300.0); put("rpm", 4000.0)
        })
        assertTrue(pidRes["ok"]!!.jsonPrimitive.boolean)

        // 8. Diff draft — bytes changed > 0, R0.bin untouched!
        val diffRes = mcpCallTool(server, reqId++, "mxt_project", buildJsonObject { put("action", "diff_draft") })
        assertTrue(diffRes["ok"]!!.jsonPrimitive.boolean)
        assertTrue(diffRes["changed_bytes"]!!.jsonPrimitive.int > 0)
        assertTrue(diffRes["changed_maps_count"]!!.jsonPrimitive.int >= 2)
        assertTrue(r0Bin.readBytes().contentEquals(r0BytesBefore), "R0.bin must remain byte-for-byte untouched")
        assertTrue(binCopy.readBytes().contentEquals(originalBytes), "Original imported BIN must remain untouched")

        // 9. Export map CSV & finish draft to R1
        val csvOut = File(tempDir.toFile(), "kfmiop_export.csv")
        val expRes = mcpCallTool(server, reqId++, "mxt_export", buildJsonObject {
            put("kind", "map_csv")
            put("map_name", "KFMIOP")
            put("output_path", csvOut.absolutePath)
        })
        assertTrue(expRes["ok"]!!.jsonPrimitive.boolean)
        assertTrue(csvOut.isFile && csvOut.length() > 50)

        val finishRes = mcpCallTool(server, reqId++, "mxt_project", buildJsonObject {
            put("action", "finish_draft")
            put("name", "Stage 3 Agent Draft")
        })
        assertTrue(finishRes["ok"]!!.jsonPrimitive.boolean)
        assertEquals(1, finishRes["revision_number"]!!.jsonPrimitive.int)
        val r1Bin = File(finishRes["bin_path"]!!.jsonPrimitive.content)
        assertTrue(r1Bin.isFile)
        assertFalse(r1Bin.readBytes().contentEquals(r0BytesBefore), "Finished R1.bin must contain the draft changes")
    }

    @Test
    fun `Aggregate Sets compares 2_7T vs 2_8T cohorts over MCP with SAE J1349 toggle, custom 60-90 mph ET, and Welch p-value`(@TempDir tempDir: Path) {
        val dir27t = File(tempDir.toFile(), "cohort_27t").apply { mkdirs() }
        val dir28t = File(tempDir.toFile(), "cohort_28t").apply { mkdirs() }
        val baseProfile = VehicleDynoProfile.B5_S4

        listOf(410.0, 415.0, 420.0, 424.0, 428.0).forEachIndexed { i, hp ->
            writeAnalyticalPullCsv(dir27t, "27t_$i.csv", baseProfile, hp, baroMbar = 1010.0, ambientTempC = 20.0)
        }
        listOf(482.0, 488.0, 492.0, 496.0, 502.0).forEachIndexed { i, hp ->
            writeAnalyticalPullCsv(dir28t, "28t_$i.csv", baseProfile, hp, baroMbar = 845.0, ambientTempC = 30.0)
        }

        val server = MxTMcpServer(MxTAgentEngine(storeRoot = File(tempDir.toFile(), "store")))

        fun runCohort(std: String): JsonObject = mcpCallTool(server, if (std == "UNCORRECTED") 1 else 2, "mxt_aggregate_sets", buildJsonObject {
            put("vehicle_preset", "B5 S4")
            put("correction_standard", std)
            put("require_logged_data_for_sae", true)
            put("speed_source", "RPM_AND_GEARING")
            put("drivetrain_loss_pct", 20.0)
            putJsonArray("et_ranges") {
                addJsonObject { put("label", "60-90 mph"); put("unit", "mph"); put("start", 60); put("end", 90) }
            }
            putJsonArray("cohorts") {
                addJsonObject { put("name", "2.7T"); putJsonArray("folders") { add(dir27t.absolutePath) } }
                addJsonObject { put("name", "2.8T"); putJsonArray("folders") { add(dir28t.absolutePath) } }
            }
        })

        val uncorr = runCohort("UNCORRECTED")
        assertTrue(uncorr["ok"]!!.jsonPrimitive.boolean)
        val uCohorts = uncorr["cohorts"]!!.jsonArray
        assertEquals(5, uCohorts[0].jsonObject["pulls"]!!.jsonPrimitive.int)
        assertEquals(5, uCohorts[1].jsonObject["pulls"]!!.jsonPrimitive.int)
        val u27Mean = uCohorts[0].jsonObject["peak_whp"]!!.jsonObject["mean"]!!.jsonPrimitive.double
        val u28Mean = uCohorts[1].jsonObject["peak_whp"]!!.jsonObject["mean"]!!.jsonPrimitive.double
        assertTrue(u28Mean > u27Mean + 55.0, "Expected 2.8T uncorrected ($u28Mean) > 2.7T ($u27Mean) + 55 WHP")

        val uCmp = uncorr["comparisons_vs_baseline"]!!.jsonArray.first().jsonObject
        assertTrue(uCmp["whp_statistically_significant"]!!.jsonPrimitive.boolean)
        assertTrue(uCmp["whp_welch_p_value"]!!.jsonPrimitive.double < 0.001)
        val etDelta = uCmp["et_deltas"]!!.jsonObject["60-90 mph"]!!.jsonObject["delta_sec"]!!.jsonPrimitive.double
        assertTrue(etDelta < -0.25, "Expected 2.8T to be >0.25s faster 60-90 mph, delta=$etDelta")

        // Now turn SAE J1349 ON: 2.8T ran at 845 mbar / 30°C altitude so its SAE-corrected mean surges > 560 WHP!
        val sae = runCohort("SAE_J1349")
        assertTrue(sae["ok"]!!.jsonPrimitive.boolean)
        val sCohorts = sae["cohorts"]!!.jsonArray
        assertEquals(5, sCohorts[0].jsonObject["sae_applied_pulls"]!!.jsonPrimitive.int)
        assertEquals(5, sCohorts[1].jsonObject["sae_applied_pulls"]!!.jsonPrimitive.int)
        val s28Mean = sCohorts[1].jsonObject["peak_whp"]!!.jsonObject["mean"]!!.jsonPrimitive.double
        val s28Crank = sCohorts[1].jsonObject["peak_crank_hp"]!!.jsonObject["mean"]!!.jsonPrimitive.double
        assertTrue(s28Mean > 560.0, "Expected 2.8T SAE-corrected WHP > 560, got $s28Mean")
        assertTrue(s28Crank > s28Mean * 1.24, "Expected Crank HP = WHP / 0.80, got crank=$s28Crank vs wheel=$s28Mean")
    }

    @Test
    @RequiresPrivateTestData
    fun `MED17 autonomous agent workflow over MCP runs fuel trim, reverse PFI split write to draft, and 50 Hz plant sim`(@TempDir tempDir: Path) {
        val workDir = File(tempDir.toFile(), "med17").apply { mkdirs() }
        val xdfCopy = PrivateTestData.file("example/med17/404E/404E_normal.xdf").copyTo(File(workDir, "404E_normal.xdf"))
        val binCopy = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin").copyTo(File(workDir, "MED17_1_62_STOCK.bin"))
        val logCopy = PrivateTestData.resource("logs/2025-01-21_16.24.32_log(1).csv").copyTo(File(workDir, "ds1_log.csv"))
        val origBytes = binCopy.readBytes()

        val server = MxTMcpServer(MxTAgentEngine(storeRoot = File(tempDir.toFile(), "store")))
        var id = 1

        // 1. Load standalone MED17 ECU + DS1 log
        val loadRes = mcpCallTool(server, id++, "mxt_load_ecu", buildJsonObject {
            put("definition_path", xdfCopy.absolutePath)
            put("bin_path", binCopy.absolutePath)
            put("platform", "MED17")
        })
        assertTrue(loadRes["ok"]!!.jsonPrimitive.boolean)
        assertEquals("MED17", loadRes["platform"]!!.jsonPrimitive.content)

        // 2. Standalone BIN cannot be overwritten directly — create standalone draft first!
        val draftRes = mcpCallTool(server, id++, "mxt_project", buildJsonObject { put("action", "create_draft") })
        assertTrue(draftRes["ok"]!!.jsonPrimitive.boolean)
        assertEquals("standalone", draftRes["mode"]!!.jsonPrimitive.content)

        val logRes = mcpCallTool(server, id++, "mxt_logs", buildJsonObject {
            put("action", "load")
            putJsonArray("paths") { add(logCopy.absolutePath) }
        })
        assertTrue(logRes["ok"]!!.jsonPrimitive.boolean)

        // 3. Fuel rail health limits
        val limitsRes = mcpCallTool(server, id++, "mxt_logs", buildJsonObject { put("action", "limits") })
        assertTrue(limitsRes["ok"]!!.jsonPrimitive.boolean)
        assertNotNull(limitsRes["fuel_rail_diagnostics"])

        // 4. Dual injection: scale_injector + reverse_pfi_split -> write PFI_SPLIT_WARM to draft!
        val scaleRes = mcpCallTool(server, id++, "mxt_calibrate_med17", buildJsonObject {
            put("calculator", "dual_injection")
            put("sub_action", "scale_injector")
            put("old_flow_cc", 240.0)
            put("new_flow_cc", 980.0)
            put("old_pressure_bar", 4.0)
            put("new_pressure_bar", 4.0)
        })
        assertTrue(scaleRes["ok"]!!.jsonPrimitive.boolean)
        assertEquals(240.0 / 980.0, scaleRes["scale_factor"]!!.jsonPrimitive.double, 0.002)

        val pfiRes = mcpCallTool(server, id++, "mxt_calibrate_med17", buildJsonObject {
            put("calculator", "dual_injection")
            put("sub_action", "reverse_pfi_split")
            put("krkte_pfi", 0.032)
            put("krkte_gdi", 0.015)
            put("target_di_ms", 4.8)
            put("apply_to_draft", true)
        })
        assertTrue(pfiRes["ok"]!!.jsonPrimitive.boolean)
        assertNotNull(pfiRes["pfi_warm_map_found"]?.jsonPrimitive?.contentOrNull)
        val pfiWrite = pfiRes["write_result"]!!.jsonObject
        assertTrue(pfiWrite["written"]!!.jsonPrimitive.boolean)
        assertTrue(pfiWrite["bytes_changed"]!!.jsonPrimitive.int > 0)

        // 5. Fuel trim dry-run on DS1 log
        val ftRes = mcpCallTool(server, id++, "mxt_calibrate_med17", buildJsonObject {
            put("calculator", "fuel_trim")
            put("dry_run", true)
            put("max_tables", 3)
        })
        assertTrue(ftRes["ok"]!!.jsonPrimitive.boolean)
        assertTrue(ftRes["rkw_tables_found"]!!.jsonPrimitive.int > 0)

        // 6. 50 Hz Plant Simulation Base vs Draft & verify stock BIN untouched!
        val plantRes = mcpCallTool(server, id++, "mxt_simulate", buildJsonObject { put("mode", "plant") })
        assertTrue(plantRes["ok"]!!.jsonPrimitive.boolean)
        assertTrue(binCopy.readBytes().contentEquals(origBytes), "Original MED17 stock BIN must NEVER be mutated")
    }

    @Test
    fun `Unified MxTCli exposes all MxTAgentEngine commands with isolated CliContext`(@TempDir tempDir: Path) {
        val workDir = File(tempDir.toFile(), "cli").apply { mkdirs() }
        val xdfCopy = fixtureFile("example/me7/xdf/8D0907551M-20190711.xdf").copyTo(File(workDir, "8D0907551M-20190711.xdf"))
        val binCopy = fixtureFile("example/me7/bin/8D0907551M-0002.bin").copyTo(File(workDir, "8D0907551M-0002.bin"))
        val logCopy = fixtureFile("example/me7/logs/me7/log_typical_20190105_094614.csv").copyTo(File(workDir, "pull.csv"))

        val engine = MxTAgentEngine(storeRoot = File(tempDir.toFile(), "store"))

        fun captureCli(vararg cliArgs: String): String {
            val prev = System.out
            val buf = ByteArrayOutputStream()
            System.setOut(PrintStream(buf, true, StandardCharsets.UTF_8))
            try {
                runCli(cliArgs.toList().toTypedArray(), engine)
            } finally {
                System.setOut(prev)
            }
            return buf.toString(StandardCharsets.UTF_8).trim()
        }

        val loadOut = captureCli("load-ecu", xdfCopy.absolutePath, binCopy.absolutePath)
        assertTrue(loadOut.contains("maps loaded"), "Unexpected load-ecu output: $loadOut")

        val mapsRes = json.parseToJsonElement(captureCli("maps", "KFMIOP", "--json")).jsonObject
        assertTrue(mapsRes["ok"]!!.jsonPrimitive.boolean)
        val mapsArr = mapsRes["maps"]!!.jsonArray
        assertTrue(mapsArr.any { it.jsonObject["name"]!!.jsonPrimitive.content.contains("KFMIOP", ignoreCase = true) })

        val krkteJson = json.parseToJsonElement(
            captureCli("calibrate-me7", "krkte", "--displacement", "2703", "--injector", "615", "--json")
        ).jsonObject
        assertTrue(krkteJson["ok"]!!.jsonPrimitive.boolean)
        assertTrue(krkteJson["calculated_krkte"]!!.jsonPrimitive.double > 0.03)

        val simJson = json.parseToJsonElement(captureCli("simulate", "static", "--rpm", "5500", "--load", "180", "--json")).jsonObject
        assertTrue(simJson["ok"]!!.jsonPrimitive.boolean)
        assertEquals(5500.0, simJson["rpm"]!!.jsonPrimitive.double)

        val statusJson = json.parseToJsonElement(captureCli("status", "--json")).jsonObject
        assertTrue(statusJson["ok"]!!.jsonPrimitive.boolean)
        assertTrue(statusJson["maps_loaded"]!!.jsonPrimitive.int > 50)

        val dynoJson = json.parseToJsonElement(
            captureCli("dyno", logCopy.absolutePath, "--preset", "B5 S4", "--et", "60-90mph", "--json")
        ).jsonObject
        assertTrue(dynoJson["ok"]!!.jsonPrimitive.boolean)
        assertTrue(dynoJson["pulls_count"]!!.jsonPrimitive.int >= 1)

        val draftJson = json.parseToJsonElement(captureCli("draft", "create", "--json")).jsonObject
        assertTrue(draftJson["ok"]!!.jsonPrimitive.boolean)
        assertEquals("standalone", draftJson["mode"]!!.jsonPrimitive.content)

        val toolJson = json.parseToJsonElement(captureCli("tool", "mxt_status", "{}", "--json")).jsonObject
        assertTrue(toolJson["ok"]!!.jsonPrimitive.boolean)
        assertTrue(toolJson["is_draft_open"]!!.jsonPrimitive.boolean)
    }

    private fun writeAnalyticalPullCsv(
        dir: File,
        fileName: String,
        profile: VehicleDynoProfile,
        targetWhp: Double,
        baroMbar: Double,
        ambientTempC: Double,
        gear: Int = 3,
    ): File {
        val ratio = profile.totalRatioForGear(gear)!!
        val circM = PI * (profile.tireDiameterMm / 1000.0)
        val totalMass = profile.totalMassKg
        val effMass = totalMass * profile.rotatingInertiaFactor
        val airDensity = (baroMbar * 100.0) / (287.058 * (ambientTempC + 273.15))
        val aeroK = 0.5 * airDensity * profile.dragCoefficientCd * profile.frontalAreaM2
        val rollF = profile.rollingResistanceCrr * totalMass * 9.80665
        val targetWatts = targetWhp * 745.699872
        val dt = 0.05
        var v = (2500.0 / (60.0 * ratio)) * circM

        val csv = File(dir, fileName)
        val sb = StringBuilder()
        sb.appendLine("TimeStamp,nmot,wdkba,pvdks_w,plsol,pus_w,tumg_w,gangi,vfil_w,zwout,dwkrz_1,lamsoni_w")
        sb.appendLine("sec,rpm,%,mbar,mbar,mbar,C,gear,km/h,deg,deg,lambda")
        var t = 0.0
        for (step in 0 until 240) {
            val rpm = (v / circM) * 60.0 * ratio
            if (rpm > 7100.0) break
            val kmh = v * 3.6
            sb.appendLine(
                String.format(
                    java.util.Locale.ROOT,
                    "%.3f,%.1f,99.6,2450.0,2450.0,%.1f,%.1f,%d,%.2f,14.0,0.0,0.82",
                    t, rpm, baroMbar, ambientTempC, gear, kmh
                )
            )
            fun accel(vel: Double): Double {
                val fWheel = targetWatts / vel.coerceAtLeast(1.0)
                return (fWheel - aeroK * vel * vel - rollF) / effMass
            }
            val k1 = accel(v)
            val k2 = accel(v + 0.5 * dt * k1)
            val k3 = accel(v + 0.5 * dt * k2)
            val k4 = accel(v + dt * k3)
            v += (dt / 6.0) * (k1 + 2.0 * k2 + 2.0 * k3 + k4)
            t += dt
        }
        csv.writeText(sb.toString())
        return csv
    }
}
