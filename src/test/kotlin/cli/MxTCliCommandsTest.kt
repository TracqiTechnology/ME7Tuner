package cli

import agent.MxTAgentEngine
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.nio.charset.StandardCharsets

class MxTCliCommandsTest {

    private val json = Json { ignoreUnknownKeys = true }

    private fun capture(engine: MxTAgentEngine, vararg args: String): String {
        val prev = System.out
        val buf = ByteArrayOutputStream()
        System.setOut(PrintStream(buf, true, StandardCharsets.UTF_8))
        try {
            runCli(args.toList().toTypedArray(), engine)
        } finally {
            System.setOut(prev)
        }
        return buf.toString(StandardCharsets.UTF_8).trim()
    }

    @Test
    fun `CliContext instances stay completely isolated across separate engines`(@TempDir dir: File) {
        val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf").copyTo(File(dir, "def.xdf"))
        val bin = File("example/me7/bin/8D0907551M-0002.bin").copyTo(File(dir, "stock.bin"))

        val engineA = MxTAgentEngine(storeRoot = File(dir, "storeA"))
        val engineB = MxTAgentEngine(storeRoot = File(dir, "storeB"))
        try {
            val loadA = json.parseToJsonElement(capture(engineA, "load-ecu", xdf.absolutePath, bin.absolutePath, "--json")).jsonObject
            assertTrue(loadA["ok"]!!.jsonPrimitive.boolean)
            assertTrue(loadA["maps_parsed"]!!.jsonPrimitive.int > 50)

            val statusB = json.parseToJsonElement(capture(engineB, "status", "--json")).jsonObject
            assertTrue(statusB["ok"]!!.jsonPrimitive.boolean)
            assertEquals(0, statusB["maps_loaded"]!!.jsonPrimitive.int, "Engine B must not inherit Engine A's loaded maps")
            assertFalse(statusB["is_draft_open"]!!.jsonPrimitive.boolean)
        } finally {
            engineA.close()
            engineB.close()
        }
    }

    @Test
    fun `batch, inspect, write-map dry-run, export, and checksum commands route through MxTAgentEngine`(@TempDir dir: File) {
        val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf").copyTo(File(dir, "def.xdf"))
        val bin = File("example/me7/bin/8D0907551M-0002.bin").copyTo(File(dir, "stock.bin"))
        val csvOut = File(dir, "kfmiop.csv")
        val script = File(dir, "session.mxt").apply {
            writeText(
                """
                # Sample headless session script
                load-ecu "${xdf.absolutePath}" "${bin.absolutePath}" --draft
                export map_csv "${csvOut.absolutePath}" --map KFMIOP
                """.trimIndent()
            )
        }

        val engine = MxTAgentEngine(storeRoot = File(dir, "store"))
        try {
            val batchOut = capture(engine, "batch", script.absolutePath)
            assertTrue(batchOut.contains("maps loaded"), "Expected load-ecu line in batch output: $batchOut")
            assertTrue(csvOut.isFile && csvOut.length() > 50, "Expected batch export map_csv to write CSV")

            val inspectRes = json.parseToJsonElement(
                capture(engine, "inspect", "lookup", "KFMIOP", "--x", "100", "--y", "3000", "--json")
            ).jsonObject
            assertTrue(inspectRes["ok"]!!.jsonPrimitive.boolean)

            val writeDry = json.parseToJsonElement(
                capture(engine, "write-map", "KRKTE", "--scale", "1.0", "--dry-run", "--json")
            ).jsonObject
            assertTrue(writeDry["ok"]!!.jsonPrimitive.boolean)
            assertTrue(writeDry["dry_run"]!!.jsonPrimitive.boolean)
            assertFalse(writeDry["written"]!!.jsonPrimitive.boolean)

            val csRes = json.parseToJsonElement(
                capture(engine, "checksum", "verify", bin.absolutePath, "--json")
            ).jsonObject
            assertTrue(csRes["ok"]!!.jsonPrimitive.boolean)
            assertTrue(csRes["supported"]!!.jsonPrimitive.boolean)

            val helpText = capture(engine, "help")
            assertTrue(helpText.contains("calibrate-me7") && helpText.contains("calibrate-med17"))
        } finally {
            engine.close()
        }
    }

