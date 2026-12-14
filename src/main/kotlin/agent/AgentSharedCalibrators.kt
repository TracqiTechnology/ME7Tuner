package agent

import agent.AgentJson.bool
import agent.AgentJson.dbl
import agent.AgentJson.dblList
import agent.AgentJson.doubleArrayJson
import agent.AgentJson.matrixJson
import agent.AgentJson.num
import agent.AgentJson.okObj
import agent.AgentJson.str
import domain.math.AxisRescaler
import domain.math.RescaleAxis
import domain.math.map.Map3d
import domain.model.kfmiop.Kfmiop
import domain.model.kfmirl.KfmirlInverse
import domain.model.kfzw.Kfzw
import domain.model.kfzw.KfzwKnockOverlay
import ecu.api.EcuPhysicsModel
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.util.Locale

/**
 * Shared cross-ECU calibration calculators (`plsol`, `kfmiop`, `kfmirl`, `kfzw`, `kfzwop`)
 * delegating all physics conversions and axis orientation strictly to [ecu.registry.EcuModules].
 */
internal object AgentSharedCalibrators {

    fun calcPlsol(engine: MxTAgentEngine, args: JsonObject): JsonObject {
        val ecuModule = ecu.registry.EcuModules.forPlatform(engine.platform)
        val baro = args.dbl("baro_mbar") ?: 1013.0
        val iat = args.dbl("iat_c") ?: 25.0
        val kfurl = args.dbl("kfurl") ?: 0.106
        val fupsrls = args.dbl("fupsrls") ?: 0.1037
        val pbrintsMbar = args.dbl("pbrints_mbar") ?: 0.0
        val useNativeMed17 = ecuModule.physics.usesAdaptiveVeModel && args.bool("use_native_med17_model", default = true)
        val displacement = args.dbl("displacement_l") ?: ecuModule.physics.defaultDisplacementLiters
        val maxLoad = args.dbl("max_load_pct") ?: 250.0
        val loadSteps = listOf(50.0, 100.0, 150.0, 191.0, 220.0, maxLoad)
            .distinct()
            .filter { it <= maxLoad + 1e-6 }
            .sorted()

        val params = EcuPhysicsModel.LoadPressureParams(
            baroMbar = baro,
            intakeTempC = iat,
            coolantTempC = args.dbl("coolant_c") ?: 96.0,
            kfurl = kfurl,
            fupsrls = fupsrls,
            pbrintsMbar = pbrintsMbar,
            useNativeMed17Model = useNativeMed17,
        )

        return okObj {
            put("calculator", "plsol")
            put("baro_mbar", num(baro, 1))
            put("iat_c", num(iat, 1))
            put("kfurl", num(kfurl, 4))
            if (useNativeMed17) {
                put("fupsrls", num(fupsrls, 5))
                put("pbrints_mbar", num(pbrintsMbar, 1))
            }
            put("displacement_l", num(displacement, 2))
            putJsonArray("points") {
                for (ld in loadSteps) {
                    val pMbar = ecuModule.physics.loadToPressure(ld, params)
                    val relPsi = (pMbar - baro) * 0.0145038
                    addJsonObject {
                        put("load_pct", num(ld, 1))
                        put("abs_pressure_mbar", num(pMbar, 1))
                        put("rel_boost_psi", num(relPsi, 2))
                    }
                }
            }
        }
    }

