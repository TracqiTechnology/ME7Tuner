package ecu.api

import data.parser.xdf.TableDefinition
import data.project.MapAssignment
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
        val byProfilePair: (String) -> Pair<TableDefinition, Map3d>? = { null },
        val byName2d: (List<String>) -> Map3d?,
        val byName2dPair: (List<String>) -> Pair<TableDefinition, Map3d>? = { null },
        val byNameAnyPair: (List<String>) -> Pair<TableDefinition, Map3d>? = { null },
        val byBoschSymbol: (symbols: List<String>, require2d: Boolean, requireScalar: Boolean, preferNameContains: String?) -> Map3d?,
        val byBoschSymbolPair: (symbols: List<String>, require2d: Boolean, requireScalar: Boolean, preferNameContains: String?) -> Pair<TableDefinition, Map3d>? = { _, _, _, _ -> null },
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

        fun symbolPair(
            vararg symbols: String,
            require2d: Boolean = false,
            requireScalar: Boolean = false,
            preferNameContains: String? = null
        ): Pair<TableDefinition, Map3d>? = byBoschSymbolPair(symbols.toList(), require2d, requireScalar, preferNameContains)

        fun name2d(vararg names: String): Map3d? = byName2d(names.toList())

        fun name2dPair(vararg names: String): Pair<TableDefinition, Map3d>? = byName2dPair(names.toList())

        fun nameAnyPair(vararg names: String): Pair<TableDefinition, Map3d>? = byNameAnyPair(names.toList())
    }

    /** Platform-specific maps resolved into an `EcuCalibrationSnapshot`. */
    data class PlatformSnapshotMaps(
        val kfldhbn: Map3d? = null,
        val kfurl: Map3d? = null,
        val kfprg: Map3d? = null,
        val kfldimx: Map3d? = null,
        val kfldrq0: Map3d? = null,
        val kfldrq1: Map3d? = null,
        val kfldrq2: Map3d? = null,
        val lamfa: Map3d? = null,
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
        val slotKrkteGdi: Double? = null,
        /** True when this ECU family always indexes `KFLDIMX` by relative boost (`plsolr_w`), even >= 800 hPa. */
        val kfldimxIsRelativePressure: Boolean = false
    )

    /** Ordered Setup -> Map Definitions slots for this ECU family. */
    val setupSlots: List<MapSlot>

    /** Key canonical map names surfaced by the MCP/CLI `open_project` summary. */
    val agentKeyMapNames: List<String>

    /** Resolve ECU-family-specific calibration maps for closed-loop engine simulation. */
    fun resolveSnapshotExtras(ctx: SnapshotResolutionContext): PlatformSnapshotMaps

    /** Normalized 2D PID gain map (`KFLDRQ0`/`KFLDRQ1`/`KFLDRQ2`) plus write-back denormalizer. */
    data class NormalizedPidMap(
        val pair: Pair<TableDefinition, Map3d>?,
        val forAnalysis: Map3d?,
        val zScale: Double = 1.0,
        val writeDenormalize: (Map3d) -> Map3d = { it },
    )

    /**
     * Normalized optimizer input maps in physical units (matching `EcuLogAdapter.parseOptimizerLogs`)
     * paired with write-back denormalizers so BIN writes preserve native ECU axis and Z scaling.
     */
    data class OptimizerMapNormalization(
        val kfldimxPair: Pair<TableDefinition, Map3d>? = null,
        val kfldimxForAnalysis: Map3d?,
        val kfldimxWriteDenormalize: (Map3d) -> Map3d = { it },
        val kfurlForAnalysis: Map3d?,
        val kfldrq0: NormalizedPidMap = NormalizedPidMap(null, null),
        val kfldrq1: NormalizedPidMap = NormalizedPidMap(null, null),
        val kfldrq2: NormalizedPidMap = NormalizedPidMap(null, null),
    )

    /**
     * Platform hook for normalizing optimizer inputs (e.g. ME7 5120-hack `KFLDIMX`, `KFURL`, and
     * `KFLDRQ0`/`KFLDRQ1`/`KFLDRQ2`) into physical mbar units and canonical `(x=lde, y=RPM)` layout,
     * and denormalizing suggested maps back to native BIN layout and scale.
     */
    fun normalizeOptimizerMaps(
        mapList: List<Pair<TableDefinition, Map3d>>,
        kfldimxPair: Pair<TableDefinition, Map3d>?,
        kfurlPair: Pair<TableDefinition, Map3d>?,
        kfldrq0Pair: Pair<TableDefinition, Map3d>? = null,
        kfldrq1Pair: Pair<TableDefinition, Map3d>? = null,
        kfldrq2Pair: Pair<TableDefinition, Map3d>? = null,
        hack5120: Boolean,
        selectedMaps: Map<String, MapAssignment> = emptyMap(),
    ): OptimizerMapNormalization = OptimizerMapNormalization(
        kfldimxPair = kfldimxPair,
        kfldimxForAnalysis = kfldimxPair?.second,
        kfurlForAnalysis = kfurlPair?.second,
        kfldrq0 = NormalizedPidMap(kfldrq0Pair, kfldrq0Pair?.second),
        kfldrq1 = NormalizedPidMap(kfldrq1Pair, kfldrq1Pair?.second),
        kfldrq2 = NormalizedPidMap(kfldrq2Pair, kfldrq2Pair?.second),
    )

    /**
     * Resolve a canonical Bosch map symbol or alias (e.g. `"LDRXN"`, `"LAMFA"`, `"MLHFM"`,
     * `"KFZW"`, `"KFZWOP"`, `"KRKATE"`, `"KRKATEPFI"`, `"RKW"`, `"PFI_SPLIT_WARM"`) from [mapList]
     * using platform-specific disambiguation (non-PSI/non-AFR views, stock vs 5120 scale, active
     * DS1 map-switch slot). Returns `null` when [name] is not a canonical alias so callers fall
     * back to exact/description lookup.
     */
    fun resolveCanonicalMap(
        name: String,
        mapList: List<Pair<TableDefinition, Map3d>>,
        hack5120: Boolean = false
    ): Pair<TableDefinition, Map3d>? = null
}
