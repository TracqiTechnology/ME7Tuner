package data.adapter

import data.parser.a2l.A2lCalibrationParser
import data.parser.bin.BinParser
import data.parser.csv.WinOlsCsvParser
import data.parser.kp.KpHintParser
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import data.preferences.MapPreference
import data.preferences.MapPreferenceManager
import data.preferences.bin.BinFilePreferences
import data.preferences.kffwtbr.KffwtbrPreferences
import data.preferences.kfldhbn.KfldhbnPreferences
import data.preferences.kfldimx.KfldimxPreferences
import data.preferences.kfldiopu.KfldioPuPreferences
import data.preferences.kfldrl.KfldrlPreferences
import data.preferences.a2l.A2lFilePreferences
import data.preferences.kfldrq0.Kfldrq0Preferences
import data.preferences.kfldrq1.Kfldrq1Preferences
import data.preferences.kfldrq2.Kfldrq2Preferences
import data.preferences.kfmiop.KfmiopPreferences
import data.preferences.kfmirl.KfmirlPreferences
import data.preferences.kfpbrk.KfpbrkPreferences
import data.preferences.kfpbrknw.KfpbrknwPreferences
import data.preferences.kfprg.KfprgPreferences
import data.preferences.kfurl.KfurlPreferences
import data.preferences.kfvpdksd.KfvpdksdPreferences
import data.preferences.kfwdkmsn.KfwdkmsnPreferences
import data.preferences.kfzw.KfzwPreferences
import data.preferences.kfzw.KfzwSwitchMapPreferences
import data.preferences.kfzwop.KfzwopPreferences
import data.preferences.krkte.KrkteGdiPreferences
import data.preferences.krkte.KrktePfiPreferences
import data.preferences.krkte.KrktePreferences
import data.preferences.mlhfm.MlhfmPreferences
import data.preferences.rkw.RkwPreferences
import data.preferences.tvub.TvubPfiPreferences
import data.preferences.wdkugdn.WdkugdnPreferences
import data.project.CurrentProject
import data.project.MapAssignment
import data.writer.BinWriter
import domain.math.map.Map3d
import domain.port.CalibrationMapSlot
import domain.port.CalibrationRepository
import domain.port.CalibrationState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * Strangler-fig data adapter bridging the legacy global parser/preference singletons
 * ([BinParser], [XdfParser], [WinOlsCsvParser], [KpHintParser], [A2lCalibrationParser],
 * [BinFilePreferences], [MapPreferenceManager], [BinWriter], [CurrentProject])
 * to the pure [CalibrationRepository] domain port.
 *
 * Uses [Dispatchers.Unconfined] for state aggregation so updates are immediately observable
 * without an extra thread hop, preserving synchronous test determinism.
 */
class LegacyCalibrationRepository : CalibrationRepository, Closeable {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val selectionTick = AtomicInteger(0)
    private val _selectionVersion = MutableStateFlow(0)
    private val switchMapsTick = AtomicInteger(0)
    private val _switchMapsVersion = MutableStateFlow(0)
    private val secondaryTick = AtomicInteger(0)
    private val _secondaryVersion = MutableStateFlow(0)
    private val _definitions = MutableStateFlow(mergedDefinitionsNow())
    private val _state = MutableStateFlow(snapshotNow())

    override val state: StateFlow<CalibrationState> = _state.asStateFlow()

