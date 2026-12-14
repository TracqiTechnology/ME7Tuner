package domain.model.sharedaxis

import data.parser.xdf.SharedAxisQuery
import data.parser.xdf.TableDefinition
import data.writer.SharedAxisBatch
import domain.math.map.Map3d
import java.io.File

/**
 * Presentation-ready plan for writing a map whose axes may share binary storage with
 * sibling tables. Computed cleanly inside ViewModels using [domain.port.CalibrationRepository]
 * and [domain.port.BinWriteGateway] without touching global parser/writer singletons.
 */
data class SharedAxisWritePlan(
    val impacts: List<SharedAxisQuery.SharedAxisImpact>,
    val listEntries: List<String>,
    val listedMapsResampled: Boolean,
    val buildBatch: () -> List<Pair<TableDefinition, Map3d>>
)

/**
 * Pure domain planner for shared-axis sibling resolution, KP reliability checks, and
 * dry-run writer verification (mirrors `ui.components.SharedAxisConfirmation` without
 * reading global `BinParser` / `BinFilePreferences` / `BinWriter` singletons).
 */
object SharedAxisWritePlanner {

    fun siblingPairs(
        impacts: List<SharedAxisQuery.SharedAxisImpact>,
        tables: List<Pair<TableDefinition, Map3d>>
    ): List<Pair<TableDefinition, Map3d>> =
        impacts.flatMap { impact ->
            val names = impact.affectedTables.toSet()
            tables.filter { (def, _) ->
                def.tableName in names && def.zAxis.address != impact.address &&
                    (def.xAxis?.address == impact.address || def.yAxis?.address == impact.address)
            }
        }.distinctBy { it.first.tableName to it.first.zAxis.address }

    fun listEntries(
        impacts: List<SharedAxisQuery.SharedAxisImpact>,
        tables: List<Pair<TableDefinition, Map3d>>
    ): List<String> {
        val maps = siblingPairs(impacts, tables).map { it.first }
        return impacts.flatMap { it.affectedTables }.distinct().flatMap { title ->
            val zAddresses = maps.filter { it.tableName == title }.map { it.zAxis.address }.distinct().sorted()
            if (zAddresses.size > 1) zAddresses.map { "$title (z 0x${it.toString(16)})" } else listOf(title)
        }
    }

    fun refuseUnreliableKpResample(
        batch: List<Pair<TableDefinition, Map3d>>,
        written: List<TableDefinition>
    ): List<Pair<TableDefinition, Map3d>> {
        val own = written.mapTo(HashSet()) { it.tableName to it.zAxis.address }
        val unreliable = batch.map { it.first }
            .filter { it.kpAddressNote && (it.tableName to it.zAxis.address) !in own }
        require(unreliable.isEmpty()) {
            "Refusing to write ${quotedNames(written)}: it would resample ${quotedNames(unreliable)} onto the new " +
                "breakpoints. MxT reads that KP map only by guessing its layout (the KP stores no counted record for it), so its axes can't be trusted"
        }
        return batch
    }

    /**
     * Build a [SharedAxisWritePlan] for writing [primary] (plus optional [extraWrites] such as
     * MDNORM) against the active calibration [tableDefinitions], [tables], and [binFile].
     */
    fun planSingleWithSiblings(
        tableDefinitions: List<TableDefinition>,
        tables: List<Pair<TableDefinition, Map3d>>,
        binFile: File?,
        primary: Pair<TableDefinition, Map3d>,
        currentPrimary: Map3d?,
        extraWrites: List<Pair<TableDefinition, Map3d>> = emptyList(),
        refuseResampleClaim: Boolean = false,
        checkBatch: (File, List<Pair<TableDefinition, Map3d>>) -> Unit
    ): SharedAxisWritePlan {
        val (primaryDef, primaryMap) = primary
        val impacts = SharedAxisQuery.affectedTables(tableDefinitions, primaryDef, primaryMap, currentPrimary)
        val entries = listEntries(impacts, tables)
        val buildBatch: () -> List<Pair<TableDefinition, Map3d>> = {
            val baseBatch = SharedAxisBatch.build(primary, siblingPairs(impacts, tables))
            val checked = refuseUnreliableKpResample(baseBatch, listOf(primaryDef))
            if (extraWrites.isEmpty()) checked else checked + extraWrites
        }
        val resampled = if (refuseResampleClaim) {
            false
        } else {
            confirmResamplesListedMaps(
                impacts = impacts,
                tables = tables,
                binFile = binFile,
                confirmBatch = buildBatch,
                checkBatch = checkBatch
            )
        }
        return SharedAxisWritePlan(
            impacts = impacts,
            listEntries = entries,
            listedMapsResampled = resampled,
            buildBatch = buildBatch
        )
    }

