package agent

import data.model.EcuPlatform
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.project.Car
import data.project.CarDefinitions
import data.project.ProjectStore
import data.repository.AppProjectController
import domain.math.map.Map3d
import ecu.api.EcuPhysicsModel
import ecu.registry.EcuModules
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class AgentIsolationAndPolicyTddTest {

    @Test
    fun `MxTAgentEngine uses instance-scoped ProjectStore and DraftService without clobbering UI AppProjectController`(@TempDir dir: File) {
        val uiStore = ProjectStore(File(dir, "ui-store"))
        val agentStoreDir = File(dir, "agent-store")
        val bin = File(dir, "stock.bin").apply { writeBytes(ByteArray(256) { it.toByte() }) }
        val xdf = File(dir, "def.xdf").apply { writeText("<XDFFORMAT></XDFFORMAT>") }

        val uiController = AppProjectController(uiStore)
        val uiCustomer = uiController.addCustomer("UI Tuner")
        val uiCar = uiController.createCar(
            customerId = uiCustomer.id,
            name = "UI S4",
            family = EcuPlatform.ME7,
            stockBin = bin,
            definitions = CarDefinitions(xdf = xdf.absolutePath),
            profileName = Car.NO_PROFILE,
            partNumber = null
        )

        // Seed a separate car in the agent's store
        val seedAgentStore = ProjectStore(agentStoreDir)
        val agentCustomer = seedAgentStore.addCustomer("Agent Tuner")
        val agentCar = seedAgentStore.createCar(
            customerId = agentCustomer.id,
            name = "Agent S4",
            family = EcuPlatform.ME7,
            stockBin = bin,
            definitions = CarDefinitions(xdf = xdf.absolutePath),
            profileName = Car.NO_PROFILE,
            partNumber = null
        )

        uiController.openCar(uiCar.id)
        try {
            val engine = MxTAgentEngine(storeRoot = agentStoreDir)
            val listRes = engine.callTool("mxt_project", buildJsonObject { put("action", "list_cars") })
            assertTrue(listRes["ok"]!!.jsonPrimitive.boolean)

            val openRes = engine.callTool("mxt_project", buildJsonObject {
                put("action", "open_car")
                put("car_id", agentCar.id)
            })
            assertTrue(openRes["ok"]!!.jsonPrimitive.boolean)

            val draftRes = engine.callTool("mxt_project", buildJsonObject { put("action", "create_draft") })
            assertTrue(draftRes["ok"]!!.jsonPrimitive.boolean)

            val discardRes = engine.callTool("mxt_project", buildJsonObject { put("action", "discard_draft") })
            assertTrue(discardRes["ok"]!!.jsonPrimitive.boolean)

            assertSame(uiStore, uiController.store, "MxTAgentEngine must never replace the UI controller's ProjectStore")
            assertEquals(uiCar.id, uiController.openCar.value?.id, "MxTAgentEngine must never clear or overwrite UI openCar")
            assertEquals(listOf(uiCar.id), uiStore.cars.value.map { it.id }, "UI store must remain isolated from agent store")
        } finally {
            uiController.close()
        }
    }

    @Test
    fun `MED17 dual_injection reverse_pfi_split targets DS1 map-switched tables via EcuModule writeTargetPolicy`(@TempDir dir: File) {
        val binFile = File(dir, "med17.bin").apply { writeBytes(ByteArray(0x4000)) }
        val engine = MxTAgentEngine(storeRoot = File(dir, "store"))
        engine.platform = EcuPlatform.MED17
        engine.activeBinFile = binFile
        engine.baseBinFile = binFile
        engine.standaloneDraftBin = binFile

        fun pfiTable(name: String, desc: String, addr: Int): Pair<TableDefinition, Map3d> {
            val def = TableDefinition(
                tableName = name,
                tableDescription = desc,
                xAxis = AxisDefinition(id = "x", type = 0x02, address = addr - 0x40, indexCount = 4, sizeBits = 16, rowCount = 1, columnCount = 4, unit = "%", equation = "X * 0.1", varId = "X", axisValues = emptyList()),
                yAxis = AxisDefinition(id = "y", type = 0x02, address = addr - 0x20, indexCount = 4, sizeBits = 16, rowCount = 4, columnCount = 1, unit = "rpm", equation = "X * 1.0", varId = "X", axisValues = emptyList()),
                zAxis = AxisDefinition(id = "z", type = 0x02, address = addr, indexCount = 16, sizeBits = 16, rowCount = 4, columnCount = 4, unit = "%", equation = "X * 0.01", varId = "X", axisValues = emptyList())
            )
            val map = Map3d(
                xAxis = arrayOf(50.0, 100.0, 150.0, 200.0),
                yAxis = arrayOf(2000.0, 3500.0, 5000.0, 6500.0),
                zAxis = Array(4) { Array(4) { 30.0 } }
            )
            return def to map
        }

        val native = pfiTable("PFI_SPLIT_WARM", "InjSys_facPrtnPfiGdiHomNrmWrm_GM", 0x1000)
        val gas0 = pfiTable("PFI share normal op HOM warm Gasoline 0", "DS1 Gas 0", 0x1200)
        val eth0 = pfiTable("PFI share normal op HOM warm Ethanol 0", "DS1 Eth 0", 0x1400)
        engine.tableDefs = listOf(native.first, gas0.first, eth0.first)
        engine.mapList = listOf(native, gas0, eth0)

        val res = engine.callTool("mxt_calibrate_med17", buildJsonObject {
            put("calculator", "dual_injection")
            put("sub_action", "reverse_pfi_split")
            put("dry_run", true)
        })
        assertTrue(res["ok"]!!.jsonPrimitive.boolean, "Expected ok=true, got $res")
        val targetNames = res["pfi_warm_targets"]?.jsonArray?.map { it.jsonPrimitive.content } ?: emptyList()
        assertTrue(
            targetNames.contains("PFI share normal op HOM warm Gasoline 0") &&
                targetNames.contains("PFI share normal op HOM warm Ethanol 0"),
            "MED17 reverse_pfi_split must resolve DS1 map-switched tables via EcuModule.writeTargetPolicy, got: $res"
        )
        val writeRes = res["write_result"]!!.jsonObject
        assertEquals(2, writeRes["tables_checked"]?.jsonPrimitive?.int, "Dry-run must check both DS1 map-switched tables")
    }

    @Test
    fun `MED17 calcKfmiop uses EcuModule physics pressureToLoad with fupsrls and pbrints_mbar`(@TempDir dir: File) {
        val binFile = File(dir, "med17_kfmiop.bin").apply { writeBytes(ByteArray(0x2000)) }
        val engine = MxTAgentEngine(storeRoot = File(dir, "store"))
        engine.platform = EcuPlatform.MED17
        engine.activeBinFile = binFile
        engine.baseBinFile = binFile

        val kfmiopDef = TableDefinition(
            tableName = "KFMIOP",
            tableDescription = "Optimum engine torque",
            xAxis = AxisDefinition(id = "x", type = 0x02, address = 0x100, indexCount = 4, sizeBits = 16, rowCount = 1, columnCount = 4, unit = "%", equation = "X * 0.1", varId = "X", axisValues = emptyList()),
            yAxis = AxisDefinition(id = "y", type = 0x02, address = 0x120, indexCount = 4, sizeBits = 16, rowCount = 4, columnCount = 1, unit = "rpm", equation = "X * 1.0", varId = "X", axisValues = emptyList()),
            zAxis = AxisDefinition(id = "z", type = 0x02, address = 0x140, indexCount = 16, sizeBits = 16, rowCount = 4, columnCount = 4, unit = "%", equation = "X * 0.01", varId = "X", axisValues = emptyList())
        )
        val kfmiopMap = Map3d(
            xAxis = arrayOf(20.0, 80.0, 140.0, 200.0),
            yAxis = arrayOf(1500.0, 3000.0, 4500.0, 6000.0),
            zAxis = Array(4) { r -> Array(4) { c -> 15.0 + c * 20.0 + r * 2.0 } }
        )
        engine.tableDefs = listOf(kfmiopDef)
        engine.mapList = listOf(kfmiopDef to kfmiopMap)

        val res = engine.callTool("mxt_calibrate_med17", buildJsonObject {
            put("calculator", "kfmiop")
            put("target_map_mbar", 2800.0)
            put("fupsrls", 0.115)
            put("pbrints_mbar", 70.0)
        })
        assertTrue(res["ok"]!!.jsonPrimitive.boolean, "Expected ok=true, got $res")

        val expectedLoad = EcuModules.forPlatform(EcuPlatform.MED17).physics.pressureToLoad(
            pressureMbar = 2800.0,
            params = EcuPhysicsModel.LoadPressureParams(
                fupsrls = 0.115,
                pbrintsMbar = 70.0,
                useNativeMed17Model = true
            )
        )
        val actualLoad = res["max_map_load_pct"]!!.jsonPrimitive.double
        assertEquals(
            expectedLoad,
            actualLoad,
            0.05,
            "MED17 KFMIOP must use EcuModule.physics.pressureToLoad with fupsrls/pbrints instead of hardcoded ME7 kfurl=0.106"
        )
    }
}
