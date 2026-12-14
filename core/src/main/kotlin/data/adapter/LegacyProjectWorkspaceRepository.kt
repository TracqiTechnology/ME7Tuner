package data.adapter

import data.contract.Me7LogFileContract
import data.model.EcuPlatform
import data.parser.a2l.A2lCalibrationParser
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import data.preferences.MapPreference
import data.preferences.MapPreferenceManager
import data.preferences.a2l.A2lFilePreferences
import data.preferences.bin.BinFilePreferences
import data.preferences.filechooser.BinFileChooserPreferences
import data.preferences.filechooser.XdfFileChooserPreferences
import data.preferences.kfzw.KfzwPreferences
import data.preferences.kp.KpFileChooserPreferences
import data.preferences.kp.KpFilePreferences
import data.preferences.logheaderdefinition.LogHeaderPreference
import data.preferences.xdf.XdfFilePreferences
import data.profile.ConfigurationProfile
import data.profile.MapDefinitionRef
import data.profile.ProfileManager
import data.project.CurrentProject
import data.project.draft.DraftState
import data.project.draft.Drafts
import domain.math.map.Map3d
import domain.port.ProjectWorkspaceRepository
import domain.port.ProjectWorkspaceState
import domain.port.SetupMapSlotDescriptor
import domain.port.WorkspaceOpenDraft
import domain.port.WorkspaceRevisionBin
import ecu.registry.EcuModules
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import java.io.Closeable
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * Strangler-fig adapter bridging MxT's legacy global project, file-preference, profile,
 * draft, and log-header singletons to the pure [ProjectWorkspaceRepository] domain port.
 *
 * Uses [Dispatchers.Unconfined] with [CoroutineStart.UNDISPATCHED] so every upstream
 * singleton mutation projects synchronously into [state].
 */
class LegacyProjectWorkspaceRepository : ProjectWorkspaceRepository, Closeable {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val headerTick = AtomicInteger(0)
    private val _headerVersion = MutableStateFlow(0)