    init {
        // Observe merged XDF / CSV / KP / A2L table definitions
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            combine(
                XdfParser.tableDefinitions,
                WinOlsCsvParser.definitions,
                KpHintParser.definitions,
                A2lCalibrationParser.tableDefinitions
            ) { xdf, csv, kp, a2l ->
                BinParser.mergeDefinitions(xdf, csv, kp, a2l)
            }.collect { merged ->
                _definitions.value = merged
            }
        }
        // Observe map-slot preference changes
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            merge(
                MapPreferenceManager.changeVersion,
                MlhfmPreferences.mapChanged,
                RkwPreferences.mapChanged,
                KfmiopPreferences.mapChanged,
                KfmirlPreferences.mapChanged,
                KfzwopPreferences.mapChanged,
                KfzwPreferences.mapChanged,
                KfvpdksdPreferences.mapChanged,
                KrktePreferences.mapChanged,
                KrktePfiPreferences.mapChanged,
                KrkteGdiPreferences.mapChanged,
                TvubPfiPreferences.mapChanged,
                WdkugdnPreferences.mapChanged,
                KfwdkmsnPreferences.mapChanged,
                KfurlPreferences.mapChanged,
                KfprgPreferences.mapChanged,
                KfpbrkPreferences.mapChanged,
                KfpbrknwPreferences.mapChanged,
                KfldrlPreferences.mapChanged,
                KfldimxPreferences.mapChanged,
                KfldhbnPreferences.mapChanged,
                KfldioPuPreferences.mapChanged,
                KffwtbrPreferences.mapChanged,
                Kfldrq0Preferences.mapChanged,
                Kfldrq1Preferences.mapChanged,
                Kfldrq2Preferences.mapChanged
            ).collect {
                _selectionVersion.value = selectionTick.incrementAndGet()
            }
        }
        // Observe KFZW map-switch slot mutations
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            KfzwSwitchMapPreferences.switchMapsChanged.collect {
                _switchMapsVersion.value = switchMapsTick.incrementAndGet()
            }
        }
        // Observe secondary A2L/KP/XDF metadata streams (definitionsWithSource, characteristicCount, parse errors)
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            merge(
                A2lFilePreferences.file,
                A2lCalibrationParser.definitionsWithSource,
                A2lCalibrationParser.characteristicCount,
                A2lCalibrationParser.parseError,
                KpHintParser.hints,
                XdfParser.parseError
            ).collect {
                _secondaryVersion.value = secondaryTick.incrementAndGet()
            }
        }
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            combine(
                BinParser.mapList,
                BinFilePreferences.file,
                BinParser.mapSource,
                BinParser.readCommit,
                BinWriter.commitCount
            ) { tables, binFile, mapSource, readCommit, writeCommit ->
                CalibrationState(
                    tables = tables,
                    tableDefinitions = _definitions.value,
                    binFile = binFile,
                    mapSource = mapSource,
                    readCommit = readCommit,
                    writeCommit = writeCommit,
                    mapSelectionVersion = _selectionVersion.value,
                    switchMapsVersion = _switchMapsVersion.value,
                    kpHints = KpHintParser.hints.value,
                    kpDefinitions = KpHintParser.definitions.value,
                    csvDefinitions = WinOlsCsvParser.definitions.value,
                    a2lDefinitions = A2lCalibrationParser.definitionsWithSource.value.definitions,
                    a2lCharacteristicCount = A2lCalibrationParser.characteristicCount.value,
                    a2lFile = A2lFilePreferences.file.value.takeIf { it.path.isNotEmpty() },
                    a2lDefinitionsSourceFile = A2lCalibrationParser.definitionsWithSource.value.file,
                    a2lParseError = A2lCalibrationParser.parseError.value,
                    xdfDefinitions = XdfParser.tableDefinitions.value,
                    xdfParseError = XdfParser.parseError.value
                )
            }.combine(_definitions) { base, defs ->
                base.copy(
                    tableDefinitions = defs,
                    kpHints = KpHintParser.hints.value,
                    kpDefinitions = KpHintParser.definitions.value,
                    csvDefinitions = WinOlsCsvParser.definitions.value,
                    a2lDefinitions = A2lCalibrationParser.definitionsWithSource.value.definitions,
                    a2lCharacteristicCount = A2lCalibrationParser.characteristicCount.value,
                    a2lFile = A2lFilePreferences.file.value.takeIf { it.path.isNotEmpty() },
                    a2lDefinitionsSourceFile = A2lCalibrationParser.definitionsWithSource.value.file,
                    a2lParseError = A2lCalibrationParser.parseError.value,
                    xdfDefinitions = XdfParser.tableDefinitions.value,
                    xdfParseError = XdfParser.parseError.value
                )
            }.combine(_selectionVersion) { base, selVer ->
                base.copy(mapSelectionVersion = selVer)
            }.combine(_switchMapsVersion) { base, swVer ->
                base.copy(switchMapsVersion = swVer)
            }.combine(_secondaryVersion) { base, _ ->
                base.copy(
                    kpHints = KpHintParser.hints.value,
                    kpDefinitions = KpHintParser.definitions.value,
                    csvDefinitions = WinOlsCsvParser.definitions.value,
                    a2lDefinitions = A2lCalibrationParser.definitionsWithSource.value.definitions,
                    a2lCharacteristicCount = A2lCalibrationParser.characteristicCount.value,
                    a2lFile = A2lFilePreferences.file.value.takeIf { it.path.isNotEmpty() },
                    a2lDefinitionsSourceFile = A2lCalibrationParser.definitionsWithSource.value.file,
                    a2lParseError = A2lCalibrationParser.parseError.value,
                    xdfDefinitions = XdfParser.tableDefinitions.value,
                    xdfParseError = XdfParser.parseError.value
                )
            }.collect { next ->
                _state.value = next
            }
        }
    }

    override fun selectedMapAssignments(): Map<String, MapAssignment> = buildMap {
        for (slot in CalibrationMapSlot.entries) {
            val pref = preferenceFor(slot)
            val snap = pref.snapshotState()
            if (snap.title != null || snap.description != null || snap.unit != null) {
                put(slot.storageKey, MapAssignment(snap.title, snap.description, snap.unit))
            }
        }
    }

    override fun findMap(slot: CalibrationMapSlot): Pair<TableDefinition, Map3d>? =
        preferenceFor(slot).resolveIn(_state.value.tables)

    override fun selectMap(slot: CalibrationMapSlot, definition: TableDefinition) {
        preferenceFor(slot).setSelectedMap(definition)
    }

    override fun kfzwSwitchMapCount(): Int = KfzwSwitchMapPreferences.count

    override fun kfzwSwitchMaps(): List<Pair<Int, Pair<TableDefinition, Map3d>?>> {
        val tables = _state.value.tables
        val n = KfzwSwitchMapPreferences.count
        return (0 until n).map { i -> i to KfzwSwitchMapPreferences.getSlot(i).resolveIn(tables) }
    }

    override fun addKfzwSwitchMap(definition: TableDefinition) {
        KfzwSwitchMapPreferences.addMap(definition)
    }

    override fun removeKfzwSwitchMap(index: Int) {
        KfzwSwitchMapPreferences.removeMap(index)
    }

    override fun replaceAllKfzwSwitchMaps(definitions: List<TableDefinition>) {
        KfzwSwitchMapPreferences.replaceAll(definitions)
    }

    override fun readTablesFromBin(
        binFile: File,
        definitions: List<TableDefinition>
    ): Result<List<Pair<TableDefinition, Map3d>>> = runCatching {
        if (!binFile.isFile) error("BIN file not found: ${binFile.path}")
        BinParser.parseToList(ByteArrayInputStream(binFile.readBytes()), definitions)
    }

    override fun findRevisionBin(carId: String, revisionNumber: Int): File? =
        CurrentProject.store.value.revisionBin(carId, revisionNumber)

    override fun close() {
        scope.cancel()
    }

    private fun preferenceFor(slot: CalibrationMapSlot): MapPreference = when (slot) {
        CalibrationMapSlot.MLHFM -> MlhfmPreferences
        CalibrationMapSlot.RKW -> RkwPreferences
        CalibrationMapSlot.KFMIOP -> KfmiopPreferences
        CalibrationMapSlot.KFMIRL -> KfmirlPreferences
        CalibrationMapSlot.KFZWOP -> KfzwopPreferences
        CalibrationMapSlot.KFZW -> KfzwPreferences
        CalibrationMapSlot.KFVPDKSD -> KfvpdksdPreferences
        CalibrationMapSlot.KRKTE -> KrktePreferences
        CalibrationMapSlot.KRKTE_PFI -> KrktePfiPreferences
        CalibrationMapSlot.KRKTE_GDI -> KrkteGdiPreferences
        CalibrationMapSlot.TVUB_PFI -> TvubPfiPreferences
        CalibrationMapSlot.WDKUGDN -> WdkugdnPreferences
        CalibrationMapSlot.KFWDKMSN -> KfwdkmsnPreferences
        CalibrationMapSlot.KFURL -> KfurlPreferences
        CalibrationMapSlot.KFPRG -> KfprgPreferences
        CalibrationMapSlot.KFPBRK -> KfpbrkPreferences
        CalibrationMapSlot.KFPBRKNW -> KfpbrknwPreferences
        CalibrationMapSlot.KFLDRL -> KfldrlPreferences
        CalibrationMapSlot.KFLDIMX -> KfldimxPreferences
        CalibrationMapSlot.KFLDHBN -> KfldhbnPreferences
        CalibrationMapSlot.KFLDIOPU -> KfldioPuPreferences
        CalibrationMapSlot.KFFWTBR -> KffwtbrPreferences
        CalibrationMapSlot.KFLDRQ0 -> Kfldrq0Preferences
        CalibrationMapSlot.KFLDRQ1 -> Kfldrq1Preferences
        CalibrationMapSlot.KFLDRQ2 -> Kfldrq2Preferences
    }

    private fun mergedDefinitionsNow(): List<TableDefinition> = BinParser.mergeDefinitions(
        XdfParser.tableDefinitions.value,
        WinOlsCsvParser.definitions.value,
        KpHintParser.definitions.value,
        A2lCalibrationParser.tableDefinitions.value
    )

    private fun snapshotNow(): CalibrationState = CalibrationState(
        tables = BinParser.mapList.value,
        tableDefinitions = _definitions.value,
        binFile = BinFilePreferences.file.value,
        mapSource = BinParser.mapSource.value,
        readCommit = BinParser.readCommit.value,
        writeCommit = BinWriter.commitCount.value,
        mapSelectionVersion = _selectionVersion.value,
        switchMapsVersion = _switchMapsVersion.value,
        kpHints = KpHintParser.hints.value,
        kpDefinitions = KpHintParser.definitions.value,
        csvDefinitions = WinOlsCsvParser.definitions.value,
        a2lDefinitions = A2lCalibrationParser.definitionsWithSource.value.definitions,
        a2lCharacteristicCount = A2lCalibrationParser.characteristicCount.value,
        a2lFile = A2lFilePreferences.file.value.takeIf { it.path.isNotEmpty() },
        a2lDefinitionsSourceFile = A2lCalibrationParser.definitionsWithSource.value.file,
        a2lParseError = A2lCalibrationParser.parseError.value,
        xdfParseError = XdfParser.parseError.value
    )
}
