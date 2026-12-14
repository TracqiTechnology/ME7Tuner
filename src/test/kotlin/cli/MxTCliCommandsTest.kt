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
}