    private val _state = MutableStateFlow(snapshotNow())
    override val state: StateFlow<ProjectWorkspaceState> = _state.asStateFlow()

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            merge(
                CurrentProject.car,
                CurrentProject.store,
                Drafts.car,
                Drafts.version,
                XdfFilePreferences.file,
                BinFilePreferences.file,
                A2lFilePreferences.file,
                KpFilePreferences.file,
                XdfParser.parseError,
                A2lCalibrationParser.parseError,
                A2lCalibrationParser.characteristicCount,
                ProfileManager.defaultProfiles,
                ProfileManager.userProfiles,
                ProfileManager.unresolvedRefs,
                ProfileManager.profileVersion,
                _headerVersion
            ).collect {
                _state.value = snapshotNow()
            }
        }
    }

    override fun lastXdfDirectory(): String = XdfFileChooserPreferences.lastDirectory
    override fun lastBinDirectory(): String = BinFileChooserPreferences.lastDirectory
    override fun lastKpDirectory(): String = KpFileChooserPreferences.lastDirectory

    override fun selectXdfFile(file: File) {
        CurrentProject.switchDefinitionFile(xdf = file, clearMapsOnNew = true)
        XdfFileChooserPreferences.lastDirectory = file.parent
    }

    override fun selectBinFile(file: File) {
        BinFilePreferences.setFile(file)
        BinFileChooserPreferences.lastDirectory = file.parent
    }

    override fun selectA2lFile(file: File) {
        CurrentProject.switchDefinitionFile(a2l = file, clearMapsOnNew = false)
        XdfFileChooserPreferences.lastDirectory = file.parent
    }

    override fun selectKpFile(file: File) {
        CurrentProject.switchDefinitionFile(kp = file, clearMapsOnNew = true)
        KpFileChooserPreferences.lastDirectory = file.parent
    }

    override fun setVin(vin: String) {
        CurrentProject.setVin(vin)
    }

    override fun setHack5120(enabled: Boolean) {
        CurrentProject.setHack5120(enabled)
    }

    override fun setupSlots(platform: EcuPlatform): List<SetupMapSlotDescriptor> =
        EcuModules.forPlatform(platform).mapCatalog.setupSlots.map { slot ->
            SetupMapSlotDescriptor(
                slotId = slot.preference.id,
                title = slot.title,
                isKfzwPrimary = slot.preference === KfzwPreferences,
                recommendedPredicate = slot.recommendedPredicate
            )
        }

    override fun selectedSetupMap(
        slotId: String,
        tables: List<Pair<TableDefinition, Map3d>>
    ): Pair<TableDefinition, Map3d>? = findPreference(slotId)?.resolveIn(tables)

    override fun selectSetupMap(slotId: String, definition: TableDefinition) {
        findPreference(slotId)?.setSelectedMap(definition)
    }

    override fun configuredMapCount(tables: List<Pair<TableDefinition, Map3d>>): Int =
        MapPreferenceManager.all().count { it.resolveIn(tables) != null }

    override fun resolveMapRef(
        ref: MapDefinitionRef,
        definitions: List<TableDefinition>
    ): TableDefinition? = ProfileManager.resolveMapRef(ref, definitions)

    override fun applyProfileToCar(profile: ConfigurationProfile): String? =
        CurrentProject.applyProfile(profile)

    override fun autoApplyProfile(profile: ConfigurationProfile) {
        ProfileManager.applyProfile(profile)
        CurrentProject.captureNow()
    }

    override fun loadProfileFromFile(file: File): Result<ConfigurationProfile> = runCatching {
        ProfileManager.loadFromFile(file)
    }

    override fun addUserProfile(profile: ConfigurationProfile) {
        ProfileManager.addUserProfile(profile)
    }

    override fun exportCurrentProfile(name: String): ConfigurationProfile =
        ProfileManager.exportCurrentProfile(name)

    override fun saveProfileToFile(profile: ConfigurationProfile, file: File): Result<Unit> = runCatching {
        ProfileManager.saveToFile(profile, file)
    }

    override fun setLogHeader(header: Me7LogFileContract.Header, value: String) {
        LogHeaderPreference.setHeader(header, value)
        _headerVersion.value = headerTick.incrementAndGet()
    }

    override fun close() {
        scope.cancel()
    }

    private fun findPreference(slotId: String): MapPreference? {
        MapPreferenceManager.all().firstOrNull { it.id == slotId }?.let { return it }
        for (platform in EcuPlatform.entries) {
            EcuModules.forPlatform(platform).mapCatalog.setupSlots
                .firstOrNull { it.preference.id == slotId }
                ?.let { return it.preference }
        }
        return null
    }

    private fun snapshotNow(): ProjectWorkspaceState {
        val car = CurrentProject.car.value
        val store = CurrentProject.store.value
        val draftCar = Drafts.car.value
        val openDraft = draftCar?.let { (Drafts.stateOf(it) as? DraftState.Open)?.draft }
        val revisions = if (car != null) {
            car.revisions.sortedByDescending { it.number }.mapNotNull { rev ->
                val f = store.revisionBin(car.id, rev.number)
                if (f.isFile) {
                    WorkspaceRevisionBin(
                        number = rev.number,
                        name = rev.name,
                        onTheCar = rev.onTheCar,
                        file = f
                    )
                } else null
            }
        } else emptyList()

        val unresolved = ProfileManager.unresolvedRefs.value
        return ProjectWorkspaceState(
            openCarId = car?.id,
            openCarFamily = car?.family,
            openCarVin = car?.vin,
            openCarHack5120 = car?.hack5120 ?: false,
            openCarProfileName = car?.profileName,
            xdfFile = XdfFilePreferences.file.value,
            binFile = BinFilePreferences.file.value,
            a2lFile = A2lFilePreferences.file.value,
            kpFile = KpFilePreferences.file.value,
            xdfParseError = XdfParser.parseError.value,
            a2lParseError = A2lCalibrationParser.parseError.value,
            a2lCharacteristicCount = A2lCalibrationParser.characteristicCount.value,
            defaultProfiles = ProfileManager.defaultProfiles.value,
            userProfiles = ProfileManager.userProfiles.value,
            unresolvedMapRefsBySlotId = unresolved.maps.mapKeys { (pref, _) -> pref.id },
            unresolvedKfzwSwitchRefs = unresolved.kfzwSwitch,
            revisions = revisions,
            openDraft = openDraft?.let {
                WorkspaceOpenDraft(number = it.number, parent = it.parent, binFile = it.binFile)
            },
            draftVersion = Drafts.version.value,
            logHeaders = Me7LogFileContract.Header.entries.associateWith { LogHeaderPreference.getHeader(it) }
        )
    }
}