    @Test
    fun `boolean flags before positional args never swallow file paths or map names`(@TempDir dir: File) {
        val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf").copyTo(File(dir, "def.xdf"))
        val bin = File("example/me7/bin/8D0907551M-0002.bin").copyTo(File(dir, "stock.bin"))
        val engine = MxTAgentEngine(storeRoot = File(dir, "store"))
        try {
            val loaded = json.parseToJsonElement(
                capture(engine, "load-ecu", "--5120", "--draft", xdf.absolutePath, bin.absolutePath, "--json")
            ).jsonObject
            assertTrue(loaded["ok"]!!.jsonPrimitive.boolean, "load-ecu with leading --5120 --draft failed: $loaded")
            assertTrue(loaded["hack_5120"]!!.jsonPrimitive.boolean)

            val mapRes = json.parseToJsonElement(
                capture(engine, "map", "--no-values", "KRKTE", "--json")
            ).jsonObject
            assertTrue(mapRes["ok"]!!.jsonPrimitive.boolean, "map --no-values KRKTE failed: $mapRes")

            val writeRes = json.parseToJsonElement(
                capture(engine, "write-map", "--dry-run", "KRKTE", "--scale", "1.0", "--json")
            ).jsonObject
            assertTrue(writeRes["ok"]!!.jsonPrimitive.boolean, "write-map --dry-run KRKTE failed: $writeRes")
            assertTrue(writeRes["dry_run"]!!.jsonPrimitive.boolean)

            val mapsRes = json.parseToJsonElement(capture(engine, "maps", "KFZW", "--limit", "5", "--json")).jsonObject
            assertTrue(mapsRes["ok"]!!.jsonPrimitive.boolean)

            val simRes = json.parseToJsonElement(capture(engine, "simulate", "static", "--rpm", "4500", "--load", "180", "--json")).jsonObject
            assertTrue(simRes["ok"]!!.jsonPrimitive.boolean)

            val toolRes = json.parseToJsonElement(capture(engine, "tool", "mxt_status", "{}", "--json")).jsonObject
            assertTrue(toolRes["ok"]!!.jsonPrimitive.boolean)

            val unkRes = json.parseToJsonElement(capture(engine, "totally-unknown-cmd", "--json")).jsonObject
            assertFalse(unkRes["ok"]!!.jsonPrimitive.boolean)

            // M31: cmdDyno leading boolean flag (--curves) must not swallow the positional log path.
            val logCopy = File("example/me7/logs/me7/log_typical_20200825_141742.csv").copyTo(File(dir, "dyno_log.csv"))
            val dynoRes = json.parseToJsonElement(
                capture(engine, "dyno", "--curves", logCopy.absolutePath, "--json")
            ).jsonObject
            assertTrue(
                dynoRes["ok"]!!.jsonPrimitive.boolean || !(dynoRes["error"]?.jsonPrimitive?.content.orEmpty().contains("No logs", ignoreCase = true)),
                "dyno --curves <log> must pass log path positionally rather than swallowing it as --curves value, got: $dynoRes"
            )
        } finally {
            engine.close()
        }
    }

    @Test
    fun `tokenize preserves quoted spaces inside flag values, main --json enters REPL, and runCli honors --store=`(@TempDir dir: File) {
        // 9D: tokenize --flag="quoted space"
        val toks = CliContext.tokenize("""load-ecu --def="/tmp/my dir/a.xdf" '/tmp/b dir/c.bin'""")
        assertEquals(
            listOf("load-ecu", "--def=/tmp/my dir/a.xdf", "/tmp/b dir/c.bin"),
            toks.toList(),
            "tokenize must keep --flag=\"quoted space\" as one token without embedded quotes"
        )

        // 9C: runCli honors --store= without touching default ProjectStore.appDataDir()
        val isolatedStore = File(dir, "custom-store")
        val seededStore = data.project.ProjectStore(isolatedStore)
        val seededCust = seededStore.addCustomer("CliTestOwner")
        seededStore.createCarWithoutBin(
            customerId = seededCust.id,
            name = "CLI_STORE_MARKER_CAR",
            family = data.model.EcuPlatform.ME7,
            workingBin = null,
            definitions = data.project.CarDefinitions(),
            profileName = null,
            partNumber = null,
        )
        val prevOut = System.out
        val buf = ByteArrayOutputStream()
        System.setOut(PrintStream(buf, true, StandardCharsets.UTF_8))
        try {
            runCli(arrayOf("--store=${isolatedStore.absolutePath}", "project", "list_cars", "--json"))
        } finally {
            System.setOut(prevOut)
        }
        val listOut = buf.toString(StandardCharsets.UTF_8).trim()
        val listRes = json.parseToJsonElement(listOut).jsonObject
        assertTrue(listRes["ok"]!!.jsonPrimitive.boolean)
        assertTrue(
            listOut.contains("CLI_STORE_MARKER_CAR"),
            "runCli must read cars from the --store= directory instead of default appDataDir, got: $listOut"
        )

        // 9B: main --json enters REPL and processes stdin
        val prevIn = System.`in`
        val replBuf = ByteArrayOutputStream()
        System.setIn("status\nquit\n".byteInputStream(StandardCharsets.UTF_8))
        System.setOut(PrintStream(replBuf, true, StandardCharsets.UTF_8))
        try {
            main(arrayOf("--store=${isolatedStore.absolutePath}", "--json"))
        } finally {
            System.setIn(prevIn)
            System.setOut(prevOut)
        }
        val replOut = replBuf.toString(StandardCharsets.UTF_8).trim()
        assertTrue(replOut.isNotEmpty(), "main --json must enter REPL and process stdin lines instead of exiting immediately")
        val replJson = json.parseToJsonElement(replOut).jsonObject
        assertTrue(replJson["ok"]!!.jsonPrimitive.boolean)
    }
}
