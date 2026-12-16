package ecu.api

import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.port.CalibrationMapSlot

/**
 * Single authoritative catalog of Bosch maps belonging to one ECU family.
 *
 * Unifies:
 * 1. Setup -> Map Definitions slots ([setupSlots])
 * 2. MCP/CLI agent key-map summary list ([agentKeyMapNames])
 * 3. Closed-loop simulator BIN snapshot resolution for platform-specific maps ([resolveSnapshotExtras])
 */
interface EcuMapCatalog {

    /** One configurable map slot exposed in Setup -> Map Definitions. */
    data class MapSlot(
        val title: String,
        val slot: CalibrationMapSlot,
        val recommendedPredicate: ((TableDefinition) -> Boolean)? = null
    ) {
        val id: String get() = slot.storageKey
    }

    /** Callbacks provided by `EcuCalibrationSnapshot.fromMapList` to resolve BIN maps safely. */
    class SnapshotResolutionContext(
        val mapList: List<Pair<TableDefinition, Map3d>>,
        val effectiveHack5120: Boolean,
        val ds1MapSwitchLabel: String,
        val bySlot: (CalibrationMapSlot) -> Pair<TableDefinition, Map3d>? = { null },
        val byProfile: (String) -> Map3d?,
        val byName2d: (List<String>) -> Map3d?,
        val byBoschSymbol: (symbols: List<String>, require2d: Boolean, requireScalar: Boolean, preferNameContains: String?) -> Map3d?,
        val scalar: (Map3d?) -> Double?,
        val scaleZ: (Map3d, Double) -> Map3d,
        val scaleX: (Map3d, Double) -> Map3d,
        val isCodewordOrSwitch: (TableDefinition) -> Boolean,
        val isAxisView: (TableDefinition) -> Boolean
    ) {
        fun symbol(
            vararg symbols: String,
            require2d: Boolean = false,
            requireScalar: Boolean = false,
            preferNameContains: String? = null
        ): Map3d? = byBoschSymbol(symbols.toList(), require2d, requireScalar, preferNameContains)

        fun name2d(vararg names: String): Map3d? = byName2d(names.toList())
    }

    /** Platform-specific maps resolved into an `EcuCalibrationSnapshot`. */
    data class PlatformSnapshotMaps(
        val kftarx: Map3d? = null,
        val klmdmxnmot: Map3d? = null,
        val kfmdrlmxnmot: Map3d? = null,
        val kfrlxtsrn: Map3d? = null,
        val kfvntuxs: Map3d? = null,
        val kfvvtvatu: Map3d? = null,
        val pvdsrxabs: Double? = null,
        val mdnorm: Double? = null,
        val ds1BoostTarget: Map3d? = null,
        val imxAmbOffset: Map3d? = null,
        val ldrq0dy: Map3d? = null,
        val ldrq1dy: Map3d? = null,
        val ldrq1st: Map3d? = null,
        val ldrq0s: Double? = null,
        val pfiSplitWarm: Map3d? = null,
        val rkw: Map3d? = null,
        val kflbts: Map3d? = null,
        val tabgbts: Double? = null,
        val kfzw: Map3d? = null,
        val krkte: Double? = null,
        val krktePfi: Double? = null,
        val krkteGdi: Double? = null,
        val slotKrktePfi: Double? = null,
        val slotKrkteGdi: Double? = null
    )

    /** Ordered Setup -> Map Definitions slots for this ECU family. */
    val setupSlots: List<MapSlot>

    /** Key canonical map names surfaced by the MCP/CLI `open_project` summary. */
    val agentKeyMapNames: List<String>

    /** Resolve ECU-family-specific calibration maps for closed-loop engine simulation. */
    fun resolveSnapshotExtras(ctx: SnapshotResolutionContext): PlatformSnapshotMaps
}
