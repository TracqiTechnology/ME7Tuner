package agent

import agent.AgentJson.bool
import agent.AgentJson.dbl
import agent.AgentJson.dblList
import agent.AgentJson.doubleArrayJson
import agent.AgentJson.errorObj
import agent.AgentJson.int
import agent.AgentJson.intList
import agent.AgentJson.matrixJson
import agent.AgentJson.num
import agent.AgentJson.obj
import agent.AgentJson.objList
import agent.AgentJson.okObj
import agent.AgentJson.reqDbl
import agent.AgentJson.reqStr
import agent.AgentJson.str
import agent.AgentJson.strList
import data.contract.Me7LogFileContract
import data.logs.LogDetector
import data.logs.LogKind
import data.logs.RevisionLogStore
import data.model.EcuPlatform
import data.parser.a2l.A2lParser
import data.parser.bin.BinParser
import data.parser.csv.WinOlsCsvDefinitionAdapter
import data.parser.csv.WinOlsCsvParser
import data.parser.kp.KpDefinitionAdapter
import data.parser.kp.KpHintParser
import data.parser.me7log.Me7LogParser
import data.parser.med17log.Med17LogParser
import data.parser.xdf.SharedAxisQuery
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import data.project.Car
import data.project.CurrentProject
import data.project.ProjectStore
import data.project.draft.Draft
import data.project.draft.DraftCar
import data.project.draft.Drafts
import data.writer.BinWriter
import data.writer.SharedAxisBatch
import data.writer.XdfPatchWriter
import domain.math.map.Map3d
import domain.model.logplotter.*
import domain.model.me7.Hack5120Mode
import domain.model.me7.Me7Checksum
import domain.model.optimizer.MapDelta
import domain.model.optimizer.OptimizerCalculator
import domain.model.pfi.FuelRailDiagnostics
import domain.model.plsol.Plsol
import domain.model.sharedaxis.SharedAxisWritePlanner
import domain.model.simulator.Me7Simulator
import domain.model.simulator.MechanicalLimitDetector
import domain.model.simulator.PidSimulator
import domain.model.simulator.plant.*
import kotlinx.serialization.json.*
import java.io.File
import java.io.FileInputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import kotlin.math.abs

/**
 * Shared headless stateful tuning & analysis engine backing BOTH:
 *  - [MxTMcpServer] (`MxT --mcp`, zero-dependency stdio JSON-RPC 2.0 MCP server)
 *  - [cli.MxTCli] (`./gradlew cli` / `MxT --cli`, interactive REPL & one-shot `--json` CLI)
 *
 * Keeps parsed BIN maps, multi-format definitions (`.xdf`, `.kp`, `.a2l`, `.csv`), loaded logs,
 * Virtual Dyno vehicle profile, custom ETs, and calibrated 50 Hz engine plant warm in memory across
 * calls so multi-step agent tuning sessions run in milliseconds per step with zero Compose/AWT dependency.
 *
 * Safety invariant: writes NEVER mutate a flashed/finished revision or original standalone BIN.
 * All BIN writes go strictly to an open Draft BIN (with `dry_run` preview, `SharedAxisBatch`
 * sibling resampling, and `BinWriter` round-trip encode verification).
 */
