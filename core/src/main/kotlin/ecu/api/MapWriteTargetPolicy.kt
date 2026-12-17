package ecu.api

import data.parser.xdf.TableDefinition
import domain.math.map.Map3d

/**
 * First-class abstraction for how logical calibrations map onto physical BIN tables.
 *
 * On stock Bosch ECUs (ME7, MED9, Motronic), each calibration owns one native table.
 * On DS1-patched MED17 ECUs, flex-fuel + map-switching duplicates key calibrations across
 * `Gasoline 0..9` and `Ethanol 0..9` slots that hard-overwrite the native Bosch table.
 *
 * Centralizing discovery, active-switch resolution, and native-overwrite warnings here
 * prevents fixing map-switching on one screen (`rk_w`) while missing it on another (`PFI share`).
 */
interface MapWriteTargetPolicy {

    /** Logical calibration table families that may be map-switched / flex-fuel duplicated. */
    enum class CalibrationMapFamily(val displayName: String) {
        KRKATE_PFI("KRKATE_PFI"),
        KRKATE_GDI("KRKATE_GDI"),
        PFI_SHARE_WARM("PFI_SPLIT_WARM"),
        PFI_SHARE_AVG_TEMP("PFI_SPLIT_AVG_TEMP"),
        KFZW_MAIN("KFZW"),
        RKW_TRIM("rk_w")
    }

    /** A single map-switched / flex-fuel table slot discovered in the active XDF/BIN. */
    data class SwitchSlot(
        val definition: TableDefinition,
        val map: Map3d,
        val fuelType: String,
        val mapSwitchIndex: Int,
        val variantLabel: String = ""
    )

    /** Discovered native + map-switched tables for one [CalibrationMapFamily]. */
    data class SwitchCatalog(
        val family: CalibrationMapFamily,
        val nativeTables: List<Pair<TableDefinition, Map3d>>,
        val gasolineSlots: List<SwitchSlot>,
        val ethanolSlots: List<SwitchSlot>
    ) {
        val totalSwitchSlots: Int get() = gasolineSlots.size + ethanolSlots.size
        val hasSwitchSlots: Boolean get() = totalSwitchSlots > 0
        val allSwitchPairs: List<Pair<TableDefinition, Map3d>>
            get() = (gasolineSlots + ethanolSlots).map { it.definition to it.map }
    }

    /** True when this ECU family supports flex-fuel / map-switched table overlays (e.g., MED17 DS1). */
    val supportsMapSwitching: Boolean

    /** Discover all native and map-switched tables belonging to [family] in [maps]. */
    fun discoverTargets(
        family: CalibrationMapFamily,
        maps: List<Pair<TableDefinition, Map3d>>
    ): SwitchCatalog

    /**
     * Resolve the active BIN targets for [family] given an optional logged [mapSwitch] index
     * and [ethanolPercent]. Falls back to native tables when no map-switch slots exist.
     */
    fun resolveActiveTargets(
        family: CalibrationMapFamily,
        maps: List<Pair<TableDefinition, Map3d>>,
        mapSwitch: Int? = null,
        ethanolPercent: Double? = null
    ): List<Pair<TableDefinition, Map3d>>

    /**
     * Resolved flex-fuel switch-label weight(s) for scalar lookup (e.g., KRKATE for reverse PFI
     * split). When [secondaryLabel] is non-null, callers linearly interpolate between primary and
     * secondary using [secondaryWeight] in `0..1`.
     */
    data class FuelSlotWeights(
        val primaryLabel: String,
        val secondaryLabel: String? = null,
        val secondaryWeight: Double = 0.0,
    )

    /**
     * Resolves the flex-fuel switch label(s) and interpolation weight for [targetDef] given
     * optional caller [mapSwitch] and [ethanolPercent].
     * Platform policies own all flex-fuel thresholds and label conventions here.
     */
    fun resolveFuelSlotWeights(
        family: CalibrationMapFamily,
        maps: List<Pair<TableDefinition, Map3d>>,
        targetDef: TableDefinition?,
        mapSwitch: Int? = null,
        ethanolPercent: Double? = null,
    ): FuelSlotWeights = FuelSlotWeights(primaryLabel = "Gasoline 0")

    /**
     * Returns a user-facing warning if the user is about to write ONLY a native table while
     * map-switched overlay tables exist in [maps] that will overwrite it at runtime, or `null`
     * when safe.
     */
    fun nativeWriteOverwriteWarning(
        family: CalibrationMapFamily,
        maps: List<Pair<TableDefinition, Map3d>>
    ): String?
}

/** Default policy for non-map-switched ECUs (ME7, MED9, Motronic). */
object NativeSingleTablePolicy : MapWriteTargetPolicy {
    override val supportsMapSwitching: Boolean = false

    override fun discoverTargets(
        family: MapWriteTargetPolicy.CalibrationMapFamily,
        maps: List<Pair<TableDefinition, Map3d>>
    ): MapWriteTargetPolicy.SwitchCatalog = MapWriteTargetPolicy.SwitchCatalog(
        family = family,
        nativeTables = emptyList(),
        gasolineSlots = emptyList(),
        ethanolSlots = emptyList()
    )

    override fun resolveActiveTargets(
        family: MapWriteTargetPolicy.CalibrationMapFamily,
        maps: List<Pair<TableDefinition, Map3d>>,
        mapSwitch: Int?,
        ethanolPercent: Double?
    ): List<Pair<TableDefinition, Map3d>> = emptyList()

    override fun nativeWriteOverwriteWarning(
        family: MapWriteTargetPolicy.CalibrationMapFamily,
        maps: List<Pair<TableDefinition, Map3d>>
    ): String? = null
}