    fun calcKfmiop(engine: MxTAgentEngine, args: JsonObject, apply: Boolean, dryRun: Boolean): JsonObject {
        val pair = engine.findMap(args.str("map_name") ?: "KFMIOP")
            ?: throw IllegalArgumentException("KFMIOP map not found")
        val (def, baseMap) = pair
        val ecuModule = ecu.registry.EcuModules.forPlatform(engine.platform)
        ecuModule.workflow.kfmiopWriteBlockedReason(def)?.let { throw IllegalStateException(it) }
        val targetMapMbar = args.dbl("target_map_mbar")
            ?: args.dbl("max_map_mbar")
            ?: throw IllegalArgumentException("Missing required number parameter: target_map_mbar")
        val targetBoostMbar = args.dbl("target_boost_mbar")
            ?: args.dbl("max_boost_mbar")
            ?: targetMapMbar
        val targetMaxRpm = args.dbl("target_max_rpm")

        val useNativeMed17 = ecuModule.physics.usesAdaptiveVeModel && args.bool("use_native_med17_model", default = true)
        val physicsParams = EcuPhysicsModel.LoadPressureParams(
            baroMbar = args.dbl("baro_mbar") ?: Kfmiop.AMBIENT_PRESSURE_MBAR,
            intakeTempC = args.dbl("iat_c") ?: 0.0,
            coolantTempC = args.dbl("coolant_c") ?: 96.0,
            kfurl = args.dbl("kfurl") ?: 0.106,
            fupsrls = args.dbl("fupsrls") ?: 0.1037,
            pbrintsMbar = args.dbl("pbrints_mbar") ?: 0.0,
            useNativeMed17Model = useNativeMed17,
        )
        val maxMapLoad = ecuModule.physics.pressureToLoad(targetMapMbar, physicsParams)
        val maxBoostLoad = ecuModule.physics.pressureToLoad(targetBoostMbar, physicsParams)

        val baseWorking = Map3d(ecuModule.physics.normalizeKfmiop(baseMap, def))
        if (targetMaxRpm != null && baseWorking.yAxis.size >= 2 && targetMaxRpm > baseWorking.yAxis.first()) {
            baseWorking.yAxis = RescaleAxis.rescaleAxis(baseWorking.yAxis, targetMaxRpm)
        }

        val calc = Kfmiop.calculateKfmiop(baseWorking, maxMapLoad, maxBoostLoad)
            ?: throw IllegalStateException("KFMIOP calculation failed for target_map_mbar=$targetMapMbar, target_boost_mbar=$targetBoostMbar")

        engine.pendingProposals["KFMIOP"] = def to calc.outputKfmiop
        val writeMap = ecuModule.physics.denormalizeKfmiopForWrite(calc.outputKfmiop, def)
        val writeRes = if (apply || dryRun) {
            engine.commitOrPreviewBatch(def to writeMap, baseMap, dryRun = dryRun)
        } else null

        return okObj {
            put("calculator", "kfmiop")
            put("map", def.tableName)
            put("target_map_mbar", num(targetMapMbar, 1))
            put("target_boost_mbar", num(targetBoostMbar, 1))
            put("max_map_load_pct", num(maxMapLoad, 2))
            put("max_boost_load_pct", num(maxBoostLoad, 2))
            put("current_max_map_mbar", num(calc.maxMapSensorPressure, 1))
            put("current_max_boost_mbar", num(calc.maxBoostPressure, 1))
            put("rescaled_load_axis", doubleArrayJson(calc.outputKfmiop.xAxis, 2))
            put("rpm_axis", doubleArrayJson(calc.outputKfmiop.yAxis, 0))
            if (args.bool("include_map", default = false)) {
                put("z_values", matrixJson(calc.outputKfmiop.zAxis, 2))
            }
            writeRes?.let { put("write_result", it) }
        }
    }

    fun calcKfmirl(engine: MxTAgentEngine, args: JsonObject, apply: Boolean, dryRun: Boolean): JsonObject {
        val irlPair = engine.findMap(args.str("map_name") ?: "KFMIRL")
            ?: throw IllegalArgumentException("KFMIRL map not found")
        val ecuModule = ecu.registry.EcuModules.forPlatform(engine.platform)
        val rawKfmiopPair = engine.findMap("KFMIOP")
        val iopMap = if (args.bool("use_pending_kfmiop", default = true)) {
            engine.pendingProposals["KFMIOP"]?.second
                ?: rawKfmiopPair?.let { (def, map) -> ecuModule.physics.normalizeKfmiop(map, def) }
        } else {
            rawKfmiopPair?.let { (def, map) -> ecuModule.physics.normalizeKfmiop(map, def) }
        } ?: throw IllegalArgumentException("KFMIOP map not found (run kfmiop first or ensure KFMIOP is in definitions)")

        val computed = KfmirlInverse.calculate(iopMap, irlPair.second)
        engine.pendingProposals["KFMIRL"] = irlPair.first to computed
        val delta = engine.summarizeMapDelta(irlPair.second, computed)
        val writeRes = if (apply || dryRun) {
            engine.commitOrPreviewBatch(irlPair.first to computed, irlPair.second, dryRun = dryRun)
        } else null

        return okObj {
            put("calculator", "kfmirl")
            put("map", irlPair.first.tableName)
            put("source_kfmiop_top_load", num(iopMap.xAxis.lastOrNull(), 2))
            put("changed_cells", delta.changedCells)
            put("min_delta_load", num(delta.minDelta, 2))
            put("max_delta_load", num(delta.maxDelta, 2))
            put("max_requested_load_pct", num(computed.zAxis.flatMap { it.asList() }.maxOrNull(), 2))
            if (args.bool("include_map", default = false)) {
                put("z_values", matrixJson(computed.zAxis, 2))
            }
            writeRes?.let { put("write_result", it) }
        }
    }