    /**
     * Build a [SharedAxisWritePlan] for a multi-table write batch (e.g. KFZW DS1 switch maps),
     * collecting shared-axis sharers outside [writes] and appending resampled siblings through
     * [SharedAxisBatch.build].
     */
    fun planBatchWithSiblings(
        tableDefinitions: List<TableDefinition>,
        tables: List<Pair<TableDefinition, Map3d>>,
        binFile: File?,
        writes: List<Pair<TableDefinition, Map3d>>,
        checkBatch: (File, List<Pair<TableDefinition, Map3d>>) -> Unit
    ): SharedAxisWritePlan {
        val inBatch = writes.map { it.first.tableName }.toSet()
        val merged = LinkedHashMap<Int, Pair<String, LinkedHashSet<String>>>()
        for ((def, map) in writes) {
            val current = tables.find { it.first == def }?.second
            for (impact in SharedAxisQuery.affectedTables(tableDefinitions, def, map, current)) {
                val outside = impact.affectedTables.filterNot { it in inBatch }
                if (outside.isEmpty()) continue
                merged.getOrPut(impact.address) { impact.axisLabel to LinkedHashSet() }.second += outside
            }
        }
        val impacts = merged.map { (address, entry) ->
            SharedAxisQuery.SharedAxisImpact(entry.first, address, entry.second.toList())
        }
        val entries = listEntries(impacts, tables)
        val buildBatch: () -> List<Pair<TableDefinition, Map3d>> = {
            val result = writes.toMutableList()
            if (impacts.isNotEmpty()) {
                val seen = writes.mapTo(HashSet()) { it.first.tableName to it.first.zAxis.address }
                for (impact in impacts) {
                    val owner = writes.firstOrNull { (def, _) ->
                        def.xAxis?.address == impact.address || def.yAxis?.address == impact.address
                    } ?: continue
                    val siblings = siblingPairs(listOf(impact), tables)
                        .filter { (it.first.tableName to it.first.zAxis.address) !in seen }
                    SharedAxisBatch.build(owner, siblings).drop(1).forEach { entry ->
                        if (seen.add(entry.first.tableName to entry.first.zAxis.address)) result += entry
                    }
                }
            }
            refuseUnreliableKpResample(result, writes.map { it.first })
        }
        val resampled = confirmResamplesListedMaps(
            impacts = impacts,
            tables = tables,
            binFile = binFile,
            confirmBatch = buildBatch,
            checkBatch = checkBatch
        )
        return SharedAxisWritePlan(
            impacts = impacts,
            listEntries = entries,
            listedMapsResampled = resampled,
            buildBatch = buildBatch
        )
    }

    fun confirmResamplesListedMaps(
        impacts: List<SharedAxisQuery.SharedAxisImpact>,
        tables: List<Pair<TableDefinition, Map3d>>,
        binFile: File?,
        confirmBatch: () -> List<Pair<TableDefinition, Map3d>>,
        checkBatch: (File, List<Pair<TableDefinition, Map3d>>) -> Unit
    ): Boolean {
        val listed = impacts.flatMap { it.affectedTables }.distinct()
        if (listed.isEmpty()) return false
        val batch = runCatching { confirmBatch() }.getOrNull() ?: return false
        val batchMaps = batch.mapTo(HashSet()) { it.first.tableName to it.first.zAxis.address }
        fun written(impact: SharedAxisQuery.SharedAxisImpact, def: TableDefinition): Boolean {
            if ((def.tableName to def.zAxis.address) in batchMaps) return true
            val axis = listOfNotNull(def.xAxis, def.yAxis).firstOrNull { it.address == impact.address } ?: return false
            return batch.any { (w, _) -> SharedAxisQuery.storesSameData(w, def, axis) }
        }
        val siblings = impacts.flatMap { impact -> siblingPairs(listOf(impact), tables).map { impact to it.first } }
        val inBatch = batch.mapTo(HashSet()) { it.first.tableName }
        val everyListedMapWritten =
            listed.all { title -> title in inBatch || siblings.any { (_, def) -> def.tableName == title } } &&
                siblings.all { (impact, def) -> written(impact, def) }
        if (!everyListedMapWritten) return false
        return binFile != null && binFile.isFile && runCatching { checkBatch(binFile, batch) }.isSuccess
    }

    private fun quotedNames(definitions: List<TableDefinition>): String =
        definitions.map { it.tableName }.distinct().joinToString { "'$it'" }
}
