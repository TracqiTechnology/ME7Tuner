package agent

import agent.AgentJson.bool
import agent.AgentJson.dbl
import agent.AgentJson.dblList
import agent.AgentJson.doubleArrayJson
import agent.AgentJson.errorObj
import agent.AgentJson.int
import agent.AgentJson.matrixJson
import agent.AgentJson.num
import agent.AgentJson.okObj
import agent.AgentJson.reqDbl
import agent.AgentJson.reqStr
import agent.AgentJson.str
import agent.AgentJson.strList
import data.contract.Me7LogFileContract
import data.model.EcuPlatform
import data.parser.afrlog.AfrLogParser
import data.parser.me7log.Me7LogParser
import data.parser.me7log.WdkugdnLogParser
import data.parser.med17log.Med17LogAdapter
import data.parser.med17log.Med17LogParser
import data.parser.xdf.TableDefinition
import data.writer.BinWriter
import domain.math.AxisRescaler
import domain.math.RescaleAxis
import domain.math.map.Map3d
import domain.model.closedloopfueling.ClosedLoopFuelingCorrectionManager
import domain.model.fkkvs.FkkvsAnalyzer
import domain.model.fueltrim.FuelTrimAnalyzer
import domain.model.fueltrim.FuelTrimBulkApply
import domain.model.fueltrim.FuelTrimSettings
import domain.model.injector.InjectorScalingSolver
import domain.model.injector.InjectorSpec
import domain.model.kfmiop.Kfmiop
import domain.model.kfmirl.KfmirlInverse
import domain.model.kfvpdksd.Kfvpdksd
import domain.model.kfzw.Kfzw
import domain.model.kfzw.KfzwKnockOverlay
import domain.model.krkte.KrkteCalculator
import domain.model.ldrpid.LdrpidCalculator
import domain.model.me7.MapSensorWizard
import domain.model.me7.Me7ProtectionMaps
import domain.model.mlhfm.MlhfmFitter
import domain.model.openloopfueling.correction.OpenLoopMlhfmCorrectionManager
import domain.model.optimizer.MapDelta
import domain.model.optimizer.OptimizerCalculator
import domain.model.pfi.FuelRailDiagnostics
import domain.model.pfi.InjectionPressureContext
import domain.model.pfi.PfiShareCalculator
import domain.model.pfi.PressureCompensationMode
import domain.model.plsol.Plsol
import domain.model.rlsol.Rlsol
import domain.model.wdkugdn.Wdkugdn
import domain.model.wdkugdn.WdkugdnCam
import domain.model.wdkugdn.WdkugdnInputs
import domain.model.wdkugdn.WdkugdnSetup
import kotlinx.serialization.json.*
import java.util.Locale
import kotlin.math.abs

/**
 * Full ME7, MED17, and 6-phase Optimizer calibration runners for [MxTAgentEngine].
 *
 * Every calculator delegates directly to MxT's production Bosch Funktionsrahmen domain models,
 * supports proposal chaining (e.g. `kfmiop` → `kfmirl` → `kfzw`), and writes strictly through
 * [MxTAgentEngine.commitOrPreviewBatch] / [MxTAgentEngine.commitMultiTableBatch] (draft-only,
 * shared-axis resampled, round-trip verified).
 */
internal object MxTAgentCalibrators {

    // ══════════════════════════════════════════════════════════════════════════
    // ME7 CALIBRATION SUITE
    // ══════════════════════════════════════════════════════════════════════════

    fun calibrateMe7(engine: MxTAgentEngine, args: JsonObject): JsonObject {
        val calc = args.reqStr("calculator").lowercase(Locale.ROOT)
        val apply = args.bool("apply_to_draft", default = false)
        val dryRun = args.bool("dry_run", default = false)

        return when (calc) {
            "krkte" -> me7Krkte(engine, args, apply, dryRun)
            "mlhfm" -> me7Mlhfm(engine, args, apply, dryRun)
            "plsol" -> calcPlsol(args)
            "kfmiop" -> calcKfmiop(engine, args, apply, dryRun)
            "kfmirl" -> calcKfmirl(engine, args, apply, dryRun)
            "kfzw", "kfzwop" -> calcKfzw(engine, args, calc == "kfzwop", apply, dryRun)
            "kfvpdksd" -> me7Kfvpdksd(engine, args, apply, dryRun)
            "wdkugdn" -> me7Wdkugdn(engine, args, apply, dryRun)
            "ldrpid" -> me7Ldrpid(engine, args, apply, dryRun)
            "map_5120" -> me7Map5120(engine, args, apply, dryRun)
            "fkkvs" -> me7Fkkvs(engine, args, apply, dryRun)
            "protection" -> me7ProtectionAudit(engine, args)
            else -> errorObj(
                "Unknown ME7 calculator '$calc'. Use: krkte, mlhfm, plsol, kfmiop, kfmirl, kfzw, kfzwop, kfvpdksd, wdkugdn, ldrpid, map_5120, fkkvs, protection"
            )
        }
    }