class MxTAgentEngine(
    private val storeRoot: File = ProjectStore.appDataDir(),
) {
    init {
        runCatching { data.preferences.logheaderdefinition.LogHeaderPreference.loadHeaders() }
    }

    private val lock = Any()

    internal val store: ProjectStore by lazy {
        ProjectStore(storeRoot).also { CurrentProject.useStore(it) }
    }
    internal val logStore: RevisionLogStore by lazy { RevisionLogStore(store) }

    // ── Active Session State ──────────────────────────────────────────────
    internal var activeCarId: String? = null
    internal var activeRevisionNumber: Int? = null
    internal var activeDraft: Draft? = null
    internal var standaloneDraftBin: File? = null
    internal var baseBinFile: File? = null
    internal var activeBinFile: File? = null
    internal var definitionFile: File? = null
    internal var definitionFormat: String? = null
    internal var platform: EcuPlatform = EcuPlatform.ME7
    internal var hack5120: Boolean = false

    internal var tableDefs: List<TableDefinition> = emptyList()
    internal var mapList: List<Pair<TableDefinition, Map3d>> = emptyList()

    /** Loaded log file paths in the current session (reused across Plotter, Calibrators, Optimizer & Plant Sim). */
    internal var loadedLogFiles: MutableList<File> = mutableListOf()
    internal var loadedAfrFiles: MutableList<File> = mutableListOf()
    internal var loadedLogTables: List<LogTable> = emptyList()
    internal var cachedMe7LogMap: Map<Me7LogFileContract.Header, List<Double>>? = null
    internal var cachedMed17LogMap: Map<data.contract.Med17LogFileContract.Header, List<Double>>? = null

    /** Virtual Dyno profile & custom ET specs (persisted across turns in the session). */
    internal var dynoProfile: VehicleDynoProfile = VehicleDynoProfile.B5_S4
    internal var pullFilter: PullFilterConfig = PullFilterConfig()
    internal var etRanges: MutableList<EtRangeSpec> = EtRangeSpec.DEFAULTS.toMutableList()

    /** Latest computed calibration suggestions staged in memory (e.g. KFMIOP -> KFMIRL chaining). */
    internal val pendingProposals: MutableMap<String, Pair<TableDefinition, Map3d>> = linkedMapOf()
    internal val latestDeltas: MutableMap<String, Pair<TableDefinition, MapDelta>> = linkedMapOf()

    /** Cached calibrated 50 Hz plant model (invalidated when base BIN or logs change). */
    internal var cachedPlant: EnginePlantModel? = null

    // ── Public Tool Entrypoint (Dispatched by both MCP & CLI) ─────────────

    fun callTool(name: String, args: JsonObject): JsonObject = synchronized(lock) {
        try {
            when (name) {
                "mxt_status" -> status()
                "mxt_project" -> project(args)
                "mxt_load_ecu" -> loadEcu(args)
                "mxt_inspect_map" -> inspectMap(args)
                "mxt_logs" -> logs(args)
                "mxt_dyno" -> dyno(args)
                "mxt_aggregate_sets" -> aggregateSets(args)
                "mxt_calibrate_me7" -> MxTAgentCalibrators.calibrateMe7(this, args)
                "mxt_calibrate_med17" -> MxTAgentCalibrators.calibrateMed17(this, args)
                "mxt_optimize" -> MxTAgentCalibrators.optimize(this, args)
                "mxt_simulate" -> simulate(args)
                "mxt_write_map" -> writeMap(args)
                "mxt_checksum" -> checksum(args)
                "mxt_export" -> export(args)
                else -> errorObj("Unknown tool: $name", code = "unknown_tool")
            }
        } catch (e: Exception) {
            errorObj(e.message ?: e.javaClass.simpleName, code = e.javaClass.simpleName)
        }
    }

    // ── 1. Session Status ─────────────────────────────────────────────────

    fun status(): JsonObject = okObj {
        val car = activeCarId?.let { id -> store.cars.value.firstOrNull { it.id == id } }
        put("platform", platform.name)
        put("hack_5120", hack5120)
        put("store_dir", storeRoot.absolutePath)
        if (car != null) {
            putJsonObject("car") {
                put("id", car.id)
                put("name", car.name)
                put("family", car.family.name)
                put("part_number", car.partNumber)
                put("active_revision", activeRevisionNumber)
                put("revisions_count", car.revisions.size)
            }
        } else {
            put("car", JsonNull)
        }
        put("base_bin", baseBinFile?.absolutePath)
        put("active_bin", activeBinFile?.absolutePath)
        put("is_draft_open", writableDraftBin() != null)
        put("draft_bin", writableDraftBin()?.absolutePath)
        activeDraft?.let { d ->
            putJsonObject("draft") {
                put("number", d.number)
                put("parent", d.parent)
                put("bin_path", d.binFile.absolutePath)
            }
        }
        put("definition_file", definitionFile?.absolutePath)
        put("definition_format", definitionFormat)
        put("maps_loaded", mapList.size)
        put("logs_loaded", loadedLogFiles.size)
        put("afr_logs_loaded", loadedAfrFiles.size)
        put("pending_proposals", JsonArray(pendingProposals.keys.map { JsonPrimitive(it) }))
        putJsonObject("dyno_profile") {
            put("name", dynoProfile.name)
            put("curb_weight_lb", num(dynoProfile.curbWeightLb, 1))
            put("occupant_lb", num(dynoProfile.occupantCargoLb, 1))
            put("drag_cd", num(dynoProfile.dragCoefficientCd, 3))
            put("frontal_area_m2", num(dynoProfile.frontalAreaM2, 3))
            put("tire_size", dynoProfile.tireSizeSpec)
            put("tire_diameter_mm", num(dynoProfile.tireDiameterMm, 1))
            put("final_drive", num(dynoProfile.finalDriveRatio, 3))
            put("drivetrain_loss_pct", num(dynoProfile.drivetrainLossPct, 1))
            put("correction_standard", dynoProfile.correctionStandard.name)
            put("require_logged_data_for_sae", dynoProfile.requireLoggedDataForSae)
        }
    }

    // ── 2. Project Store & Draft Lifecycle ────────────────────────────────

    fun listCarsResource(): JsonObject = okObj {
        store.reload()
        val customers = store.customers.value.associateBy { it.id }
        putJsonArray("cars") {
            for (car in store.cars.value) {
                val dc = DraftCar(car.id, store.carDir(car.id))
                val draft = Drafts.draftOf(dc)
                addJsonObject {
                    put("id", car.id)
                    put("name", car.name)
                    put("customer", customers[car.customerId]?.name ?: car.customerId)
                    put("family", car.family.name)
                    put("part_number", car.partNumber)
                    put("hack_5120", car.hack5120)
                    put("active_revision", car.activeRevision)
                    put("open_draft", draft?.let { "R${it.number} (from R${it.parent})" })
                    putJsonArray("revisions") {
                        for (rev in car.revisions.sortedBy { it.number }) {
                            addJsonObject {
                                put("number", rev.number)
                                put("name", rev.name)
                                put("parent", rev.parent)
                                put("on_the_car", rev.onTheCar)
                                put("flashed_on", rev.flashedOn?.toString())
                                put("log_count", logStore.count(car.id, rev.number))
                            }
                        }
                    }
                }
            }
        }
    }

    fun project(args: JsonObject): JsonObject {
        val action = args.reqStr("action").lowercase(Locale.ROOT)
        return when (action) {
            "list_cars" -> listCarsResource()

            "open_car" -> {
                store.reload()
                val carId = args.str("car_id")
                val carName = args.str("car_name")
                val car = when {
                    carId != null -> store.cars.value.firstOrNull { it.id == carId }
                    carName != null -> store.cars.value.firstOrNull { it.name.equals(carName, ignoreCase = true) }
                        ?: store.cars.value.firstOrNull { it.name.contains(carName, ignoreCase = true) }
                    else -> store.cars.value.firstOrNull()
                } ?: throw IllegalArgumentException("Car not found (car_id=$carId, car_name=$carName)")

                val revNum = args.int("revision")
                    ?: car.activeRevision
                    ?: car.revisions.firstOrNull { it.onTheCar }?.number
                    ?: car.revisions.maxOfOrNull { it.number }
                val dc = DraftCar(car.id, store.carDir(car.id))
                val existingDraft = Drafts.draftOf(dc)

                val defFile = resolveCarDefinitionFile(car, revNum)
                val binToLoad = when {
                    args.bool("open_draft", default = true) && existingDraft != null -> existingDraft.binFile
                    revNum != null -> store.revisionBin(car.id, revNum)
                    car.workingBin != null -> File(car.workingBin)
                    else -> null
                }
                val baseBin = revNum?.let { store.revisionBin(car.id, it) }?.takeIf { it.isFile }
                    ?: existingDraft?.let { store.revisionBin(car.id, it.parent) }?.takeIf { it.isFile }
                    ?: binToLoad

                activeCarId = car.id
                activeRevisionNumber = revNum
                activeDraft = if (binToLoad == existingDraft?.binFile) existingDraft else null
                standaloneDraftBin = null
                platform = car.family
                hack5120 = car.hack5120
                dynoProfile = VehicleDynoProfile.defaultFor(car.family)

                if (defFile != null && binToLoad != null && binToLoad.isFile) {
                    loadDefinitionsAndBin(defFile, binToLoad, baseBin, car.family, car.hack5120)
                }

                // Auto-attach logs from the target revision (or all revisions if none on target)
                val revLogs = if (revNum != null) logStore.list(car.id, revNum).map { it.file } else emptyList()
                val initialLogs = revLogs.ifEmpty { logStore.listCar(car).values.flatten().map { it.file } }
                if (initialLogs.isNotEmpty() && args.bool("load_logs", default = true)) {
                    setLogFiles(initialLogs, replace = true)
                }

                okObj {
                    put("action", "open_car")
                    put("car_id", car.id)
                    put("car_name", car.name)
                    put("family", car.family.name)
                    put("revision", revNum)
                    put("open_draft", activeDraft?.let { "R${it.number}" })
                    put("definition", defFile?.name)
                    put("maps_loaded", mapList.size)
                    put("logs_loaded", loadedLogFiles.size)
                }
            }

            "create_draft" -> {
                val carId = args.str("car_id") ?: activeCarId
                if (carId != null) {
                    val car = store.cars.value.firstOrNull { it.id == carId }
                        ?: throw IllegalArgumentException("Car not found: $carId")
                    val fromParent = args.int("from_revision") ?: activeRevisionNumber
                    val dc = DraftCar(car.id, store.carDir(car.id))
                    val draft = Drafts.draftOf(dc) ?: Drafts.create(dc, fromParent = fromParent)
                    activeCarId = car.id
                    activeDraft = draft
                    standaloneDraftBin = null
                    baseBinFile = store.revisionBin(car.id, draft.parent)
                    activeBinFile = draft.binFile
                    reparseActiveBin()
                    okObj {
                        put("action", "create_draft")
                        put("mode", "project")
                        put("draft_number", draft.number)
                        put("parent_revision", draft.parent)
                        put("draft_bin", draft.binFile.absolutePath)
                        put("maps_loaded", mapList.size)
                    }
                } else {
                    // Standalone draft copy so standalone BINs are never mutated in place!
                    val base = baseBinFile ?: activeBinFile
                        ?: throw IllegalArgumentException("Load an ECU BIN first via mxt_load_ecu or open a project car.")
                    val outFile = args.str("draft_path")?.let { File(it) }
                        ?: File(base.parentFile, "${base.nameWithoutExtension}.draft.bin")
                    outFile.parentFile?.mkdirs()
                    Files.copy(base.toPath(), outFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
                    outFile.setWritable(true)
                    standaloneDraftBin = outFile
                    activeBinFile = outFile
                    reparseActiveBin()
                    okObj {
                        put("action", "create_draft")
                        put("mode", "standalone")
                        put("base_bin", base.absolutePath)
                        put("draft_bin", outFile.absolutePath)
                        put("maps_loaded", mapList.size)
                    }
                }
            }

            "diff_draft" -> diffDraft()

            "finish_draft" -> {
                val name = args.reqStr("name")
                val carId = activeCarId
                    ?: throw IllegalArgumentException("finish_draft requires an open project car; standalone drafts are already saved at ${standaloneDraftBin?.absolutePath}")
                val car = store.cars.value.firstOrNull { it.id == carId }
                    ?: throw IllegalArgumentException("Active car not found: $carId")
                val dc = DraftCar(car.id, store.carDir(car.id))
                val finished = Drafts.finish(dc, name)
                activeDraft = null
                activeRevisionNumber = finished.number
                baseBinFile = finished.binFile
                activeBinFile = finished.binFile
                reparseActiveBin()
                okObj {
                    put("action", "finish_draft")
                    put("revision_number", finished.number)
                    put("name", finished.name)
                    put("bin_path", finished.binFile.absolutePath)
                }
            }

            "discard_draft" -> {
                val carId = activeCarId
                if (carId != null && activeDraft != null) {
                    val car = store.cars.value.first { it.id == carId }
                    val draftDir = File(store.carDir(car.id), "draft")
                    draftDir.walkBottomUp().forEach { it.setWritable(true); it.delete() }
                    val parentBin = store.revisionBin(car.id, activeDraft!!.parent)
                    activeDraft = null
                    activeBinFile = parentBin
                    baseBinFile = parentBin
                    reparseActiveBin()
                    okObj {
                        put("action", "discard_draft")
                        put("reverted_to_bin", parentBin.absolutePath)
                    }
                } else if (standaloneDraftBin != null) {
                    val old = standaloneDraftBin!!
                    old.delete()
                    standaloneDraftBin = null
                    activeBinFile = baseBinFile
                    reparseActiveBin()
                    okObj {
                        put("action", "discard_draft")
                        put("deleted_draft", old.absolutePath)
                    }
                } else {
                    errorObj("No open draft to discard", code = "no_draft")
                }
            }

            else -> errorObj("Unknown project action '$action'. Use: list_cars, open_car, create_draft, diff_draft, finish_draft, discard_draft")
        }
    }

    internal fun diffDraft(): JsonObject {
        val base = baseBinFile ?: return errorObj("No base BIN loaded", code = "no_base_bin")
        val cand = writableDraftBin() ?: activeBinFile ?: return errorObj("No draft BIN open", code = "no_draft")
        if (base.canonicalFile == cand.canonicalFile) {
            return okObj {
                put("changed_bytes", 0)
                put("map_changes", JsonArray(emptyList()))
                put("note", "Active BIN is identical to base BIN (no draft modifications yet).")
            }
        }
        val bBytes = base.readBytes()
        val cBytes = cand.readBytes()
        var diffCount = 0
        val minLen = minOf(bBytes.size, cBytes.size)
        for (i in 0 until minLen) if (bBytes[i] != cBytes[i]) diffCount++
        diffCount += abs(bBytes.size - cBytes.size)

        val baseSnap = EcuCalibrationSnapshot.fromBin(base, tableDefs, platform, label = base.name, hack5120 = hack5120)
        val candSnap = EcuCalibrationSnapshot.fromBin(cand, tableDefs, platform, label = cand.name, hack5120 = hack5120)
        val changes = baseSnap.diffAgainst(candSnap)

        return okObj {
            put("base_bin", base.absolutePath)
            put("draft_bin", cand.absolutePath)
            put("changed_bytes", diffCount)
            put("changed_maps_count", changes.size)
            putJsonArray("map_changes") {
                for (ch in changes) {
                    addJsonObject {
                        put("map", ch.mapName)
                        put("unit", ch.unit)
                        put("changed_cells", ch.cellsChanged)
                        put("total_cells", ch.totalCells)
                        put("axis_changed", ch.axesChanged)
                        put("max_signed_delta", num(ch.maxSignedDelta, 4))
                        put("mean_signed_delta", num(ch.meanSignedDelta, 4))
                    }
                }
            }
        }
    }

    // ── 3. Standalone / Multi-Format ECU Loading ──────────────────────────

    fun loadEcu(args: JsonObject): JsonObject {
        val defPath = args.reqStr("definition_path")
        val binPath = args.reqStr("bin_path")
        val defFile = File(defPath)
        val binFile = File(binPath)
        require(defFile.isFile) { "Definition file not found: $defPath" }
        require(binFile.isFile) { "BIN file not found: $binPath" }

        val plat = args.str("platform")?.let { parsePlatform(it) } ?: inferPlatform(defFile, binFile)
        val is5120 = args.bool("hack_5120", default = false)

        activeCarId = null
        activeRevisionNumber = null
        activeDraft = null
        standaloneDraftBin = null
        dynoProfile = VehicleDynoProfile.defaultFor(plat)

        loadDefinitionsAndBin(defFile, binFile, binFile, plat, is5120)

        // Optional auto-create writable draft copy if caller requested it
        if (args.bool("create_draft", default = false)) {
            val draftPath = args.str("draft_path")?.let { File(it) }
                ?: File(binFile.parentFile, "${binFile.nameWithoutExtension}.draft.bin")
            Files.copy(binFile.toPath(), draftPath.toPath(), StandardCopyOption.REPLACE_EXISTING)
            draftPath.setWritable(true)
            standaloneDraftBin = draftPath
            activeBinFile = draftPath
            reparseActiveBin()
        }

        val hint5120 = if (ecu.registry.EcuModules.forPlatform(platform).workflow.capabilities.has5120Hack) {
            Hack5120Mode.detectHintFromBin(mapList)
        } else null

        return okObj {
            put("bin", binFile.absolutePath)
            put("draft_bin", standaloneDraftBin?.absolutePath)
            put("definition", defFile.absolutePath)
            put("definition_format", definitionFormat)
            put("platform", platform.name)
            put("hack_5120", hack5120)
            put("hack_5120_detected_hint", hint5120)
            put("definitions_count", tableDefs.size)
            put("maps_parsed", mapList.size)
            putJsonArray("key_maps_found") {
                val keys = ecu.registry.EcuModules.forPlatform(platform).mapCatalog.agentKeyMapNames
                for (k in keys) {
                    if (findMap(k) != null) add(k)
                }
            }
        }
    }

    internal fun loadDefinitionsAndBin(
        defFile: File,
        binFile: File,
        baseBin: File?,
        plat: EcuPlatform,
        is5120: Boolean,
    ) {
        val ext = defFile.extension.lowercase(Locale.ROOT)
        val defs: List<TableDefinition> = when (ext) {
            "xdf" -> FileInputStream(defFile).use { XdfParser.parseToList(it).second }
            "kp" -> KpDefinitionAdapter.toTableDefinitions(KpHintParser.parseFileDefinitions(defFile))
            "a2l" -> A2lParser.parse(defFile).toTableDefinitions()
            "csv" -> WinOlsCsvDefinitionAdapter.toTableDefinitions(WinOlsCsvParser.parseFile(defFile))
            else -> throw IllegalArgumentException("Unsupported definition extension '.$ext' (supported: .xdf, .kp, .a2l, .csv)")
        }
        val parsed = FileInputStream(binFile).use { BinParser.parseToList(it, defs) }
        definitionFile = defFile
        definitionFormat = ext
        baseBinFile = baseBin ?: binFile
        activeBinFile = binFile
        platform = plat
        hack5120 = is5120 || (ecu.registry.EcuModules.forPlatform(plat).workflow.capabilities.has5120Hack && Hack5120Mode.detectHintFromBin(parsed) != null)
        tableDefs = defs
        mapList = parsed
        cachedPlant = null
        pendingProposals.clear()
    }

    internal fun reparseActiveBin() {
        val bin = activeBinFile ?: return
        if (tableDefs.isEmpty() || !bin.isFile) return
        mapList = FileInputStream(bin).use { BinParser.parseToList(it, tableDefs) }
    }

    // ── 4. Map Inspection & What-If ───────────────────────────────────────

    fun inspectMap(args: JsonObject): JsonObject {
        require(mapList.isNotEmpty()) { "No ECU maps loaded. Call mxt_load_ecu or mxt_project(action='open_car') first." }
        val action = args.str("action")?.lowercase(Locale.ROOT) ?: "get"
        return when (action) {
            "list" -> {
                val filter = args.str("filter")?.lowercase(Locale.ROOT)
                val limit = (args.int("limit") ?: 100).coerceIn(1, 2000)
                val matched = mapList.filter { (d, _) ->
                    filter == null || d.tableName.lowercase(Locale.ROOT).contains(filter) ||
                        d.tableDescription.lowercase(Locale.ROOT).contains(filter)
                }
                okObj {
                    put("total_maps", mapList.size)
                    put("matched_count", matched.size)
                    put("returned_count", minOf(matched.size, limit))
                    putJsonArray("maps") {
                        for ((d, m) in matched.take(limit)) {
                            addJsonObject {
                                put("name", d.tableName)
                                put("description", d.tableDescription)
                                put("rows", m.zAxis.size)
                                put("cols", m.zAxis.firstOrNull()?.size ?: 0)
                                put("unit", d.zAxis.unit)
                                put("address_hex", "0x${d.zAxis.address.toString(16)}")
                                put("size_bits", d.zAxis.sizeBits)
                                put("signed", d.zAxis.isSigned)
                            }
                        }
                    }
                }
            }

            "get", "read" -> {
                val name = args.reqStr("map_name")
                val (def, map) = findMap(name) ?: throw IllegalArgumentException("Map not found: $name")
                val includeValues = args.bool("include_values", default = true)
                val maxRows = args.int("max_rows") ?: 64
                val sharedNames = listOfNotNull(def.xAxis, def.yAxis)
                    .flatMap { ax -> SharedAxisQuery.sharingTables(tableDefs, ax, def.tableName) }
                    .distinct()
                okObj {
                    put("name", def.tableName)
                    put("description", def.tableDescription)
                    put("unit", def.zAxis.unit)
                    put("address_hex", "0x${def.zAxis.address.toString(16)}")
                    put("size_bits", def.zAxis.sizeBits)
                    put("signed", def.zAxis.isSigned)
                    put("equation", def.zAxis.equation)
                    put("rows", map.zAxis.size)
                    put("cols", map.zAxis.firstOrNull()?.size ?: 0)
                    put("x_unit", def.xAxis?.unit ?: "")
                    put("y_unit", def.yAxis?.unit ?: "")
                    put("x_axis", doubleArrayJson(map.xAxis, 4))
                    put("y_axis", doubleArrayJson(map.yAxis, 4))
                    if (includeValues) {
                        put("z_values", matrixJson(map.zAxis, 4, maxRows = maxRows))
                        if (map.zAxis.size > maxRows) {
                            put("truncated_rows", map.zAxis.size - maxRows)
                        }
                    }
                    putJsonArray("shared_axis_tables") {
                        sharedNames.forEach { add(it) }
                    }
                }
            }

            "cell" -> {
                val name = args.reqStr("map_name")
                val x = args.reqDbl("x")
                val y = args.dbl("y") ?: 0.0
                val (def, map) = findMap(name) ?: throw IllegalArgumentException("Map not found: $name")
                val col = nearestIdx(map.xAxis, x)
                val row = nearestIdx(map.yAxis, y)
                val v = map.zAxis.getOrNull(row)?.getOrNull(col)
                    ?: throw IllegalArgumentException("Cell ($row, $col) out of bounds for ${def.tableName}")
                okObj {
                    put("map", def.tableName)
                    put("row", row)
                    put("col", col)
                    put("x_breakpoint", num(map.xAxis.getOrNull(col), 4))
                    put("y_breakpoint", num(map.yAxis.getOrNull(row), 4))
                    put("value", num(v, 5))
                    put("unit", def.zAxis.unit)
                }
            }

            "lookup" -> {
                val name = args.reqStr("map_name")
                val x = args.reqDbl("x")
                val y = args.dbl("y") ?: 0.0
                val (def, map) = findMap(name) ?: throw IllegalArgumentException("Map not found: $name")
                val v = map.lookup(x, y)
                okObj {
                    put("map", def.tableName)
                    put("x", num(x, 4))
                    put("y", num(y, 4))
                    put("interpolated_value", num(v, 5))
                    put("unit", def.zAxis.unit)
                }
            }

            "axis" -> {
                val name = args.reqStr("map_name")
                val (def, map) = findMap(name) ?: throw IllegalArgumentException("Map not found: $name")
                okObj {
                    put("map", def.tableName)
                    put("x_unit", def.xAxis?.unit ?: "")
                    put("x_address_hex", def.xAxis?.let { "0x${it.address.toString(16)}" })
                    put("x_size_bits", def.xAxis?.sizeBits)
                    put("x_axis", doubleArrayJson(map.xAxis, 4))
                    put("y_unit", def.yAxis?.unit ?: "")
                    put("y_address_hex", def.yAxis?.let { "0x${it.address.toString(16)}" })
                    put("y_size_bits", def.yAxis?.sizeBits)
                    put("y_axis", doubleArrayJson(map.yAxis, 4))
                }
            }

            else -> errorObj("Unknown inspect_map action '$action'. Use: list, get, cell, lookup, axis")
        }
    }

    // ── 5. Safe Draft Write Engine ────────────────────────────────────────

    fun writeMap(args: JsonObject): JsonObject {
        require(mapList.isNotEmpty()) { "No ECU maps loaded." }
        val mapName = args.reqStr("map_name")
        val dryRun = args.bool("dry_run", default = false)
        val allowSharedAxis = args.bool("confirm_shared_axes", default = true)

        val (def, currentMap) = findMap(mapName)
            ?: throw IllegalArgumentException("Map not found: $mapName")
        val updated = Map3d(currentMap)

        // Optional axis updates
        args.dblList("x_axis").takeIf { it.isNotEmpty() }?.let { newX ->
            require(newX.size == updated.xAxis.size) {
                "x_axis length (${newX.size}) must match ${def.tableName}'s xAxis length (${updated.xAxis.size})"
            }
            updated.xAxis = newX.toTypedArray()
        }
        args.dblList("y_axis").takeIf { it.isNotEmpty() }?.let { newY ->
            require(newY.size == updated.yAxis.size) {
                "y_axis length (${newY.size}) must match ${def.tableName}'s yAxis length (${updated.yAxis.size})"
            }
            updated.yAxis = newY.toTypedArray()
        }

        // Optional full Z-matrix or scalar value or cell edits or multiplicative scale
        args.dbl("scalar_value")?.let { sVal ->
            if (updated.zAxis.isNotEmpty() && updated.zAxis[0].isNotEmpty()) {
                updated.zAxis[0][0] = sVal
            }
        }
        args.dbl("scale_factor")?.let { factor ->
            for (r in updated.zAxis.indices) {
                for (c in updated.zAxis[r].indices) {
                    updated.zAxis[r][c] = updated.zAxis[r][c] * factor
                }
            }
        }
        args.dbl("add_offset")?.let { delta ->
            for (r in updated.zAxis.indices) {
                for (c in updated.zAxis[r].indices) {
                    updated.zAxis[r][c] = updated.zAxis[r][c] + delta
                }
            }
        }
        args.objList("edits").forEach { edit ->
            val r = edit.int("row") ?: edit.dbl("y")?.let { nearestIdx(updated.yAxis, it) }
                ?: throw IllegalArgumentException("Each edit needs 'row' or 'y'")
            val c = edit.int("col") ?: edit.dbl("x")?.let { nearestIdx(updated.xAxis, it) }
                ?: throw IllegalArgumentException("Each edit needs 'col' or 'x'")
            val v = edit.reqDbl("value")
            require(r in updated.zAxis.indices && c in updated.zAxis[r].indices) {
                "Edit ($r, $c) out of bounds for ${def.tableName} (${updated.zAxis.size}x${updated.zAxis.firstOrNull()?.size ?: 0})"
            }
            updated.zAxis[r][c] = v
        }
        args["z_values"]?.takeIf { it is JsonArray }?.jsonArray?.let { rowsArr ->
            require(rowsArr.size == updated.zAxis.size) {
                "z_values row count (${rowsArr.size}) must match ${def.tableName} (${updated.zAxis.size})"
            }
            for (r in rowsArr.indices) {
                val colsArr = rowsArr[r].jsonArray
                require(colsArr.size == updated.zAxis[r].size) {
                    "z_values row $r col count (${colsArr.size}) must match ${def.tableName} (${updated.zAxis[r].size})"
                }
                for (c in colsArr.indices) {
                    updated.zAxis[r][c] = colsArr[c].jsonPrimitive.double
                }
            }
        }

        return commitOrPreviewBatch(
            primary = def to updated,
            currentPrimary = currentMap,
            dryRun = dryRun,
            confirmSharedAxes = allowSharedAxis,
        )
    }

    internal fun commitOrPreviewBatch(
        primary: Pair<TableDefinition, Map3d>,
        currentPrimary: Map3d?,
        dryRun: Boolean,
        confirmSharedAxes: Boolean = true,
    ): JsonObject {
        val (def, newMap) = primary
        val draftBin = writableDraftBin()
        if (!dryRun && draftBin == null) {
            return errorObj(
                "Refusing to write '${def.tableName}': no open draft BIN. " +
                    "Call mxt_project(action='create_draft') first so flashed/base revisions are never modified.",
                code = "draft_required",
            )
        }
        val targetFile = draftBin ?: activeBinFile
            ?: return errorObj("No BIN file loaded", code = "no_bin")

        val impacts = SharedAxisQuery.affectedTables(tableDefs, def, newMap, currentPrimary)
        val siblingNames = impacts.flatMap { it.affectedTables }.distinct()
        if (siblingNames.isNotEmpty() && !confirmSharedAxes) {
            return errorObj(
                "Shared axis write affects siblings: ${siblingNames.joinToString()}. " +
                    "Re-run with confirm_shared_axes=true to resample and write them atomically.",
                code = "shared_axis_confirmation_required",
            )
        }

        val siblingDefs = impacts.flatMap { imp ->
            val ax = if (imp.axisLabel == "x") def.xAxis else def.yAxis
            if (ax != null) SharedAxisQuery.sharingDefinitions(tableDefs, ax, def) else emptyList()
        }.distinctBy { it.tableName to it.zAxis.address }
        val siblings = siblingDefs.mapNotNull { sdef ->
            mapList.firstOrNull { (d, _) -> d.tableName == sdef.tableName && d.zAxis.address == sdef.zAxis.address }
        }

        val batch = SharedAxisWritePlanner.refuseUnreliableKpResample(
            SharedAxisBatch.build(def to newMap, siblings),
            listOf(def)
        )

        // Always validate encode + round-trip via BinWriter.checkBatch BEFORE touching disk!
        val beforeBytes = targetFile.readBytes()
        BinWriter.checkBatch(targetFile, batch)

        val cellDelta = summarizeMapDelta(currentPrimary, newMap)

        if (dryRun) {
            return okObj {
                put("dry_run", true)
                put("written", false)
                put("target_bin", targetFile.absolutePath)
                put("primary_map", def.tableName)
                put("batch_maps", JsonArray(batch.map { JsonPrimitive(it.first.tableName) }))
                put("shared_axis_siblings", JsonArray(siblingNames.map { JsonPrimitive(it) }))
                put("changed_cells", cellDelta.changedCells)
                put("min_delta", num(cellDelta.minDelta, 4))
                put("max_delta", num(cellDelta.maxDelta, 4))
                put("round_trip_valid", true)
            }
        }

        BinWriter.writeBatch(targetFile, batch)
        val csStatus = BinWriter.lastChecksumStatus.value
        val afterBytes = targetFile.readBytes()
        var bytesChanged = 0
        for (i in beforeBytes.indices) if (beforeBytes[i] != afterBytes[i]) bytesChanged++
        reparseActiveBin()

        return okObj {
            put("dry_run", false)
            put("written", true)
            put("target_bin", targetFile.absolutePath)
            put("primary_map", def.tableName)
            put("batch_maps", JsonArray(batch.map { JsonPrimitive(it.first.tableName) }))
            put("shared_axis_siblings", JsonArray(siblingNames.map { JsonPrimitive(it) }))
            put("changed_cells", cellDelta.changedCells)
            put("bytes_changed", bytesChanged)
            put("min_delta", num(cellDelta.minDelta, 4))
            put("max_delta", num(cellDelta.maxDelta, 4))
            put("round_trip_valid", true)
            put("checksum", checksumStatusJson(csStatus))
        }
    }

    internal fun commitMultiTableBatch(
        writes: List<Pair<TableDefinition, Map3d>>,
        dryRun: Boolean,
    ): JsonObject {
        val draftBin = writableDraftBin()
        if (!dryRun && draftBin == null) {
            return errorObj(
                "Refusing to write ${writes.size} table(s): no open draft BIN. Call mxt_project(action='create_draft') first.",
                code = "draft_required",
            )
        }
        val targetFile = draftBin ?: activeBinFile ?: return errorObj("No BIN file loaded", code = "no_bin")
        val plan = SharedAxisWritePlanner.planBatchWithSiblings(
            tableDefinitions = tableDefs,
            tables = mapList,
            binFile = targetFile,
            writes = writes,
            checkBatch = BinWriter::checkBatch
        )
        val fullBatch = plan.buildBatch()
        val beforeBytes = targetFile.readBytes()
        BinWriter.checkBatch(targetFile, fullBatch)
        if (dryRun) {
            return okObj {
                put("dry_run", true)
                put("written", false)
                put("tables_checked", fullBatch.size)
                put("shared_axis_siblings", JsonArray(plan.listEntries.map { JsonPrimitive(it) }))
                put("round_trip_valid", true)
            }
        }
        BinWriter.writeBatch(targetFile, fullBatch)
        val csStatus = BinWriter.lastChecksumStatus.value
        val afterBytes = targetFile.readBytes()
        var bytesChanged = 0
        for (i in beforeBytes.indices) if (beforeBytes[i] != afterBytes[i]) bytesChanged++
        reparseActiveBin()
        return okObj {
            put("dry_run", false)
            put("written", true)
            put("tables_written", fullBatch.size)
            put("shared_axis_siblings", JsonArray(plan.listEntries.map { JsonPrimitive(it) }))
            put("bytes_changed", bytesChanged)
            put("target_bin", targetFile.absolutePath)
            put("round_trip_valid", true)
            put("checksum", checksumStatusJson(csStatus))
        }
    }

    private fun checksumStatusJson(status: BinWriter.ChecksumWriteStatus?): JsonObject = buildJsonObject {
        when (status) {
            is BinWriter.ChecksumWriteStatus.Updated -> {
                put("status", "UPDATED")
                put("all_valid", true)
                put("total_blocks", status.totalBlocks)
                put("fixed_blocks", status.fixedBlocks)
                put("bytes_modified", status.bytesModified)
            }
            is BinWriter.ChecksumWriteStatus.SkippedUnsupported -> {
                put("status", "SKIPPED_UNSUPPORTED")
                put("all_valid", false)
                put("reason", status.reason)
            }
            BinWriter.ChecksumWriteStatus.NotApplicable, null -> {
                put("status", "NOT_APPLICABLE")
            }
        }
    }

    // ── 6. Log Loading, Inspection & Mechanical Limits ────────────────────

    fun logs(args: JsonObject): JsonObject {
        val action = args.str("action")?.lowercase(Locale.ROOT) ?: "list"
        return when (action) {
            "load" -> {
                val replace = args.bool("replace", default = true)
                val files = mutableListOf<File>()
                val afrFiles = mutableListOf<File>()

                args.str("path")?.let { p ->
                    val f = File(p)
                    when {
                        f.isDirectory -> files += AggregateSetAnalyzer.scanLogFilesInFolder(f)
                        f.isFile -> files += f
                        else -> throw IllegalArgumentException("Log path not found: $p")
                    }
                }
                args.strList("paths").forEach { p ->
                    val f = File(p)
                    when {
                        f.isDirectory -> files += AggregateSetAnalyzer.scanLogFilesInFolder(f)
                        f.isFile -> files += f
                        else -> throw IllegalArgumentException("Log path not found: $p")
                    }
                }
                args.str("afr_path")?.let { p ->
                    val f = File(p)
                    require(f.isFile) { "AFR/Zeitronix log not found: $p" }
                    afrFiles += f
                }
                args.int("revision")?.let { rev ->
                    val carId = activeCarId ?: throw IllegalArgumentException("No open car to load revision $rev logs from")
                    files += logStore.list(carId, rev).map { it.file }
                }

                // Auto-separate Zeitronix AFR logs from ECU logs
                val ecuLogs = mutableListOf<File>()
                for (f in files) {
                    val facts = LogDetector.inspect(f)
                    if (facts.kind == LogKind.WIDEBAND_CSV) afrFiles += f else ecuLogs += f
                }

                if (ecuLogs.isNotEmpty() || replace) {
                    setLogFiles(ecuLogs, replace = replace)
                }
                if (afrFiles.isNotEmpty()) {
                    if (replace) loadedAfrFiles.clear()
                    afrFiles.forEach { f -> if (loadedAfrFiles.none { it.canonicalPath == f.canonicalPath }) loadedAfrFiles += f }
                }

                okObj {
                    put("action", "load")
                    put("ecu_logs_loaded", loadedLogFiles.size)
                    put("afr_logs_loaded", loadedAfrFiles.size)
                    putJsonArray("files") {
                        loadedLogTables.forEach { t ->
                            addJsonObject {
                                put("label", t.label)
                                put("rows", t.rowCount)
                                put("channels", t.channels.size)
                                put("has_baro", t.canonical(CanonicalSignal.BARO_MBAR) != null)
                                put("has_ambient", t.canonical(CanonicalSignal.AMBIENT_TEMP_C) != null)
                                put("has_vss", t.canonical(CanonicalSignal.SPEED_KMH) != null)
                                put("has_knock", t.channel(DerivedChannelIds.MAX_KNOCK_DEG) != null)
                            }
                        }
                    }
                }
            }

            "list" -> okObj {
                put("ecu_logs_count", loadedLogFiles.size)
                put("afr_logs_count", loadedAfrFiles.size)
                putJsonArray("logs") {
                    loadedLogTables.forEach { t ->
                        addJsonObject {
                            put("id", t.id)
                            put("label", t.label)
                            put("rows", t.rowCount)
                            put("channels", t.channels.size)
                        }
                    }
                }
                putJsonArray("afr_logs") { loadedAfrFiles.forEach { add(it.absolutePath) } }
            }

            "channels" -> {
                val filter = args.str("filter")?.lowercase(Locale.ROOT)
                val seen = LinkedHashMap<String, LogChannel>()
                loadedLogTables.forEach { t -> t.channels.forEach { ch -> seen.putIfAbsent(ch.id, ch) } }
                val matched = seen.values.filter { ch ->
                    filter == null || ch.name.lowercase(Locale.ROOT).contains(filter) ||
                        ch.alias.lowercase(Locale.ROOT).contains(filter)
                }
                okObj {
                    put("count", matched.size)
                    putJsonArray("channels") {
                        matched.take(150).forEach { ch ->
                            addJsonObject {
                                put("id", ch.id)
                                put("name", ch.name)
                                put("alias", ch.alias)
                                put("unit", ch.unit)
                                put("derived", ch.isDerived)
                            }
                        }
                    }
                }
            }

            "limits" -> analyzeMechanicalAndRailLimits()

            else -> errorObj("Unknown logs action '$action'. Use: load, list, channels, limits")
        }
    }

    internal fun setLogFiles(files: List<File>, replace: Boolean) {
        if (replace) loadedLogFiles.clear()
        for (f in files) {
            if (f.isFile && loadedLogFiles.none { it.canonicalPath == f.canonicalPath }) {
                loadedLogFiles += f
            }
        }
        loadedLogTables = loadedLogFiles.mapNotNull { f ->
            runCatching { UniversalLogLoader.load(f, id = f.name, label = f.name, hack5120 = hack5120) }
                .getOrNull()?.takeIf { it.rowCount > 0 }
        }
        cachedMe7LogMap = null
        cachedMed17LogMap = null
        cachedPlant = null
    }

    internal fun analyzeMechanicalAndRailLimits(): JsonObject {
        require(loadedLogFiles.isNotEmpty()) { "No logs loaded. Call mxt_logs(action='load', ...) first." }
        return okObj {
            if (ecu.registry.EcuModules.forPlatform(platform).workflow.capabilities.hasDualInjection) {
                val med17 = ensureMed17LogMap(Med17LogParser.LogType.PFI_SPLIT)
                val rail = FuelRailDiagnostics.analyze(med17)
                put("platform", "MED17")
                putJsonObject("fuel_rail_diagnostics") {
                    put("has_any_data", rail.hasAnyData)
                    put("hpfp_samples", rail.hpfpSampleCount)
                    put("hpfp_min_bar", num(rail.hpfpMinBar, 1))
                    put("hpfp_max_bar", num(rail.hpfpMaxBar, 1))
                    put("hpfp_droop_pct", num(rail.hpfpDroopPct, 1))
                    put("hpfp_warning", rail.hpfpWarning)
                    put("lpfp_samples", rail.lpfpSampleCount)
                    put("lpfp_min_bar", num(rail.lpfpMinBar, 2))
                    put("lpfp_max_bar", num(rail.lpfpMaxBar, 2))
                    put("lpfp_droop_pct", num(rail.lpfpDroopPct, 1))
                    put("lpfp_warning", rail.lpfpWarning)
                }
            } else {
                val me7 = ensureMe7LogMap(Me7LogParser.LogType.OPTIMIZER)
                val filtered = OptimizerCalculator.filterWotEntriesWithOptionalData(me7)
                val limits = MechanicalLimitDetector.detect(
                    wotEntries = filtered.wotEntries,
                    mafValues = filtered.mafValues,
                    injectorOnTimes = filtered.injectorOnTimes,
                    rpms = filtered.wotRpms,
                    mafVoltages = filtered.mafVoltages,
                )
                put("platform", platform.name)
                putJsonObject("mechanical_limits") {
                    put("maf_saturated", limits.mafMaxed)
                    put("maf_max_gs", num(limits.mafMaxValue, 1))
                    put("maf_voltage_maxed", limits.mafVoltageMaxed)
                    put("maf_max_voltage", num(limits.mafMaxVoltage, 2))
                    put("injector_maxed", limits.injectorMaxed)
                    put("injector_max_duty_pct", num(limits.injectorMaxDutyCycle, 1))
                    put("turbo_maxed", limits.turboMaxed)
                    put("turbo_max_wgdc_pct", num(limits.turboMaxWgdc, 1))
                    put("map_sensor_maxed", limits.mapSensorMaxed)
                    put("map_sensor_max_mbar", num(limits.mapSensorMaxValue, 1))
                    put("map_sensor_type", limits.mapSensorType)
                    put("data_reliability_compromised", limits.dataReliabilityCompromised)
                    putJsonArray("warnings") {
                        limits.sensorSaturationWarnings.forEach { w ->
                            addJsonObject {
                                put("sensor", w.sensorName)
                                put("recommendation", w.recommendation)
                            }
                        }
                    }
                }
            }
        }
    }

    // ── 7. Virtual Dyno, WOT Pull Detection & Custom ETs ──────────────────

    fun dyno(args: JsonObject): JsonObject {
        // Apply any inline dyno profile / ET / filter overrides directly (persisted in session!)
        applyDynoProfileArgs(args)
        applyCustomEtArgs(args)
        applyPullFilterArgs(args)

        // Allow passing log_paths directly for one-shot calls
        val inlinePaths = args.strList("log_paths")
        val tables = if (inlinePaths.isNotEmpty()) {
            inlinePaths.flatMap { p ->
                val f = File(p)
                if (f.isDirectory) AggregateSetAnalyzer.scanLogFilesInFolder(f) else listOf(f)
            }.mapNotNull { f ->
                runCatching { UniversalLogLoader.load(f, f.name, f.name, hack5120 = hack5120) }.getOrNull()?.takeIf { it.rowCount > 0 }
            }
        } else {
            loadedLogTables
        }
        require(tables.isNotEmpty()) { "No logs loaded for Virtual Dyno. Load logs via mxt_logs or pass log_paths." }

        val pulls = tables.flatMap { t ->
            VirtualDynoCalculator.segmentAndAnalyzePulls(t, dynoProfile, pullFilter, etRanges)
        }
        val includeCurves = args.bool("include_curves", default = false)
        val units = if (args.str("units")?.equals("metric", ignoreCase = true) == true) PlotterUnits.METRIC else PlotterUnits.IMPERIAL

        return okObj {
            put("units", units.name)
            put("correction_standard", dynoProfile.correctionStandard.name)
            put("require_logged_data_for_sae", dynoProfile.requireLoggedDataForSae)
            put("drivetrain_loss_pct", num(dynoProfile.drivetrainLossPct, 1))
            put("tire_size", dynoProfile.tireSizeSpec)
            put("tire_diameter_mm", num(dynoProfile.tireDiameterMm, 1))
            put("curb_weight_lb", num(dynoProfile.curbWeightLb, 1))
            put("drag_cd", num(dynoProfile.dragCoefficientCd, 3))
            put("final_drive_ratio", num(dynoProfile.finalDriveRatio, 3))
            put("pulls_count", pulls.size)
            putJsonArray("pulls") {
                for (p in pulls) {
                    addJsonObject {
                        put("pull_id", p.pullId)
                        put("label", p.shortLabel)
                        put("log", p.logLabel)
                        put("gear", p.gear)
                        put("quality", p.quality.name)
                        put("rpm_start", num(p.rpmStart, 0))
                        put("rpm_end", num(p.rpmEnd, 0))
                        put("duration_sec", num(p.durationSec, 2))
                        put("peak_whp", num(p.dyno.peakWhp, 1))
                        put("peak_wkw", num(p.dyno.peakWhp * VehicleDynoProfile.HP_TO_KW, 1))
                        put("peak_whp_rpm", num(p.dyno.peakWhpRpm, 0))
                        put("peak_wtq_lbft", num(p.dyno.peakWtqLbFt, 1))
                        put("peak_wtq_nm", num(p.dyno.peakWtqNm, 1))
                        put("peak_wtq_rpm", num(p.dyno.peakWtqRpm, 0))
                        put("peak_crank_hp", num(p.dyno.peakCrankHp, 1))
                        put("peak_crank_tq_lbft", num(p.dyno.peakCrankTqLbFt, 1))
                        put("peak_airflow_hp", num(p.dyno.peakAirflowHp, 1))
                        put("correction_factor", num(p.dyno.correctionFactor, 4))
                        put("sae_applied", p.dyno.correctionApplied)
                        put("sae_availability", p.dyno.saeAvailability.name)
                        put("baro_used_mbar", num(p.dyno.baroUsedMbar, 1))
                        put("temp_used_c", num(p.dyno.tempUsedC, 1))
                        put("speed_source", p.dyno.speedSourceUsed)
                        put("peak_boost_psi", num(p.metrics.peakBoostPsi, 1))
                        put("peak_boost_mbar", num(p.metrics.peakBoostMbar, 0))
                        put("max_knock_deg", num(p.metrics.maxKnockRetardDeg, 2))
                        put("mean_wot_afr", num(p.metrics.meanWotAfr, 2))
                        putJsonObject("ets_sec") {
                            for (spec in etRanges) {
                                put(spec.label, num(p.metrics.customEtsSec[spec.id], 3))
                            }
                        }
                        if (includeCurves) {
                            putJsonObject("curve") {
                                put("rpm", doubleArrayJson(p.dyno.rpm, 0))
                                put("whp", doubleArrayJson(p.dyno.whp, 1))
                                put("wtq_lbft", doubleArrayJson(p.dyno.wtqLbFt, 1))
                                put("crank_hp", doubleArrayJson(p.dyno.crankHp, 1))
                                put("speed_kmh", doubleArrayJson(p.dyno.speedKmh, 1))
                            }
                        }
                    }
                }
            }
            if (pulls.size >= 2) {
                val base = pulls.first()
                putJsonArray("deltas_vs_first") {
                    pulls.drop(1).forEach { cand ->
                        VirtualDynoCalculator.comparePulls(base, cand)?.let { d ->
                            addJsonObject {
                                put("compare", cand.shortLabel)
                                put("peak_whp_delta", num(d.peakWhpDelta, 1))
                                put("avg_overlap_whp_delta", num(d.avgWhpDeltaInOverlap, 1))
                                put("peak_wtq_lbft_delta", num(d.peakWtqLbFtDelta, 1))
                                put("fats_delta_sec", num(d.fatsDeltaSec, 3))
                            }
                        }
                    }
                }
            }
        }
    }

    // ── 8. Aggregate Sets (Multi-Log Cohort Comparison) ───────────────────

    fun aggregateSets(args: JsonObject): JsonObject {
        applyDynoProfileArgs(args)
        applyCustomEtArgs(args)
        applyPullFilterArgs(args)

        val cohortSpecs = args.objList("cohorts")
        require(cohortSpecs.isNotEmpty()) {
            "Provide 'cohorts': list of { name, folders?: [...], files?: [...], revisions?: [...], car_id?: '...' }"
        }
        val includeBins = args.bool("include_rpm_bins", default = false)

        val results = cohortSpecs.mapIndexed { idx, spec ->
            val name = spec.str("name") ?: "Set ${'A' + idx}"
            val memberFiles = LinkedHashMap<String, Pair<File, String>>()

            // Folders scanned recursively
            spec.strList("folders").forEach { dirPath ->
                val dir = File(dirPath)
                require(dir.isDirectory) { "Cohort '$name' folder not found: $dirPath" }
                AggregateSetAnalyzer.scanLogFilesInFolder(dir).forEach { f ->
                    memberFiles.putIfAbsent(f.canonicalPath, f to "${dir.name}/${f.name}")
                }
            }
            // Individual CSVs
            spec.strList("files").forEach { filePath ->
                val f = File(filePath)
                require(f.isFile) { "Cohort '$name' file not found: $filePath" }
                memberFiles.putIfAbsent(f.canonicalPath, f to f.name)
            }
            // Project car revisions
            val revNums = spec.intList("revisions")
            val cId = spec.str("car_id") ?: activeCarId
            if (revNums.isNotEmpty() && cId != null) {
                for (r in revNums) {
                    logStore.list(cId, r).forEach { stored ->
                        memberFiles.putIfAbsent(stored.file.canonicalPath, stored.file to "R$r · ${stored.name}")
                    }
                }
            } else if (spec.str("car_id") != null && revNums.isEmpty()) {
                val otherCar = store.cars.value.firstOrNull { it.id == cId }
                if (otherCar != null) {
                    logStore.listCar(otherCar).forEach { (r, logs) ->
                        logs.forEach { stored ->
                            memberFiles.putIfAbsent(stored.file.canonicalPath, stored.file to "${otherCar.name} R$r · ${stored.name}")
                        }
                    }
                }
            }

            val tables = memberFiles.values.mapNotNull { (f, lbl) ->
                runCatching { UniversalLogLoader.load(f, f.canonicalPath, lbl, hack5120 = hack5120) }
                    .getOrNull()?.takeIf { it.rowCount > 0 }
            }

            AggregateSetAnalyzer.aggregateCohort(
                cohortId = "cohort-$idx",
                name = name,
                colorIndex = idx,
                tables = tables,
                profile = dynoProfile,
                filter = pullFilter,
                etRanges = etRanges,
            )
        }

        val nonEmpty = results.filter { it.pullCount > 0 }
        val deltas = if (nonEmpty.size >= 2) {
            val base = nonEmpty.first()
            nonEmpty.drop(1).map { AggregateSetAnalyzer.compareCohorts(base, it, etRanges) }
        } else emptyList()

        return okObj {
            put("correction_standard", dynoProfile.correctionStandard.name)
            put("require_logged_data_for_sae", dynoProfile.requireLoggedDataForSae)
            put("drivetrain_loss_pct", num(dynoProfile.drivetrainLossPct, 1))
            putJsonArray("cohorts") {
                for (c in results) {
                    addJsonObject {
                        put("name", c.name)
                        put("logs", c.logCount)
                        put("pulls", c.pullCount)
                        put("sae_applied_pulls", c.saeAppliedCount)
                        put("sae_missing_data_pulls", c.saeSkippedMissingDataCount)
                        put("mean_cf", num(c.correctionFactor?.mean, 4))
                        put("peak_whp", statsJson(c.peakWhp))
                        put("peak_wtq_lbft", statsJson(c.peakWtqLbFt))
                        put("peak_crank_hp", statsJson(c.peakCrankHp))
                        put("peak_boost_psi", statsJson(c.peakBoostPsi))
                        put("max_knock_deg", statsJson(c.maxKnockDeg))
                        putJsonObject("ets_sec") {
                            for (spec in etRanges) {
                                c.etStats[spec.id]?.let { put(spec.label, statsJson(it, decimals = 3)) }
                            }
                        }
                        if (includeBins) {
                            putJsonArray("rpm_bins") {
                                c.rpmBins.forEach { b ->
                                    addJsonObject {
                                        put("rpm", num(b.rpm, 0))
                                        put("n", b.pullCount)
                                        put("whp_mean", num(b.whpMean, 1))
                                        put("whp_std", num(b.whpStd, 1))
                                        put("wtq_lbft_mean", num(b.wtqLbFtMean, 1))
                                        put("crank_hp_mean", num(b.crankHpMean, 1))
                                    }
                                }
                            }
                        }
                    }
                }
            }
            putJsonArray("comparisons_vs_baseline") {
                for (d in deltas) {
                    addJsonObject {
                        put("baseline", nonEmpty.first().name)
                        put("compare", d.compareName)
                        put("peak_whp_delta", num(d.peakWhpMeanDelta, 2))
                        put("peak_whp_pct_delta", num(d.peakWhpPctDelta, 2))
                        put("peak_crank_hp_delta", num(d.peakCrankHpMeanDelta, 2))
                        put("peak_wtq_lbft_delta", num(d.peakWtqLbFtMeanDelta, 2))
                        put("avg_overlap_whp_delta", num(d.avgWhpDeltaInOverlap, 2))
                        val whpP = d.whpWelchPValue
                        put("whp_welch_p_value", num(whpP, 6))
                        put("whp_statistically_significant", whpP != null && whpP < 0.05)
                        putJsonObject("et_deltas") {
                            d.etDeltas.values.forEach { ed ->
                                putJsonObject(ed.label) {
                                    put("base_mean_sec", num(ed.baseMeanSec, 3))
                                    put("compare_mean_sec", num(ed.compareMeanSec, 3))
                                    put("delta_sec", num(ed.deltaSec, 3))
                                    put("delta_pct", num(ed.deltaPct, 2))
                                    put("faster", ed.deltaSec < 0.0)
                                    put("welch_p_value", num(ed.welchPValue, 6))
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // ── 9. Simulator (50 Hz Closed-Loop Plant + Static Chain + PID) ───────

    fun simulate(args: JsonObject): JsonObject {
        val mode = args.str("mode")?.lowercase(Locale.ROOT) ?: "plant"
        return when (mode) {
            "plant", "closed_loop" -> {
                require(tableDefs.isNotEmpty() && activeBinFile != null) {
                    "Load an ECU BIN + definition before running the 50 Hz plant simulator."
                }
                val baseBin = args.str("base_bin")?.let { File(it) } ?: baseBinFile ?: activeBinFile!!
                val candBin = args.str("candidate_bin")?.let { File(it) } ?: writableDraftBin() ?: activeBinFile!!
                val baseSnap = EcuCalibrationSnapshot.fromBin(baseBin, tableDefs, platform, label = baseBin.name, hack5120 = hack5120)
                val candSnap = EcuCalibrationSnapshot.fromBin(candBin, tableDefs, platform, label = candBin.name, hack5120 = hack5120)

                val samples = if (loadedLogFiles.isNotEmpty()) {
                    PlantLogLoader.loadFiles(loadedLogFiles, platform, hack5120Fallback = hack5120)
                } else emptyList()

                val plant = cachedPlant?.takeIf { it.baseCalibration.binFile?.canonicalFile == baseBin.canonicalFile }
                    ?: EnginePlantCalibrator.calibrate(samples, baseSnap).also { cachedPlant = it }

                val defaults = ClosedLoopEngineSimulator.defaultConditionsFor(plant)
                val cond = SimulationConditions(
                    startRpm = args.dbl("start_rpm") ?: defaults.startRpm,
                    endRpm = args.dbl("end_rpm") ?: defaults.endRpm,
                    baroMbar = args.dbl("baro_mbar") ?: defaults.baroMbar,
                    iatC = args.dbl("iat_c") ?: defaults.iatC,
                    gear = args.int("gear") ?: defaults.gear,
                    hardwareInjectorFlowRatio = args.dbl("injector_flow_ratio") ?: 1.0,
                    targetLoadOverridePct = args.dbl("target_load_pct"),
                )

                val cmp = ClosedLoopEngineSimulator.compareBins(plant, baseSnap, candSnap, cond)
                okObj {
                    put("mode", "closed_loop_plant_50hz")
                    put("platform", platform.name)
                    put("calibrated_from_samples", plant.summary.totalSamples)
                    put("calibrated_wot_pulls", plant.summary.wotPullCount)
                    put("base", simMetricsJson(cmp.baseResult))
                    put("candidate", simMetricsJson(cmp.candidateResult))
                    putJsonObject("delta") {
                        put("peak_hp_delta", num(cmp.candidateResult.metrics.peakPowerHp - cmp.baseResult.metrics.peakPowerHp, 1))
                        put("peak_tq_nm_delta", num(cmp.candidateResult.metrics.peakTorqueNm - cmp.baseResult.metrics.peakTorqueNm, 1))
                        put("peak_boost_psi_delta", num(cmp.candidateResult.metrics.peakBoostPsi - cmp.baseResult.metrics.peakBoostPsi, 2))
                        put("pull_time_delta_sec", num(cmp.candidateResult.metrics.pullTimeSec - cmp.baseResult.metrics.pullTimeSec, 3))
                        put("mean_boost_err_delta_mbar", num(cmp.candidateResult.metrics.meanAbsBoostErrorMbar - cmp.baseResult.metrics.meanAbsBoostErrorMbar, 1))
                        put("high_knock_steps_delta", cmp.candidateResult.metrics.highKnockRiskSteps - cmp.baseResult.metrics.highKnockRiskSteps)
                    }
                    put("highlights", JsonArray(cmp.highlights.map { JsonPrimitive(it) }))
                    put("calibration_warnings", JsonArray(plant.summary.warnings.map { JsonPrimitive(it) }))
                    put("changed_maps_count", cmp.mapChanges.size)
                }
            }

            "static", "chain" -> {
                val rpm = args.reqDbl("rpm")
                val load = args.reqDbl("load")
                val baro = args.dbl("baro_mbar") ?: 1013.0
                val iat = args.dbl("iat_c") ?: 25.0
                val kfurlMap = findMap("KFURL")?.second
                val kfprgMap = findMap("KFPRG")?.second
                val ldrxnVal = findMap("LDRXN")?.second?.zAxis?.firstOrNull()?.firstOrNull() ?: 191.0
                val cal = Me7Simulator.CalibrationSet(
                    kfpbrk = findMap("KFPBRK")?.second,
                    kfldrl = findMap("KFLDRL")?.second,
                    kfldimx = findMap("KFLDIMX")?.second,
                    kfmiop = findMap("KFMIOP")?.second,
                    kfmirl = findMap("KFMIRL")?.second,
                    kfurlMap = kfurlMap,
                    kfprgMap = kfprgMap,
                    ldrxn = ldrxnVal,
                )
                val estPressure = Plsol.plsol(
                    pu = baro,
                    ps = baro,
                    tans = iat,
                    tmot = 96.0,
                    kfurl = cal.kfurlAt(rpm),
                    rlsol = load,
                ).coerceAtLeast(baro)
                val entry = OptimizerCalculator.WotLogEntry(
                    rpm = rpm,
                    requestedLoad = load,
                    actualLoad = load,
                    requestedMap = estPressure,
                    actualMap = estPressure,
                    barometricPressure = baro,
                    wgdc = 50.0,
                    throttleAngle = 100.0,
                    intakeAirTemp = iat,
                )
                val res = Me7Simulator.simulateEntry(entry, cal)
                okObj {
                    put("mode", "static_4link_chain")
                    put("rpm", num(rpm, 0))
                    put("requested_load_pct", num(load, 1))
                    put("ldrxn_target", num(res.ldrxnTarget, 1))
                    put("torque_limited", res.torqueLimited)
                    put("pssol_mbar", num(res.simulatedPssol, 1))
                    put("plsol_mbar", num(res.simulatedPlsol, 1))
                    put("predicted_wgdc_pct", num(res.predictedWgdc, 1))
                    put("predicted_load_pct", num(res.simulatedRlFromPressure, 1))
                    put("kfpbrk_correction_factor", num(res.kfpbrkCorrectionFactor, 4))
                    put("dominant_error", res.dominantError.name)
                }
            }

            "pid" -> {
                val target = args.reqDbl("target_mbar")
                val start = args.dbl("start_mbar") ?: 1013.0
                val rpm = args.dbl("rpm") ?: 4000.0
                val duration = args.dbl("duration_sec") ?: 2.0
                val sampleIntervalMs = 20.0
                val totalSamples = (duration * 1000.0 / sampleIntervalMs).toInt().coerceAtLeast(10)
                val rampSamples = (500.0 / sampleIntervalMs).toInt().coerceAtLeast(1)
                val pullEntries = (0 until totalSamples).map { i ->
                    val progress = if (i < rampSamples) i.toDouble() / rampSamples else 1.0
                    val currentPressure = start + (target - start) * progress
                    OptimizerCalculator.WotLogEntry(
                        rpm = rpm,
                        requestedLoad = 100.0,
                        actualLoad = 100.0,
                        requestedMap = target,
                        actualMap = currentPressure,
                        barometricPressure = 1013.0,
                        wgdc = 50.0,
                        throttleAngle = 100.0,
                        intakeAirTemp = 25.0,
                    )
                }
                val pidRes = PidSimulator.simulate(
                    pullEntries = pullEntries,
                    kfldrq0 = findMap("KFLDRQ0")?.second,
                    kfldrq1 = findMap("KFLDRQ1")?.second,
                    kfldrq2 = findMap("KFLDRQ2")?.second,
                    kfldrl = findMap("KFLDRL")?.second,
                    kfldimx = findMap("KFLDIMX")?.second,
                    sampleIntervalMs = sampleIntervalMs,
                    platform = platform,
                )
                val diag = pidRes.diagnosis
                okObj {
                    put("mode", "pid_step_transient")
                    put("rpm", num(rpm, 0))
                    put("start_mbar", num(start, 1))
                    put("target_mbar", num(target, 1))
                    put("oscillation_detected", diag.oscillationDetected)
                    put("oscillation_count", diag.oscillationCount)
                    put("windup_detected", diag.windupDetected)
                    put("windup_duration_ms", num(diag.windupDurationMs, 0))
                    put("convergence_time_ms", num(diag.convergenceTimeMs, 0))
                    put("overshoot_detected", diag.overshootDetected)
                    put("overshoot_mbar", num(diag.overshootMagnitude, 1))
                    put("avg_abs_lde_mbar", num(diag.avgAbsLde, 1))
                    put("recommendations", JsonArray(diag.recommendations.map { JsonPrimitive(it) }))
                }
            }

            else -> errorObj("Unknown simulate mode '$mode'. Use: plant, static, pid")
        }
    }

    // ── 10. Exports (Map CSV, Dyno Pulls CSV, Aggregate CSV, XDF Patch) ───

    fun export(args: JsonObject): JsonObject {
        val kind = args.reqStr("kind").lowercase(Locale.ROOT)
        val outFile = File(args.reqStr("output_path"))
        outFile.parentFile?.mkdirs()

        return when (kind) {
            "map_csv" -> {
                val (def, map) = findMap(args.reqStr("map_name"))
                    ?: throw IllegalArgumentException("Map not found: ${args.str("map_name")}")
                val sb = StringBuilder()
                sb.append("Y\\X")
                map.xAxis.forEach { sb.append(",${fmtCsv(it)}") }
                sb.appendLine()
                for (r in map.zAxis.indices) {
                    sb.append(fmtCsv(map.yAxis.getOrNull(r) ?: r.toDouble()))
                    map.zAxis[r].forEach { sb.append(",${fmtCsv(it)}") }
                    sb.appendLine()
                }
                outFile.writeText(sb.toString(), Charsets.UTF_8)
                okObj {
                    put("kind", "map_csv")
                    put("map", def.tableName)
                    put("output_path", outFile.absolutePath)
                    put("bytes", outFile.length())
                }
            }

            "dyno_csv" -> {
                val pulls = loadedLogTables.flatMap { t ->
                    VirtualDynoCalculator.segmentAndAnalyzePulls(t, dynoProfile, pullFilter, etRanges)
                }
                require(pulls.isNotEmpty()) { "No WOT pulls available to export." }
                val units = if (args.str("units")?.equals("metric", ignoreCase = true) == true) PlotterUnits.METRIC else PlotterUnits.IMPERIAL
                outFile.writeText(VirtualDynoCalculator.formatPullsSummaryCsv(pulls, units, etRanges), Charsets.UTF_8)
                okObj {
                    put("kind", "dyno_csv")
                    put("pulls", pulls.size)
                    put("output_path", outFile.absolutePath)
                    put("bytes", outFile.length())
                }
            }

            "xdf_patch" -> {
                require(latestDeltas.isNotEmpty()) { "No optimizer deltas computed yet; run mxt_optimize first." }
                XdfPatchWriter.write(outFile, latestDeltas.values.toList(), originalXdfTitle = definitionFile?.name ?: "MxT")
                okObj {
                    put("kind", "xdf_patch")
                    put("tables", latestDeltas.size)
                    put("output_path", outFile.absolutePath)
                    put("bytes", outFile.length())
                }
            }

            else -> errorObj("Unknown export kind '$kind'. Use: map_csv, dyno_csv, xdf_patch")
        }
    }

    // ── Internal Shared Helpers ───────────────────────────────────────────

    internal fun writableDraftBin(): File? =
        activeDraft?.binFile?.takeIf { it.isFile }
            ?: standaloneDraftBin?.takeIf { it.isFile }

    internal fun findMap(name: String): Pair<TableDefinition, Map3d>? =
        mapList.firstOrNull { it.first.tableName == name }
            ?: mapList.firstOrNull { it.first.tableName.equals(name, ignoreCase = true) }
            ?: mapList.firstOrNull { it.first.tableName.contains(name, ignoreCase = true) }
            ?: mapList.firstOrNull { it.first.tableDescription.contains(name, ignoreCase = true) }

    internal fun ensureMe7LogMap(type: Me7LogParser.LogType): Map<Me7LogFileContract.Header, List<Double>> {
        if (type == Me7LogParser.LogType.OPTIMIZER && cachedMe7LogMap != null) return cachedMe7LogMap!!
        require(loadedLogFiles.isNotEmpty()) { "No ME7 log files loaded." }
        val parsed = Me7LogParser().parseLogFiles(type, loadedLogFiles) { _, _ -> }
        if (type == Me7LogParser.LogType.OPTIMIZER) cachedMe7LogMap = parsed
        return parsed
    }

    internal fun ensureMed17LogMap(type: Med17LogParser.LogType): Map<data.contract.Med17LogFileContract.Header, List<Double>> {
        require(loadedLogFiles.isNotEmpty()) { "No MED17/DS1 log files loaded." }
        return Med17LogParser().parseLogFiles(type, loadedLogFiles) { _, _ -> }
    }

    private fun resolveCarDefinitionFile(car: Car, revNum: Int?): File? {
        val defs = car.definitionFor(revNum)?.definitions ?: car.definitions
        return listOfNotNull(defs.xdf, defs.kp, defs.a2l, defs.winOlsCsv)
            .map { File(it) }
            .firstOrNull { it.isFile }
    }

    private fun parsePlatform(raw: String): EcuPlatform = when (raw.trim().uppercase(Locale.ROOT)) {
        "ME7", "ME7.1", "ME7.5" -> EcuPlatform.ME7
        "MED17", "MED17.1", "MED17.1.62", "DS1" -> EcuPlatform.MED17
        "MED9", "MED9.1" -> EcuPlatform.MED9
        "MOTRONIC", "M3.5", "M3.8" -> EcuPlatform.MOTRONIC
        else -> throw IllegalArgumentException("Unknown platform '$raw' (use ME7, MED17, MED9, MOTRONIC)")
    }

    private fun inferPlatform(defFile: File, binFile: File): EcuPlatform {
        val hint = "${defFile.name} ${binFile.name}".uppercase(Locale.ROOT)
        return when {
            hint.contains("MED17") || hint.contains("404E") || hint.contains("DAZA") || hint.contains("RS3") -> EcuPlatform.MED17
            hint.contains("MED9") -> EcuPlatform.MED9
            hint.contains("M3") || hint.contains("06A906018") -> EcuPlatform.MOTRONIC
            else -> EcuPlatform.ME7
        }
    }

    private fun applyDynoProfileArgs(args: JsonObject) {
        args.str("vehicle_preset")?.let { pName ->
            val found = VehicleDynoProfile.ALL_PRESETS.firstOrNull { it.name.contains(pName, ignoreCase = true) }
            if (found != null) dynoProfile = found.copy(
                correctionStandard = dynoProfile.correctionStandard,
                requireLoggedDataForSae = dynoProfile.requireLoggedDataForSae,
                drivetrainLossPct = dynoProfile.drivetrainLossPct,
            )
        }
        var p = dynoProfile
        args.dbl("curb_weight_lb")?.let { p = p.copy(curbWeightKg = it * VehicleDynoProfile.LB_TO_KG) }
        args.dbl("curb_weight_kg")?.let { p = p.copy(curbWeightKg = it) }
        args.dbl("occupant_lb")?.let { p = p.copy(occupantCargoKg = it * VehicleDynoProfile.LB_TO_KG) }
        args.dbl("occupant_kg")?.let { p = p.copy(occupantCargoKg = it) }
        args.dbl("drag_cd")?.let { p = p.copy(dragCoefficientCd = it) }
        args.dbl("frontal_area_m2")?.let { p = p.copy(frontalAreaM2 = it) }
        args.dbl("frontal_area_ft2")?.let { p = p.copy(frontalAreaM2 = it * VehicleDynoProfile.FT2_TO_M2) }
        args.dbl("rolling_crr")?.let { p = p.copy(rollingResistanceCrr = it) }
        args.dbl("road_grade_pct")?.let { p = p.copy(roadGradePct = it) }
        args.str("tire_size")?.let { spec ->
            val mm = VehicleDynoProfile.parseTireDiameterMm(spec)
                ?: throw IllegalArgumentException("Unrecognized tire_size '$spec' (e.g. '225/45R17', '25.0 in', '635 mm')")
            p = p.copy(tireSizeSpec = spec.trim(), tireDiameterMm = mm)
        }
        args.dbl("final_drive_ratio")?.let { p = p.copy(finalDriveRatio = it) }
        args.dbl("secondary_final_drive_ratio")?.let { p = p.copy(secondaryFinalDriveRatio = it) }
        args.obj("gear_ratios")?.let { gObj ->
            val merged = p.gearRatios.toMutableMap()
            for ((k, v) in gObj) {
                val gearNum = k.removePrefix("G").removePrefix("g").toIntOrNull() ?: continue
                val ratio = v.jsonPrimitive.doubleOrNull ?: continue
                if (ratio > 0.2) merged[gearNum] = ratio
            }
            p = p.copy(gearRatios = merged)
        }
        args.int("default_gear")?.let { p = p.copy(defaultGear = it.coerceIn(1, 7)) }
        args.dbl("drivetrain_loss_pct")?.let { p = p.copy(drivetrainLossPct = it.coerceIn(0.0, 35.0)) }
        args.int("smoothing_level")?.let { p = p.copy(smoothingLevel = it.coerceIn(0, 7)) }
        args.dbl("baro_mbar")?.let { p = p.copy(baroMbar = it) }
        args.dbl("ambient_temp_c")?.let { p = p.copy(ambientTempC = it) }
        if ("require_logged_data_for_sae" in args) {
            p = p.copy(requireLoggedDataForSae = args.bool("require_logged_data_for_sae", default = true))
        }
        args.str("correction_standard")?.let { std ->
            p = p.copy(
                correctionStandard = when (std.trim().uppercase(Locale.ROOT)) {
                    "SAE", "SAE_J1349" -> DynoCorrectionStandard.SAE_J1349
                    "STD", "STD_J607" -> DynoCorrectionStandard.STD_J607
                    "UNCORRECTED", "NONE", "OFF" -> DynoCorrectionStandard.UNCORRECTED
                    else -> throw IllegalArgumentException("Unknown correction_standard '$std' (use UNCORRECTED, SAE_J1349, STD_J607)")
                }
            )
        }
        args.str("speed_source")?.let { src ->
            p = p.copy(
                speedSource = when (src.trim().uppercase(Locale.ROOT)) {
                    "AUTO", "AUTO_GEAR_OR_VSS" -> DynoSpeedSource.AUTO_GEAR_OR_VSS
                    "RPM", "RPM_AND_GEARING" -> DynoSpeedSource.RPM_AND_GEARING
                    "VSS", "LOGGED_SPEED" -> DynoSpeedSource.LOGGED_SPEED
                    else -> p.speedSource
                }
            )
        }
        dynoProfile = p
    }

    private fun applyCustomEtArgs(args: JsonObject) {
        val custom = args.objList("et_ranges")
        if (custom.isEmpty()) return
        val next = mutableListOf<EtRangeSpec>()
        for (item in custom) {
            val kind = when ((item.str("unit") ?: item.str("kind") ?: "mph").lowercase(Locale.ROOT)) {
                "mph", "speed_mph" -> EtRangeKind.SPEED_MPH
                "kmh", "km/h", "speed_kmh" -> EtRangeKind.SPEED_KMH
                "rpm" -> EtRangeKind.RPM
                else -> EtRangeKind.SPEED_MPH
            }
            val start = item.reqDbl("start")
            val end = item.reqDbl("end")
            val lbl = item.str("label") ?: ""
            next += EtRangeSpec.create(kind, start, end, lbl)
        }
        etRanges = next
    }

    private fun applyPullFilterArgs(args: JsonObject) {
        var f = pullFilter
        if ("gear_filter" in args) f = f.copy(gearFilter = args.int("gear_filter"))
        if ("good_pulls_only" in args) f = f.copy(goodPullsOnly = args.bool("good_pulls_only", default = false))
        args.dbl("min_throttle_pct")?.let { f = f.copy(minThrottlePct = it) }
        args.dbl("min_rpm_span")?.let { f = f.copy(minRpmSpan = it) }
        pullFilter = f
    }

    private fun statsJson(s: MetricSummaryStats?, decimals: Int = 2): JsonElement {
        if (s == null) return JsonNull
        return buildJsonObject {
            put("n", s.count)
            put("mean", num(s.mean, decimals))
            put("median", num(s.median, decimals))
            put("std_dev", num(s.stdDev, decimals))
            put("min", num(s.min, decimals))
            put("max", num(s.max, decimals))
        }
    }

    private fun simMetricsJson(r: PullSimulationResult): JsonObject = buildJsonObject {
        put("label", r.calibrationLabel)
        put("peak_hp", num(r.metrics.peakPowerHp, 1))
        put("peak_hp_rpm", num(r.metrics.peakPowerRpm, 0))
        put("peak_tq_nm", num(r.metrics.peakTorqueNm, 1))
        put("peak_tq_rpm", num(r.metrics.peakTorqueRpm, 0))
        put("peak_boost_psi", num(r.metrics.peakBoostPsi, 2))
        put("peak_boost_mbar", num(r.metrics.peakBoostMbar, 0))
        put("peak_load_pct", num(r.metrics.peakLoadPct, 1))
        put("pull_time_sec", num(r.metrics.pullTimeSec, 3))
        put("max_overshoot_mbar", num(r.metrics.maxOvershootMbar, 1))
        put("mean_abs_boost_error_mbar", num(r.metrics.meanAbsBoostErrorMbar, 1))
        put("mean_stft_pct", num(r.metrics.meanStftPct, 2))
        put("worst_lean_lambda_error", num(r.metrics.worstLeanLambdaError, 4))
        put("high_knock_risk_steps", r.metrics.highKnockRiskSteps)
        put("moderate_knock_risk_steps", r.metrics.moderateKnockRiskSteps)
        put("torque_capped_steps", r.metrics.torqueCappedSteps)
        put("dominant_bottleneck", r.metrics.dominantBottleneck.name)
    }

    internal data class CellDeltaSummary(val changedCells: Int, val minDelta: Double, val maxDelta: Double)

    internal fun summarizeMapDelta(before: Map3d?, after: Map3d): CellDeltaSummary {
        if (before == null) return CellDeltaSummary(after.zAxis.sumOf { it.size }, 0.0, 0.0)
        var changed = 0
        var minD = Double.POSITIVE_INFINITY
        var maxD = Double.NEGATIVE_INFINITY
        for (r in after.zAxis.indices) {
            if (r >= before.zAxis.size) break
            for (c in after.zAxis[r].indices) {
                if (c >= before.zAxis[r].size) break
                val d = after.zAxis[r][c] - before.zAxis[r][c]
                if (d.isFinite() && abs(d) > 1e-6) {
                    changed++
                    if (d < minD) minD = d
                    if (d > maxD) maxD = d
                }
            }
        }
        return CellDeltaSummary(
            changedCells = changed,
            minDelta = if (minD.isFinite()) minD else 0.0,
            maxDelta = if (maxD.isFinite()) maxD else 0.0,
        )
    }

    internal fun nearestIdx(axis: Array<Double>, target: Double): Int {
        if (axis.isEmpty()) return 0
        var best = 0
        var bestD = abs(axis[0] - target)
        for (i in 1 until axis.size) {
            val d = abs(axis[i] - target)
            if (d < bestD) { bestD = d; best = i }
        }
        return best
    }

    // ── 13. Native ME7 Checksum Verify / Fix ─────────────────────────────

    fun checksum(args: JsonObject): JsonObject {
        val action = (args.str("action") ?: "verify").lowercase(Locale.ROOT)
        val explicitPath = args.str("bin_path")
        val inputFile = when {
            explicitPath != null -> File(explicitPath)
            activeDraft != null -> activeDraft!!.binFile
            standaloneDraftBin != null -> standaloneDraftBin!!
            activeBinFile != null -> activeBinFile!!
            else -> return errorObj(
                "No BIN file specified and no ECU BIN or draft is currently loaded.",
                code = "no_bin"
            )
        }
        if (!inputFile.isFile) {
            return errorObj("BIN file not found: ${inputFile.absolutePath}", code = "file_not_found")
        }

        return when (action) {
            "verify", "check" -> {
                val report = Me7Checksum.verifyFile(inputFile)
                checksumReportJson(
                    action = "verify",
                    inputPath = inputFile.absolutePath,
                    outputPath = null,
                    report = report,
                    fixedBlocks = 0,
                    bytesModified = 0,
                )
            }
            "fix", "correct", "repair" -> {
                val outputFile = args.str("output_path")?.let { File(it) } ?: inputFile
                val canonicalOut = runCatching { outputFile.canonicalFile }.getOrElse { outputFile.absoluteFile }
                val canonicalBase = baseBinFile?.let { f -> runCatching { f.canonicalFile }.getOrElse { f.absoluteFile } }
                val canonicalDraft = (activeDraft?.binFile ?: standaloneDraftBin)?.let { f ->
                    runCatching { f.canonicalFile }.getOrElse { f.absoluteFile }
                }
                val isRevisionBin = canonicalOut.parentFile?.name.equals("revisions", ignoreCase = true)
                val isProtectedBase = canonicalBase != null && canonicalOut == canonicalBase && canonicalOut != canonicalDraft
                if (isRevisionBin || isProtectedBase) {
                    return errorObj(
                        "Refusing to overwrite immutable base/revision BIN in place (${outputFile.absolutePath}). " +
                            "Pass output_path to write a new file or fix the open draft BIN instead.",
                        code = "immutable_bin"
                    )
                }
                val result = Me7Checksum.fixFile(inputFile, outputFile)
                checksumReportJson(
                    action = "fix",
                    inputPath = inputFile.absolutePath,
                    outputPath = outputFile.absolutePath,
                    report = result.after,
                    fixedBlocks = result.fixedBlocks,
                    bytesModified = result.bytesModified,
                    beforeInvalidBlocks = result.before.invalidBlocks,
                )
            }
            else -> errorObj("Unknown checksum action '$action'. Use 'verify' or 'fix'.", code = "invalid_action")
        }
    }

    private fun checksumReportJson(
        action: String,
        inputPath: String,
        outputPath: String?,
        report: Me7Checksum.Me7ChecksumReport,
        fixedBlocks: Int,
        bytesModified: Int,
        beforeInvalidBlocks: Int? = null,
    ): JsonObject = okObj {
        put("action", action)
        put("bin_path", inputPath)
        if (outputPath != null) put("output_path", outputPath)
        put("file_size", report.fileSize)
        put("supported", report.supported)
        if (report.unsupportedReason != null) put("unsupported_reason", report.unsupportedReason)
        put("all_valid", report.allValid)
        put("total_blocks", report.totalBlocks)
        put("invalid_blocks", report.invalidBlocks)
        if (beforeInvalidBlocks != null) put("before_invalid_blocks", beforeInvalidBlocks)
        put("fixed_blocks", fixedBlocks)
        put("bytes_modified", bytesModified)
        report.crcTableOffset?.let { put("crc_table_offset", String.format(Locale.ROOT, "0x%05X", it)) }
        report.multipointTableOffset?.let { put("multipoint_table_offset", String.format(Locale.ROOT, "0x%05X", it)) }
        putJsonObject("crc32") {
            put("valid", report.crcBlocks.count { it.valid })
            put("total", report.crcBlocks.size)
            putJsonArray("blocks") {
                report.crcBlocks.forEach { b ->
                    addJsonObject {
                        put("offset", String.format(Locale.ROOT, "0x%05X", b.storedOffset))
                        put("range", String.format(Locale.ROOT, "0x%05X..0x%05X", b.rangeStart, b.rangeEndInclusive))
                        put("stored", String.format(Locale.ROOT, "0x%08X", b.stored))
                        put("calculated", String.format(Locale.ROOT, "0x%08X", b.calculated))
                        put("valid", b.valid)
                    }
                }
            }
        }
        report.mainChecksum?.let { m ->
            putJsonObject("main_checksum") {
                put("offset", String.format(Locale.ROOT, "0x%05X", m.storedOffset))
                put("stored", String.format(Locale.ROOT, "0x%08X", m.stored))
                put("complement", String.format(Locale.ROOT, "0x%08X", m.storedComplement))
                put("calculated", String.format(Locale.ROOT, "0x%08X", m.calculated))
                put("valid", m.valid)
            }
        }
        putJsonObject("multipoint") {
            put("valid", report.multipointBlocks.count { it.valid })
            put("total", report.multipointBlocks.size)
            if (report.invalidMultipointBlocks.isNotEmpty()) {
                putJsonArray("invalid_entries") {
                    report.invalidMultipointBlocks.take(16).forEach { mp ->
                        addJsonObject {
                            put("table_offset", String.format(Locale.ROOT, "0x%05X", mp.tableOffset))
                            put("range", String.format(Locale.ROOT, "0x%05X..0x%05X", mp.rangeStart, mp.rangeEndInclusive))
                            put("stored", String.format(Locale.ROOT, "0x%08X", mp.stored))
                            put("calculated", String.format(Locale.ROOT, "0x%08X", mp.calculated))
                        }
                    }
                }
            }
        }
        put("summary", report.formatSummary())
    }

    private fun fmtCsv(v: Double): String =
        if (!v.isFinite()) "" else String.format(Locale.ROOT, "%.4f", v).trimEnd('0').trimEnd('.')
}