    fun calcKfzw(
        engine: MxTAgentEngine,
        args: JsonObject,
        isKfzwop: Boolean,
        apply: Boolean,
        dryRun: Boolean,
    ): JsonObject {
        val defaultName = if (isKfzwop) "KFZWOP" else "KFZW"
        val pair = engine.findMap(args.str("map_name") ?: defaultName)
            ?: throw IllegalArgumentException("$defaultName map not found")
        val (def, baseMap) = pair
        var result = Map3d(baseMap)

        val ecuModule = ecu.registry.EcuModules.forPlatform(engine.platform)
        val normalizedKfmiop by lazy {
            engine.pendingProposals["KFMIOP"]?.second
                ?: engine.findMap("KFMIOP")?.let { (iopDef, iopMap) ->
                    ecuModule.physics.normalizeKfmiop(iopMap, iopDef)
                }
        }

        val newLoadAxis = args.dblList("new_x_axis").takeIf { it.isNotEmpty() }?.toTypedArray()
            ?: args.dblList("new_load_axis").takeIf { it.isNotEmpty() }?.toTypedArray()
            ?: args.dbl("target_max_load")?.let { RescaleAxis.rescaleAxis(baseMap.xAxis, it) }
            ?: if (args.bool("sync_x_from_kfmiop", default = false)) {
                normalizedKfmiop?.xAxis
            } else null

        if (newLoadAxis != null && newLoadAxis.size == baseMap.xAxis.size) {
            val newZ = Kfzw.generateKfzw(baseMap.xAxis, baseMap.zAxis, newLoadAxis)
            result = Map3d(newLoadAxis, result.yAxis, newZ)
        }

        val newRpmAxis = args.dblList("new_y_axis").takeIf { it.isNotEmpty() }?.toTypedArray()
            ?: args.dbl("target_max_rpm")?.let { RescaleAxis.rescaleAxis(result.yAxis, it) }
            ?: if (args.bool("sync_y_from_kfmiop", default = false)) {
                normalizedKfmiop?.yAxis
            } else null

        if (newRpmAxis != null && newRpmAxis.size == result.yAxis.size) {
            result = AxisRescaler.rescaleYAxis(result, newRpmAxis).rescaledMap
        }

        var knockCellsPulled = 0
        if (args.bool("apply_knock_retard", default = false) && engine.loadedLogFiles.isNotEmpty()) {
            val overlay = KfzwKnockOverlay.analyzeFiles(
                files = engine.loadedLogFiles,
                platform = engine.platform,
                targetMap = result,
                knockThresholdDeg = args.dbl("knock_threshold_deg") ?: 1.5,
                safetyMarginFactor = args.dbl("knock_safety_factor") ?: 1.0,
            )
            result = KfzwKnockOverlay.applySafeKnockRetard(result, overlay)
            knockCellsPulled = overlay.affectedCellCount
        }

        engine.pendingProposals[defaultName] = def to result
        val delta = engine.summarizeMapDelta(baseMap, result)
        val writeRes = if (apply || dryRun) {
            engine.commitOrPreviewBatch(def to result, baseMap, dryRun = dryRun)
        } else null

        return okObj {
            put("calculator", defaultName.lowercase(Locale.ROOT))
            put("map", def.tableName)
            put("x_axis_bits", def.xAxis?.sizeBits)
            put("x_axis", doubleArrayJson(result.xAxis, 2))
            put("y_axis", doubleArrayJson(result.yAxis, 0))
            put("changed_cells", delta.changedCells)
            put("knock_cells_pulled", knockCellsPulled)
            put("min_delta_deg", num(delta.minDelta, 2))
            put("max_delta_deg", num(delta.maxDelta, 2))
            writeRes?.let { put("write_result", it) }
        }
    }
}