    private fun me7Krkte(engine: MxTAgentEngine, args: JsonObject, apply: Boolean, dryRun: Boolean): JsonObject {
        val airDensity = args.dbl("air_density_g_dm3") ?: 1.2929
        val displacement = args.dbl("displacement_cc")
            ?: args.dbl("displacement_l")?.let { it * 1000.0 }
            ?: 2671.0
        val cylinders = args.int("cylinders") ?: 6
        val injectorCc = args.dbl("injector_cc") ?: 349.0
        val fuelDensity = args.dbl("fuel_density_g_cc") ?: 0.755
        val stoich = args.dbl("stoich_afr") ?: 14.7
        val cylDm3 = (displacement / cylinders.toDouble()) / 1000.0
        val krkte = KrkteCalculator.calculateKrkte(airDensity, cylDm3, injectorCc, fuelDensity, stoich)

        val krktePair = engine.findMap(args.str("map_name") ?: "KRKTE")
        val currentVal = krktePair?.second?.zAxis?.firstOrNull()?.firstOrNull()

        var writeRes: JsonObject? = null
        if ((apply || dryRun) && krktePair != null) {
            val out = Map3d(krktePair.second).apply {
                if (zAxis.isNotEmpty() && zAxis[0].isNotEmpty()) zAxis[0][0] = krkte
            }
            writeRes = engine.commitOrPreviewBatch(krktePair.first to out, krktePair.second, dryRun = dryRun)
        }

        return okObj {
            put("calculator", "me7.krkte")
            put("displacement_cc", num(displacement, 1))
            put("cylinders", cylinders)
            put("injector_cc_min", num(injectorCc, 1))
            put("stoich_afr", num(stoich, 2))
            put("calculated_krkte", num(krkte, 6))
            put("current_bin_krkte", num(currentVal, 6))
            writeRes?.let { put("write_result", it) }
        }
    }

    private fun me7Mlhfm(engine: MxTAgentEngine, args: JsonObject, apply: Boolean, dryRun: Boolean): JsonObject {
        val mode = args.str("mode")?.lowercase(Locale.ROOT) ?: "closed"
        val mlhfmPair = engine.findMap(args.str("map_name") ?: "MLHFM")
            ?: throw IllegalArgumentException("MLHFM map not found in loaded definitions")
        val mlofsVal = engine.findMap("MLOFS")?.second?.zAxis?.firstOrNull()?.firstOrNull() ?: 200.0
        val polyDegree = args.int("poly_degree")

        val corrected: Map3d = if (mode == "open") {
            val me7Map = engine.ensureMe7LogMap(Me7LogParser.LogType.OPEN_LOOP)
            val afrMap = if (engine.loadedAfrFiles.isNotEmpty()) {
                AfrLogParser.parseFile(engine.loadedAfrFiles.first())
            } else {
                AfrLogParser.parseMe7Log(me7Map, stoichAfr = args.dbl("stoich_afr") ?: 14.7)
            }
            require(afrMap.isNotEmpty()) {
                "Open-loop MLHFM requires either a Zeitronix AFR CSV (load via mxt_logs with afr_path) or wideband O2 in the ME7 log."
            }
            val mgr = OpenLoopMlhfmCorrectionManager(
                minThrottleAngle = args.dbl("min_throttle_pct") ?: 80.0,
                minRpm = args.dbl("min_rpm") ?: 2000.0,
                minPointsMe7 = args.int("min_points_me7") ?: 30,
                minPointsAfr = args.int("min_points_afr") ?: 30,
                maxAfr = args.dbl("max_afr") ?: 16.0,
                mlofsKgH = mlofsVal,
                stoichAfr = args.dbl("stoich_afr") ?: 14.7,
            )
            mgr.correct(me7Map, afrMap, mlhfmPair.second)
            mgr.openLoopCorrection?.correctedMlhfm
                ?: throw IllegalStateException("Open-loop MLHFM correction produced no usable WOT pulls.")
        } else {
            val me7Map = engine.ensureMe7LogMap(Me7LogParser.LogType.CLOSED_LOOP)
            val mgr = ClosedLoopFuelingCorrectionManager(
                minThrottleAngle = args.dbl("min_throttle_pct") ?: 0.0,
                minRpm = args.dbl("min_rpm") ?: 0.0,
                maxDerivative = args.dbl("max_derivative") ?: 50.0,
                mlofsKgH = mlofsVal,
                useRobustEstimator = args.bool("robust", default = true),
            )
            mgr.correct(me7Map, mlhfmPair.second)
            mgr.closedLoopMlhfmCorrection?.correctedMlhfm
                ?: throw IllegalStateException("Closed-loop MLHFM correction produced no usable data.")
        }

        val finalMap = if (polyDegree != null && polyDegree in 2..10) {
            MlhfmFitter.fitMlhfm(corrected, degree = polyDegree, enforceMonotone = true, mlofsKgH = mlofsVal)
        } else corrected

        engine.pendingProposals["MLHFM"] = mlhfmPair.first to finalMap
        val delta = engine.summarizeMapDelta(mlhfmPair.second, finalMap)
        val writeRes = if (apply || dryRun) {
            engine.commitOrPreviewBatch(mlhfmPair.first to finalMap, mlhfmPair.second, dryRun = dryRun)
        } else null

        return okObj {
            put("calculator", "me7.mlhfm")
            put("mode", mode)
            put("mlofs_kgh", num(mlofsVal, 1))
            put("poly_degree", polyDegree)
            put("changed_rows", delta.changedCells)
            put("total_rows", finalMap.zAxis.size)
            put("min_delta_kgh", num(delta.minDelta, 2))
            put("max_delta_kgh", num(delta.maxDelta, 2))
            put("top_flow_before_kgh", num(mlhfmPair.second.zAxis.lastOrNull()?.firstOrNull(), 1))
            put("top_flow_after_kgh", num(finalMap.zAxis.lastOrNull()?.firstOrNull(), 1))
            writeRes?.let { put("write_result", it) }
        }
    }

