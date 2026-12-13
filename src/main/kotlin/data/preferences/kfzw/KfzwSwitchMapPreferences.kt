package data.preferences.kfzw

import data.parser.bin.BinParser
import data.parser.xdf.TableDefinition
import data.preferences.MapPreference
import data.preferences.MapPreferenceManager
import data.profile.MapDefinitionRef
import domain.math.map.Map3d
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import java.util.prefs.Preferences

object KfzwSwitchMapPreferences {
    private const val COUNT_KEY = "kfzw_switch_count"
    private val prefs = Preferences.userNodeForPackage(KfzwSwitchMapPreferences::class.java)

    private val _switchMapsChanged = MutableSharedFlow<Unit>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val switchMapsChanged: SharedFlow<Unit> = _switchMapsChanged.asSharedFlow()

    private val slots = mutableMapOf<Int, MapPreference>()

    var count: Int
        get() = prefs.getInt(COUNT_KEY, 0)
        private set(value) { prefs.putInt(COUNT_KEY, value) }

    fun getSlot(index: Int): MapPreference {
        return slots.getOrPut(index) {
            MapPreference(
                "kfzw_switch_${index}_title",
                "kfzw_switch_${index}_description",
                "kfzw_switch_${index}_unit"
            )
        }
    }

    fun addMap(tableDefinition: TableDefinition) {
        val idx = count
        getSlot(idx).setSelectedMap(tableDefinition)
        count = idx + 1
        _switchMapsChanged.tryEmit(Unit)
        MapPreferenceManager.notifyChanged()
    }

    fun removeMap(index: Int) {
        val n = count
        if (index < 0 || index >= n) return

        // Shift all slots above index down by one using raw persisted state so removal
        // works even when no BIN is currently loaded or a parse is in flight.
        for (i in index until n - 1) {
            getSlot(i).restoreState(getSlot(i + 1).snapshotState())
        }
        // Clear the last slot
        getSlot(n - 1).clear()
        slots.remove(n - 1)
        count = n - 1
        _switchMapsChanged.tryEmit(Unit)
        MapPreferenceManager.notifyChanged()
    }

    fun getAllSelectedMaps(): List<Pair<Int, Pair<TableDefinition, Map3d>?>> {
        val n = count
        return (0 until n).map { i -> i to getSlot(i).getSelectedMap() }
    }

    fun clear() {
        val n = count
        for (i in 0 until n) {
            getSlot(i).clear()
            slots.remove(i)
        }
        count = 0
        _switchMapsChanged.tryEmit(Unit)
        MapPreferenceManager.notifyChanged()
    }

    /**
     * Auto-discover all DS1 MAIN map-switch ignition tables (`Gasoline 0..N` & `Ethanol 0..N`)
     * from a parsed MED17 BIN/XDF (supports both DAZA `GDI` and DNWA `GDI+-PFI` MAIN naming).
     */
    fun enumerateDs1MainSwitchMaps(mapList: List<Pair<TableDefinition, Map3d>>): List<TableDefinition> {
        val pattern = Regex(
            """^Ignition\s+GDI(?:\+-PFI)?\s+ex\s+cam\s+control/std\s+valve\s+lift\s+\(MAIN\)\s+(Gasoline|Ethanol)\s+(\d+)$""",
            RegexOption.IGNORE_CASE
        )
        val seen = HashSet<Int>()
        data class Entry(val slot: Int, val isEthanol: Boolean, val def: TableDefinition)
        val found = mutableListOf<Entry>()
        for ((def, map) in mapList) {
            if (map.xAxis.isEmpty() || map.yAxis.isEmpty() || map.zAxis.isEmpty()) continue
            val m = pattern.find(def.tableName) ?: continue
            if (!seen.add(def.zAxis.address)) continue
            val isEth = m.groupValues[1].equals("Ethanol", ignoreCase = true)
            val slot = m.groupValues[2].toIntOrNull() ?: 0
            found += Entry(slot, isEth, def)
        }
        return found.sortedWith(compareBy<Entry> { it.slot }.thenBy { if (it.isEthanol) 1 else 0 }).map { it.def }
    }

    /** Replace all configured switch map slots with [defs] in a single update. */
    fun replaceAll(defs: List<TableDefinition>) {
        restoreRefs(defs.map { MapDefinitionRef(it.tableName, it.tableDescription, it.zAxis.unit) })
    }

    /** The stored switch maps as references, read without resolving them against a parse. */
    internal fun snapshotRefs(): List<MapDefinitionRef> = (0 until count).mapNotNull { i ->
        val state = getSlot(i).snapshotState()
        if (state.title.isNullOrEmpty() && state.description.isNullOrEmpty()) null
        else MapDefinitionRef(state.title.orEmpty(), state.description.orEmpty(), state.unit.orEmpty())
    }

    /** Replaces the switch maps by [refs] without needing a parse (slots resolve when read). */
    internal fun restoreRefs(refs: List<MapDefinitionRef>) {
        val old = count
        for (i in 0 until maxOf(old, refs.size)) {
            val ref = refs.getOrNull(i)
            getSlot(i).restoreState(
                if (ref == null) MapPreference.State(null, null, null)
                else MapPreference.State(ref.tableName, ref.tableDescription, ref.unit)
            )
        }
        count = refs.size
        _switchMapsChanged.tryEmit(Unit)
        MapPreferenceManager.notifyChanged()
    }
}