    private fun calcPlsol(args: JsonObject): JsonObject {
        val baro = args.dbl("baro_mbar") ?: 1013.0
        val iat = args.dbl("iat_c") ?: 25.0
        val kfurl = args.dbl("kfurl") ?: 0.106
        val displacement = args.dbl("displacement_l") ?: 2.7
        val maxLoad = args.dbl("max_load_pct") ?: 250.0
        val loadSteps = listOf(50.0, 100.0, 150.0, 191.0, 220.0, maxLoad).distinct().filter { it <= maxLoad + 1e-6 }.sorted()
        return okObj {
            put("calculator", "plsol")
            put("baro_mbar", num(baro, 1))
            put("iat_c", num(iat, 1))
            put("kfurl", num(kfurl, 4))
            put("displacement_l", num(displacement, 2))
            putJsonArray("points") {
                for (ld in loadSteps) {
                    val pMbar = Plsol.plsol(baro, baro, iat, 96.0, kfurl, ld)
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

    private fun calcKfmiop(engine: MxTAgentEngine, args: JsonObject, apply: Boolean, dryRun: Boolean): JsonObject {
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

        val maxMapLoad = Rlsol.rlsol(Kfmiop.AMBIENT_PRESSURE_MBAR, targetMapMbar, 0.0, 96.0, 0.106, targetMapMbar)
        val maxBoostLoad = Rlsol.rlsol(Kfmiop.AMBIENT_PRESSURE_MBAR, targetBoostMbar, 0.0, 96.0, 0.106, targetBoostMbar)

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

    private fun calcKfmirl(engine: MxTAgentEngine, args: JsonObject, apply: Boolean, dryRun: Boolean): JsonObject {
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

    private fun calcKfzw(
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

        // Optional sync load axis from pending KFMIOP or explicit target_max_load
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

        // Optional sync RPM axis (resample Z onto new RPM breakpoints via AxisRescaler)
        val newRpmAxis = args.dblList("new_y_axis").takeIf { it.isNotEmpty() }?.toTypedArray()
            ?: args.dbl("target_max_rpm")?.let { RescaleAxis.rescaleAxis(result.yAxis, it) }
            ?: if (args.bool("sync_y_from_kfmiop", default = false)) {
                normalizedKfmiop?.yAxis
            } else null

        if (newRpmAxis != null && newRpmAxis.size == result.yAxis.size) {
            result = AxisRescaler.rescaleYAxis(result, newRpmAxis).rescaledMap
        }

        // Optional knock-overlay safe retard (when logs are loaded and apply_knock_retard=true)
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

    private fun me7Kfvpdksd(engine: MxTAgentEngine, args: JsonObject, apply: Boolean, dryRun: Boolean): JsonObject {
        val pair = engine.findMap(args.str("map_name") ?: "KFVPDKSD")
            ?: throw IllegalArgumentException("KFVPDKSD map not found")
        val (def, baseMap) = pair
        Kfvpdksd.layoutProblem(def)?.let { return errorObj(it, code = "invalid_layout") }
        val pspvdkug = Kfvpdksd.readPspvdkug(engine.mapList)
        if (pspvdkug is Kfvpdksd.Companion.Pspvdkug.Unreadable) {
            return errorObj(pspvdkug.reason, code = "unreadable_pspvdkug")
        }

        val log = engine.ensureMe7LogMap(Me7LogParser.LogType.KFVPDKSD)
        val wgdcSafety = Kfvpdksd.analyzeWgdcSafety(log)
        val maxWgdc = if (args.bool("filter_base_spring_wgdc", default = false)) 5.0 else null
        val smoothCells = if (args.bool("smooth_ramp", default = false)) 2 else 0

        val achievedRatio = Kfvpdksd.parseRatio(log, baseMap.yAxis, maxWgdc)
        Kfvpdksd.ratioAxisProblem(achievedRatio, baseMap.xAxis)?.let { return errorObj(it, code = "no_wot_ratio") }
        val rescaledX = RescaleAxis.rescaleAxis(baseMap.xAxis, achievedRatio.max())
        val unsampled = Kfvpdksd.rowsWithoutWotSamples(log, baseMap.yAxis, maxWgdc)

        val rawSuggestion = Kfvpdksd.generate(
            achievedRatio = achievedRatio,
            rpmAxis = baseMap.yAxis,
            pressureRatioAxis = rescaledX,
            throttled = BinWriter.decodeRaw(def.zAxis, Kfvpdksd.throttledCounts(pspvdkug).toLong()),
            open = BinWriter.decodeRaw(def.zAxis, Kfvpdksd.OPEN_COUNTS.toLong()),
            smoothTransitionCells = smoothCells,
        )
        val kept = Kfvpdksd.keepCurrentRows(def, baseMap, rescaledX, rawSuggestion, unsampled)
        val outMap = Map3d(rescaledX, baseMap.yAxis, kept.kfvpdksd)

        engine.pendingProposals["KFVPDKSD"] = def to outMap
        val writeRes = if (apply || dryRun) {
            engine.commitOrPreviewBatch(def to outMap, baseMap, dryRun = dryRun)
        } else null

        return okObj {
            put("calculator", "me7.kfvpdksd")
            put("map", def.tableName)
            put("rescaled_ratio_axis", doubleArrayJson(rescaledX, 3))
            put("unsampled_rpm_rows", JsonArray(unsampled.map { JsonPrimitive(baseMap.yAxis[it].toInt()) }))
            put("active_boost_log_warning", wgdcSafety.warningMessage)
            put("avg_wgdc_at_wot_pct", num(wgdcSafety.avgWgdcAtWot, 1))
            writeRes?.let { put("write_result", it) }
        }
    }

    private fun me7Wdkugdn(engine: MxTAgentEngine, args: JsonObject, apply: Boolean, dryRun: Boolean): JsonObject {
        val wdkPair = engine.findMap(args.str("map_name") ?: "WDKUGDN")
            ?: throw IllegalArgumentException("WDKUGDN map not found")
        val kfwdkmsnPair = engine.findMap("KFWDKMSN")
            ?: throw IllegalArgumentException("KFWDKMSN map not found")
        val kfurlPair = engine.findMap("KFURL")
        val kfprgPair = engine.findMap("KFPRG")
        val setup = WdkugdnSetup.resolve(engine.mapList, kfurlPair, kfprgPair)
        val baseInputs = setup.inputs(wdkPair.second, kfwdkmsnPair.second, hack5120 = engine.hack5120)
            ?: throw IllegalArgumentException(
                "Could not resolve WDKUGDN inputs (KFURL, KFPRG, KUMSRL, KLAF, or compatible KFURL/KFPRG scale) from loaded BIN/definition."
            )
        val refPvdk = args.dbl("reference_pvdk_hpa") ?: baseInputs.referencePvdkHpa
        val inputs = Wdkugdn.Inputs(
            wdkugdn = baseInputs.wdkugdn,
            kfwdkmsn = baseInputs.kfwdkmsn,
            kfurl = baseInputs.kfurl,
            kfprg = baseInputs.kfprg,
            kumsrl = args.dbl("kumsrl") ?: baseInputs.kumsrl,
            klaf = args.dbl("klaf") ?: baseInputs.klaf,
            referencePvdkHpa = refPvdk,
        )

        val camColumn = Me7LogFileContract.Header.INTAKE_CAM_ANGLE_HEADER.header
        val parsedLogs = if (engine.loadedLogFiles.isNotEmpty()) {
            WdkugdnLogParser.parse(engine.loadedLogFiles)
        } else null
        val camAngles: List<Double?> = if (parsedLogs != null && parsedLogs.logs.isNotEmpty()) {
            WdkugdnCam.bin(wdkPair.second.xAxis.toList(), parsedLogs.logs, camColumn).angles
        } else {
            List(wdkPair.second.xAxis.size) { null }
        }

        return when (val res = Wdkugdn.calculate(inputs, camAngles)) {
            is Wdkugdn.Calculation.Refused -> errorObj(res.reason, code = "wdkugdn_refused")
            is Wdkugdn.Calculation.Done -> {
                engine.pendingProposals["WDKUGDN"] = wdkPair.first to res.map
                val writeRes = if (apply || dryRun) {
                    engine.commitOrPreviewBatch(wdkPair.first to res.map, wdkPair.second, dryRun = dryRun)
                } else null
                okObj {
                    put("calculator", "me7.wdkugdn")
                    put("map", wdkPair.first.tableName)
                    put("reference_pvdk_hpa", num(refPvdk, 1))
                    put("cam_logs_used", parsedLogs?.logs?.size ?: 0)
                    parsedLogs?.excludedNote(camColumn)?.let { put("excluded_logs_note", it) }
                    put("rpm_axis", doubleArrayJson(res.map.xAxis, 0))
                    put("suggested_wdkugdn", doubleArrayJson(res.map.zAxis.firstOrNull() ?: emptyArray(), 2))
                    writeRes?.let { put("write_result", it) }
                }
            }
        }
    }

    private fun me7Ldrpid(engine: MxTAgentEngine, args: JsonObject, apply: Boolean, dryRun: Boolean): JsonObject {
        val kfldrlPair = engine.findMap("KFLDRL") ?: throw IllegalArgumentException("KFLDRL map not found")
        val kfldimxPair = engine.findMap("KFLDIMX") ?: throw IllegalArgumentException("KFLDIMX map not found")
        val ecuModule = ecu.registry.EcuModules.forPlatform(engine.platform)
        ecuModule.workflow.ldrpidWriteBlockedReason(kfldrlPair.first, kfldimxPair.first)?.let {
            throw IllegalStateException(it)
        }
        val log = engine.ensureMe7LogMap(Me7LogParser.LogType.LDRPID)
        val res = LdrpidCalculator.calculateLdrpid(log, kfldrlPair.second, kfldimxPair.second)
        val diag = LdrpidCalculator.analyzeLogDiagnostics(log, res.kfldrl.yAxis, res.nonLinearSampleCounts)

        engine.pendingProposals["KFLDRL"] = kfldrlPair.first to res.kfldrl
        engine.pendingProposals["KFLDIMX"] = kfldimxPair.first to res.kfldimx

        val writes = mutableListOf<Pair<TableDefinition, Map3d>>()
        val targets = args.strList("targets").map { it.uppercase(Locale.ROOT) }.ifEmpty { listOf("KFLDRL", "KFLDIMX") }
        if ("KFLDRL" in targets) writes += kfldrlPair.first to res.kfldrl
        if ("KFLDIMX" in targets) writes += kfldimxPair.first to res.kfldimx

        val writeRes = if (apply || dryRun) {
            engine.commitMultiTableBatch(writes, dryRun = dryRun)
        } else null

        return okObj {
            put("calculator", "me7.ldrpid")
            put("kfldrl_changed_cells", engine.summarizeMapDelta(kfldrlPair.second, res.kfldrl).changedCells)
            put("kfldimx_changed_cells", engine.summarizeMapDelta(kfldimxPair.second, res.kfldimx).changedCells)
            put("kfldimx_x_axis", doubleArrayJson(res.kfldimx.xAxis, 1))
            putJsonArray("diagnostics") {
                diag.take(12).forEach { row ->
                    addJsonObject {
                        put("rpm", num(row.rpm, 0))
                        put("samples", row.sampleCount)
                        put("measured_duty_cells", row.measuredDutyCells)
                        put("mean_abs_boost_err_mbar", num(row.averageAbsolutePressureErrorMbar, 1))
                        put("max_overshoot_mbar", num(row.maximumOvershootMbar, 1))
                        put("within_tolerance_pct", num(row.percentWithinTolerance, 1))
                    }
                }
            }
            writeRes?.let { put("write_result", it) }
        }
    }

    private fun me7Map5120(engine: MxTAgentEngine, args: JsonObject, apply: Boolean, dryRun: Boolean): JsonObject {
        val v1 = args.dbl("v1") ?: 0.4
        val p1 = args.dbl("p1_hpa") ?: 200.0
        val v2 = args.dbl("v2") ?: 4.65
        val p2 = args.dbl("p2_hpa") ?: 4000.0
        val hack = args.bool("hack_5120", default = true)
        val res = MapSensorWizard.calculate(v1, p1, v2, p2, hack5120 = hack)
        val (gradPair, ofsPair) = MapSensorWizard.resolveDslDefinitions(engine.mapList)
        val writeRes = if ((apply || dryRun) && gradPair != null && ofsPair != null) {
            val (gradVal, ofsVal) = MapSensorWizard.writeValuesForDefinitions(res, gradPair.first, ofsPair.first)
            val gradMap = Map3d(gradPair.second).apply { zAxis[0][0] = gradVal }
            val ofsMap = Map3d(ofsPair.second).apply { zAxis[0][0] = ofsVal }
            engine.commitMultiTableBatch(listOf(gradPair.first to gradMap, ofsPair.first to ofsMap), dryRun = dryRun)
        } else null

        return okObj {
            put("calculator", "me7.map_5120")
            put("hack_5120", hack)
            put("physical_dslgrad_hpa_v", num(res.realSlopeHpaPerV, 3))
            put("physical_dslofs_hpa", num(res.realOffsetHpa, 3))
            put("ecu_dslgrad", num(res.ecuDslgradHpaPerV, 3))
            put("ecu_dslofs", num(res.ecuDslofsHpa, 3))
            put("dslgrad_map_found", gradPair?.first?.tableName)
            put("dslofs_map_found", ofsPair?.first?.tableName)
            put("warnings", JsonArray(res.warnings.map { JsonPrimitive(it) }))
            writeRes?.let { put("write_result", it) }
        }
    }

    private fun me7Fkkvs(engine: MxTAgentEngine, args: JsonObject, apply: Boolean, dryRun: Boolean): JsonObject {
        val fkkvsPair = engine.findMap(args.str("map_name") ?: "FKKVS")
            ?: throw IllegalArgumentException("FKKVS map not found")
        require(engine.loadedLogFiles.isNotEmpty()) { "Load ME7 logs before running FKKVS analysis." }
        val samples = FkkvsAnalyzer.loadMe7Files(engine.loadedLogFiles)
        val res = FkkvsAnalyzer.analyze(
            samples = samples,
            baseFkkvs = fkkvsPair.second,
            minSamplesPerCell = args.int("min_samples") ?: 5,
            trimThresholdPercent = args.dbl("trim_threshold_pct") ?: 1.5,
            dampingFactor = args.dbl("damping") ?: 1.0,
        )
        engine.pendingProposals["FKKVS"] = fkkvsPair.first to res.proposedFkkvs
        val delta = engine.summarizeMapDelta(fkkvsPair.second, res.proposedFkkvs)
        val writeRes = if (apply || dryRun) {
            engine.commitOrPreviewBatch(fkkvsPair.first to res.proposedFkkvs, fkkvsPair.second, dryRun = dryRun)
        } else null
        return okObj {
            put("calculator", "me7.fkkvs")
            put("samples_used", res.usedSamples)
            put("changed_cells", delta.changedCells)
            put("min_delta", num(delta.minDelta, 4))
            put("max_delta", num(delta.maxDelta, 4))
            put("warnings", JsonArray(res.warnings.map { JsonPrimitive(it) }))
            writeRes?.let { put("write_result", it) }
        }
    }

    private fun me7ProtectionAudit(engine: MxTAgentEngine, args: JsonObject): JsonObject {
        val iop = engine.pendingProposals["KFMIOP"]?.second ?: engine.findMap("KFMIOP")?.second
        val kfmizufil = engine.findMap("KFMIZUFIL")?.second
        val audit = if (iop != null && kfmizufil != null) Me7ProtectionMaps.checkKfmizufil(iop, kfmizufil) else null
        return okObj {
            put("calculator", "me7.protection")
            putJsonArray("maps_present") {
                listOf("LDRXN", "LDRXNZK", "LAMFA", "TVUB", "TEMIN", "FKKVS", "KFMIZUFIL", "KFLBTS").forEach { n ->
                    if (engine.findMap(n) != null) add(n)
                }
            }
            if (audit != null) {
                putJsonObject("kfmizufil_audit") {
                    put("exceeded_cells", audit.exceededCellCount)
                    put("total_cells", audit.totalCells)
                    put("max_excess_pct", num(audit.maxExceedancePct, 2))
                    put("warning", audit.warning)
                }
            }
        }
    }

    // ══════════════════════════════════════════════════════════════════════════
    // MED17 CALIBRATION SUITE
    // ══════════════════════════════════════════════════════════════════════════

    fun calibrateMed17(engine: MxTAgentEngine, args: JsonObject): JsonObject {
        val calc = args.reqStr("calculator").lowercase(Locale.ROOT)
        val apply = args.bool("apply_to_draft", default = false)
        val dryRun = args.bool("dry_run", default = false)

        return when (calc) {
            "fuel_trim" -> med17FuelTrim(engine, args, apply, dryRun)
            "dual_injection", "pfi_split" -> med17DualInjection(engine, args, apply, dryRun)
            "kfmiop" -> calcKfmiop(engine, args, apply, dryRun)
            "kfmirl" -> calcKfmirl(engine, args, apply, dryRun)
            "kfzw", "kfzwop" -> calcKfzw(engine, args, calc == "kfzwop", apply, dryRun)
            "plsol" -> calcPlsol(args)
            else -> errorObj(
                "Unknown MED17 calculator '$calc'. Use: fuel_trim, dual_injection, kfmiop, kfmirl, kfzw, kfzwop, plsol"
            )
        }
    }

    private fun med17FuelTrim(engine: MxTAgentEngine, args: JsonObject, apply: Boolean, dryRun: Boolean): JsonObject {
        val logData = engine.ensureMed17LogMap(Med17LogParser.LogType.FUEL_TRIM)
        val rkwTables = FuelTrimBulkApply.enumerateRkwTables(engine.mapList)
        val activeSwitch = FuelTrimAnalyzer.detectActiveMapSwitchDetailed(logData)

        // Pick reference grid axes from first matched RKW table (or default MED17 bins)
        val fuelFilter = args.str("fuel_type")?.uppercase(Locale.ROOT)
        val selectedRkw = rkwTables.filter { t ->
            fuelFilter == null || t.metadata.fuelType.name.equals(fuelFilter, ignoreCase = true)
        }
        val refMap = selectedRkw.firstOrNull()?.map
        val rpmBins = refMap?.yAxis?.takeIf { it.size >= 2 }?.toDoubleArray() ?: FuelTrimAnalyzer.DEFAULT_RPM_BINS
        val loadBins = refMap?.xAxis?.takeIf { it.size >= 2 }?.toDoubleArray() ?: FuelTrimAnalyzer.DEFAULT_LOAD_BINS

        val settings = FuelTrimSettings(
            trimThresholdPercent = args.dbl("trim_threshold_pct") ?: 3.0,
            minimumSamples = args.int("min_samples") ?: 3,
            outlierTolerancePercent = args.dbl("outlier_tolerance_pct") ?: 5.0,
            includeWotWideband = args.bool("include_wot_wideband", default = false),
        )
        val diag = FuelTrimAnalyzer.analyzeMed17TrimsWithDiagnostics(logData, rpmBins, loadBins, settings)
        val res = diag.toFuelTrimResult()

        val modifiedBins = mutableListOf<JsonObject>()
        for (r in res.rpmBins.indices) {
            for (c in res.loadBins.indices) {
                val corr = res.corrections[r][c]
                if (corr.isFinite() && abs(corr) > 1e-6) {
                    modifiedBins += buildJsonObject {
                        put("rpm", num(res.rpmBins[r], 0))
                        put("load_pct", num(res.loadBins[c], 1))
                        put("avg_trim_pct", num(res.avgTrims[r][c], 2))
                        put("correction_pct", num(corr, 2))
                    }
                }
            }
        }

        var writeRes: JsonObject? = null
        if ((apply || dryRun) && selectedRkw.isNotEmpty() && modifiedBins.isNotEmpty()) {
            val maxTables = args.int("max_tables") ?: selectedRkw.size
            val writes = selectedRkw.take(maxTables).map { t ->
                t.tableDefinition to FuelTrimBulkApply.applyCorrections(t.map, res.corrections, res.rpmBins, res.loadBins)
            }
            writeRes = engine.commitMultiTableBatch(writes, dryRun = dryRun)
        }

        return okObj {
            put("calculator", "med17.fuel_trim")
            put("include_wot_wideband", settings.includeWotWideband)
            put("detected_map_switch", activeSwitch?.index)
            put("rkw_tables_found", rkwTables.size)
            put("rkw_tables_selected", selectedRkw.size)
            put("modified_bins_count", modifiedBins.size)
            put("modified_bins", JsonArray(modifiedBins.take(40)))
            put("warnings", JsonArray(res.warnings.map { JsonPrimitive(it) }))
            writeRes?.let { put("write_result", it) }
        }
    }

    private fun med17DualInjection(engine: MxTAgentEngine, args: JsonObject, apply: Boolean, dryRun: Boolean): JsonObject {
        val action = args.str("sub_action")?.lowercase(Locale.ROOT) ?: "reverse_pfi_split"
        return when (action) {
            "scale_injector" -> {
                val oldFlow = args.reqDbl("old_flow_cc")
                val newFlow = args.reqDbl("new_flow_cc")
                val oldBar = args.dbl("old_pressure_bar") ?: 4.0
                val newBar = args.dbl("new_pressure_bar") ?: oldBar
                val res = InjectorScalingSolver.computeKrkteScaling(
                    oldSpec = InjectorSpec(flowRateCcPerMin = oldFlow, fuelPressureBar = oldBar),
                    newSpec = InjectorSpec(flowRateCcPerMin = newFlow, fuelPressureBar = newBar),
                )
                okObj {
                    put("calculator", "med17.dual_injection.scale_injector")
                    put("scale_factor", num(res.scaleFactor, 5))
                    put("flow_ratio", num(res.flowRatio, 5))
                    put("pressure_correction", num(res.pressureCorrection, 5))
                    put("warnings", JsonArray(res.warnings.map { JsonPrimitive(it) }))
                }
            }

            "rail_health" -> {
                val logData = engine.ensureMed17LogMap(Med17LogParser.LogType.PFI_SPLIT)
                val rail = FuelRailDiagnostics.analyze(logData)
                okObj {
                    put("calculator", "med17.dual_injection.rail_health")
                    put("has_any_data", rail.hasAnyData)
                    put("hpfp_min_bar", num(rail.hpfpMinBar, 1))
                    put("hpfp_max_bar", num(rail.hpfpMaxBar, 1))
                    put("hpfp_droop_pct", num(rail.hpfpDroopPct, 1))
                    put("hpfp_warning", rail.hpfpWarning)
                    put("lpfp_min_bar", num(rail.lpfpMinBar, 2))
                    put("lpfp_max_bar", num(rail.lpfpMaxBar, 2))
                    put("lpfp_droop_pct", num(rail.lpfpDroopPct, 1))
                    put("lpfp_warning", rail.lpfpWarning)
                }
            }

            "reverse_pfi_split" -> {
                val portKrkte = args.dbl("krkte_pfi") ?: 0.032
                val directKrkte = args.dbl("krkte_gdi") ?: 0.015
                val targetDiMs = args.dbl("target_di_ms") ?: 5.0
                val targetLambda = args.dbl("target_lambda") ?: 0.80
                val extendedLoad = args.bool("extended_load_bins", default = true)
                val pressureCtx = InjectionPressureContext(mode = PressureCompensationMode.ALREADY_COMPENSATED)

                val loadBins = if (extendedLoad) PfiShareCalculator.EXTENDED_2D_LOAD_BINS else PfiShareCalculator.DEFAULT_2D_LOAD_BINS
                val rev = PfiShareCalculator.reverseCalculate(
                    targetDiOnTimeMs = targetDiMs,
                    rpmBins = PfiShareCalculator.DEFAULT_2D_RPM_BINS,
                    loadBins = loadBins,
                    portKrkte = portKrkte,
                    directKrkte = directKrkte,
                    pressureContext = pressureCtx,
                    targetLambda = targetLambda,
                )

                val pfiWarmPair = engine.mapList.firstOrNull { (d, m) ->
                    (d.tableDescription.contains("InjSys_facPrtnPfiGdiHomNrmWrm_GM", ignoreCase = true) ||
                        d.tableName.equals("PFI_SPLIT_WARM", ignoreCase = true) ||
                        d.tableName.equals("PFI share normal op HOM warm", ignoreCase = true)) &&
                        m.zAxis.size >= 2 && (m.zAxis.firstOrNull()?.size ?: 0) >= 2
                }

                var writeRes: JsonObject? = null
                if ((apply || dryRun) && pfiWarmPair != null) {
                    val resampled = PfiShareCalculator.resampleForPfiSplitMap(rev, pfiWarmPair.second)
                    engine.pendingProposals["PFI_SPLIT_WARM"] = pfiWarmPair.first to resampled
                    writeRes = engine.commitOrPreviewBatch(pfiWarmPair.first to resampled, pfiWarmPair.second, dryRun = dryRun)
                }

                okObj {
                    put("calculator", "med17.dual_injection.reverse_pfi_split")
                    put("target_di_ms", num(targetDiMs, 2))
                    put("krkte_pfi", num(portKrkte, 5))
                    put("krkte_gdi", num(directKrkte, 5))
                    put("pfi_warm_map_found", pfiWarmPair?.first?.tableName)
                    put("rpm_bins", doubleArrayJson(rev.rpmAxis, 0))
                    put("load_bins", doubleArrayJson(rev.loadAxis, 0))
                    put("required_pfi_pct", matrixJson(rev.suggestedPfiShare, 1))
                    writeRes?.let { put("write_result", it) }
                }
            }

            else -> errorObj("Unknown dual_injection sub_action '$action'. Use: reverse_pfi_split, scale_injector, rail_health")
        }
    }

    // ══════════════════════════════════════════════════════════════════════════
    // 6-PHASE BOOST/LOAD OPTIMIZER (ME7 & MED17)
    // ══════════════════════════════════════════════════════════════════════════

    fun optimize(engine: MxTAgentEngine, args: JsonObject): JsonObject {
        val apply = args.bool("apply_to_draft", default = false)
        val dryRun = args.bool("dry_run", default = false)

        val ecuModule = ecu.registry.EcuModules.forPlatform(engine.platform)
        val rawMed17: Map<data.contract.Med17LogFileContract.Header, List<Double>>? =
            if (ecuModule.physics.usesAdaptiveVeModel) engine.ensureMed17LogMap(Med17LogParser.LogType.OPTIMIZER) else null
        val logMap: Map<Me7LogFileContract.Header, List<Double>> = if (rawMed17 != null) {
            Med17LogAdapter.toMe7OptimizerFormat(rawMed17)
        } else {
            engine.ensureMe7LogMap(Me7LogParser.LogType.OPTIMIZER)
        }

        val kfldrlPair = engine.findMap("KFLDRL")
        val kfldimxPair = engine.findMap("KFLDIMX")
        val kfpbrkPair = engine.findMap("KFPBRK")
        val kfmiopPair = engine.findMap("KFMIOP")
        val kfmirlPair = engine.findMap("KFMIRL")
        val kfurlPair = engine.findMap("KFURL")
        val kfldrq0Pair = engine.findMap("KFLDRQ0")
        val kfldrq1Pair = engine.findMap("KFLDRQ1")
        val kfldrq2Pair = engine.findMap("KFLDRQ2")
        val kfmiopMaxEncodable = kfmiopPair?.first?.let { BinWriter.encodableRange(it.zAxis)?.endInclusive }

        val modeStr = args.str("boost_control_mode")?.uppercase(Locale.ROOT)
        val boostMode = when (modeStr) {
            "FEED_FORWARD", "FEED_FORWARD_PRECONTROL", "KFLDRL" -> OptimizerCalculator.BoostControlMode.FEED_FORWARD_PRECONTROL
            "BOSCH", "BOSCH_LINEARIZED_PID", "KFLDIMX" -> OptimizerCalculator.BoostControlMode.BOSCH_LINEARIZED_PID
            else -> OptimizerCalculator.BoostControlMode.AUTO
        }
        val result = requireNotNull(
            ecuModule.optimizer.analyze(
                ecu.api.EcuOptimizerAdapter.AnalysisRequest(
                    values = logMap,
                    rawMed17Values = rawMed17,
                    kfldrlMap = kfldrlPair?.second,
                    kfldimxMap = kfldimxPair?.second,
                    kfpbrkMap = kfpbrkPair?.second,
                    kfmiopMap = kfmiopPair?.second,
                    kfmiopDefinition = kfmiopPair?.first,
                    kfmirlMap = kfmirlPair?.second,
                    ldrxnTarget = args.dbl("ldrxn_target") ?: 191.0,
                    toleranceMbar = args.dbl("tolerance_mbar") ?: 30.0,
                    minThrottleAngle = args.dbl("min_throttle_pct") ?: 80.0,
                    kfldimxOverheadPercent = args.dbl("kfldimx_overhead_pct") ?: 8.0,
                    kfurlMap = kfurlPair?.second,
                    kfldrq0Map = kfldrq0Pair?.second,
                    kfldrq1Map = kfldrq1Pair?.second,
                    kfldrq2Map = kfldrq2Pair?.second,
                    kfmiopMaxEncodable = kfmiopMaxEncodable,
                    boostControlMode = boostMode,
                )
            )
        ) { "Optimizer is not supported for ECU platform ${engine.platform.name}" }

        engine.latestDeltas.clear()
        val proposedWrites = mutableListOf<Pair<TableDefinition, Map3d>>()
        val wantedTargets = args.strList("targets").map { it.uppercase(Locale.ROOT) }.toSet()

        fun registerDelta(name: String, pair: Pair<TableDefinition, Map3d>?, delta: MapDelta?) {
            if (pair == null || delta == null || delta.cellsWithData <= 0) return
            engine.latestDeltas[name] = pair.first to delta
            engine.pendingProposals[name] = pair.first to delta.suggested
            if (wantedTargets.isEmpty() || name in wantedTargets) {
                val writeMap = if (name == "KFMIOP") {
                    ecuModule.physics.denormalizeKfmiopForWrite(delta.suggested, pair.first)
                } else {
                    delta.suggested
                }
                proposedWrites += pair.first to writeMap
            }
        }
        registerDelta("KFLDRL", kfldrlPair, result.suggestedMaps.kfldrl)
        registerDelta("KFLDIMX", kfldimxPair, result.suggestedMaps.kfldimx)
        registerDelta("KFPBRK", kfpbrkPair, result.suggestedMaps.kfpbrk)
        registerDelta("KFMIOP", kfmiopPair, result.suggestedMaps.kfmiop)
        registerDelta("KFMIRL", kfmirlPair, result.suggestedMaps.kfmirl)

        val writeRes = if ((apply || dryRun) && proposedWrites.isNotEmpty()) {
            engine.commitMultiTableBatch(proposedWrites, dryRun = dryRun)
        } else null

        val meanAbsBoostErr = result.pressureErrors.map { abs(it.second) }.takeIf { it.isNotEmpty() }?.average()
        val maxAbsBoostErr = result.pressureErrors.maxOfOrNull { abs(it.second) }
        val meanAbsLoadErr = result.loadErrors.map { abs(it.second) }.takeIf { it.isNotEmpty() }?.average()
        val chain = result.chainDiagnosis
        return okObj {
            put("platform", engine.platform.name)
            put("boost_control_mode", result.boostControlMode.name)
            put("detected_boost_control_mode", result.detectedBoostControlMode.name)
            result.kfldimxNote?.let { put("kfldimx_note", it) }
            put("wot_samples", result.wotEntries.size)
            put("pulls_detected", result.pulls.size)
            put("mean_abs_boost_error_mbar", num(meanAbsBoostErr, 1))
            put("max_boost_error_mbar", num(maxAbsBoostErr, 1))
            put("mean_abs_load_error_pct", num(meanAbsLoadErr, 1))
            put("dominant_error", chain.dominantError.name)
            put("on_target_pct", num(chain.onTargetPercent, 1))
            put("boost_shortfall_pct", num(chain.boostShortfallPercent, 1))
            put("torque_capped_pct", num(chain.torqueCappedPercent, 1))
            putJsonArray("suggested_maps") {
                engine.latestDeltas.forEach { (name, pair) ->
                    val (_, delta) = pair
                    addJsonObject {
                        put("map", name)
                        put("cells_with_data", delta.cellsWithData)
                        put("total_cells", delta.totalCells)
                        put("avg_samples_per_cell", num(delta.avgSamplesPerModifiedCell, 1))
                    }
                }
            }
            put("recommendations", JsonArray(chain.recommendations.map { JsonPrimitive(it) }))
            put("warnings", JsonArray(result.warnings.map { JsonPrimitive(it) }))
            writeRes?.let { put("write_result", it) }
        }
    }
}
