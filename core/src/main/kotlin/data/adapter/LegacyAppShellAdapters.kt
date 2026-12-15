package data.adapter

import data.logger.LogSession
import data.logs.ImportResult
import data.logs.ProjectAccess
import data.logs.StoredLog
import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import data.preferences.MapPreferenceManager
import data.preferences.bin.BinFilePreferences
import data.preferences.csv.WinOlsCsvFilePreferences
import data.preferences.kp.KpFilePreferences
import data.preferences.logheaderdefinition.LogHeaderPreference
import data.preferences.platform.EcuPlatformPreference
import data.preferences.xdf.XdfFilePreferences
import data.profile.ConfigurationProfile
import data.profile.ProfileManager
import data.project.Car
import data.project.CarDefinitions
import data.project.CarSetup
import data.project.CurrentProject
import data.project.Customer
import data.project.DefinitionEntry
import data.project.Detection
import data.project.EcuDetector
import data.project.Revision
import data.project.UnreadableCar
import data.project.draft.Draft
import data.project.draft.DraftCar
import data.project.draft.DraftRevision
import data.project.draft.DraftState
import data.project.draft.Drafts
import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.port.AppProjectRepository
import domain.port.CarLogLibraryRepository
import domain.port.DraftRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.Closeable
import java.io.File
import java.time.LocalDate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Temporary strangler-fig adapters bridging legacy `CurrentProject` / `Drafts` / `ProjectAccess`
 * to the new app-shell ports while unmigrated tests still drive legacy singletons directly.
 * Deleted in Slice B6 once all tests run on `AppProjectController` and `ProjectStore`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LegacyAppProjectRepository : AppProjectRepository, Closeable {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    override val customers: StateFlow<List<Customer>> =
        CurrentProject.store.flatMapLatest { it.customers }
            .stateIn(scope, SharingStarted.Eagerly, CurrentProject.store.value.customers.value)

    override val cars: StateFlow<List<Car>> =
        CurrentProject.store.flatMapLatest { it.cars }
            .stateIn(scope, SharingStarted.Eagerly, CurrentProject.store.value.cars.value)

    override val unreadableCars: StateFlow<List<UnreadableCar>> =
        CurrentProject.store.flatMapLatest { it.unreadableCars }
            .stateIn(scope, SharingStarted.Eagerly, CurrentProject.store.value.unreadableCars.value)

    override val openCustomer: StateFlow<Customer?> get() = CurrentProject.customer
    override val openCar: StateFlow<Car?> get() = CurrentProject.car
    override val openEcuFamily: StateFlow<EcuPlatform?> =
        combine(CurrentProject.ecuFamily, EcuPlatformPreference.platformFlow) { _, prefPlatform ->
            prefPlatform
        }.stateIn(scope, SharingStarted.Eagerly, EcuPlatformPreference.platform)
    override val migrationError: StateFlow<String?> get() = CurrentProject.migrationError
    override val defaultProfiles: StateFlow<List<ConfigurationProfile>> get() = ProfileManager.defaultProfiles
    override val userProfiles: StateFlow<List<ConfigurationProfile>> get() = ProfileManager.userProfiles

    override fun addCustomer(name: String, email: String?): Customer =
        CurrentProject.store.value.addCustomer(name, email)

    override fun openCustomer(id: String) = CurrentProject.openCustomer(id)
    override fun closeCustomer() = CurrentProject.closeCustomer()

    override fun createCar(
        customerId: String,
        name: String,
        family: EcuPlatform,
        stockBin: File,
        definitions: CarDefinitions,
        profileName: String?,
        partNumber: String?,
        workingBin: File,
        r0Name: String,
        setup: CarSetup,
    ): Car = CurrentProject.store.value.createCar(
        customerId, name, family, stockBin, definitions, profileName, partNumber, workingBin, r0Name, setup
    )

    override fun createCarWithoutBin(
        customerId: String,
        name: String,
        family: EcuPlatform,
        workingBin: String?,
        definitions: CarDefinitions,
        profileName: String?,
        partNumber: String?,
        setup: CarSetup,
    ): Car = CurrentProject.store.value.createCarWithoutBin(
        customerId, name, family, workingBin, definitions, profileName, partNumber, setup
    )

    override fun openCar(id: String) = CurrentProject.openCar(id)
    override fun closeCar() = CurrentProject.closeCar()
    override fun openRevision(revisionNumber: Int) = CurrentProject.openRevision(revisionNumber)
    override fun markRevisionOnTheCar(revisionNumber: Int) = CurrentProject.markRevisionOnTheCar(revisionNumber)

    override fun importRevision(
        carId: String,
        bin: File,
        name: String,
        flashedOn: LocalDate?,
        onTheCar: Boolean,
        parent: Int?,
        definitionId: String?,
    ): Revision = CurrentProject.store.value.importRevision(
        carId, bin, name, flashedOn, onTheCar, parent, definitionId
    )

    override fun addDefinition(carId: String, definitions: CarDefinitions): DefinitionEntry =
        CurrentProject.store.value.addDefinition(carId, definitions)

    override fun selectRevisionDefinition(revisionNumber: Int, definitionId: String) =
        CurrentProject.selectRevisionDefinition(revisionNumber, definitionId)

    override fun selectActiveDefinition(definitionId: String) =
        CurrentProject.selectActiveDefinition(definitionId)

    override fun switchDefinitionFile(
        xdf: File?,
        kp: File?,
        a2l: File?,
        winOlsCsv: File?,
        clearMapsOnNew: Boolean,
    ) {
        if (xdf != null || kp != null || a2l != null) {
            CurrentProject.switchDefinitionFile(xdf = xdf, kp = kp, a2l = a2l, clearMapsOnNew = clearMapsOnNew)
        }
        winOlsCsv?.let { WinOlsCsvFilePreferences.setFile(it) }
    }

    override fun clearKpFile() = KpFilePreferences.clear()
    override fun clearWinOlsCsvFile() = WinOlsCsvFilePreferences.clear()
    override fun setWorkingBin(file: File) = BinFilePreferences.setFile(file)

    override fun setVin(raw: String?) = CurrentProject.setVin(raw)
    override fun setHack5120(enabled: Boolean) = CurrentProject.setHack5120(enabled)
    override fun setProfileName(name: String?) = CurrentProject.setProfileName(name)

    override fun applyProfile(
        profile: ConfigurationProfile,
        tableDefinitions: List<TableDefinition>,
    ): String? = CurrentProject.applyProfile(profile)

    override fun addUserProfile(profile: ConfigurationProfile) = ProfileManager.addUserProfile(profile)

    override fun loadProfileFromFile(file: File): Result<ConfigurationProfile> =
        runCatching { ProfileManager.loadFromFile(file) }

    override fun saveProfileToFile(profile: ConfigurationProfile, file: File): Result<Unit> =
        runCatching { ProfileManager.saveToFile(profile, file) }

    override fun exportOpenCarProfile(
        name: String,
        tables: List<Pair<TableDefinition, Map3d>>,
    ): ConfigurationProfile = ProfileManager.exportCurrentProfile(name)

    override fun detectEcuForBin(bin: File): Detection =
        EcuDetector.detect(bin, ProfileManager.defaultProfiles.value + ProfileManager.userProfiles.value)

    override fun revisionBin(carId: String, revisionNumber: Int): File =
        CurrentProject.store.value.revisionBin(carId, revisionNumber)

    override fun carDir(carId: String): File =
        CurrentProject.store.value.carDir(carId)

    override fun resetActiveWorkspace() {
        MapPreferenceManager.clear()
        LogHeaderPreference.loadHeaders()
        XdfFilePreferences.clear()
        BinFilePreferences.clear()
        KpFilePreferences.clear()
    }

    override fun flushOnExit() = CurrentProject.captureNow()

    override fun close() {
        scope.cancel()
    }
}

class LegacyDraftRepository : DraftRepository {
    override val car: StateFlow<DraftCar?> get() = Drafts.car
    override val version: StateFlow<Long> get() = Drafts.version
    override val state: StateFlow<DraftState> get() = Drafts.state
    override val current: StateFlow<Draft?> get() = Drafts.current
    override val writeTarget: StateFlow<WriteTarget> get() = Drafts.writeTarget

    override fun stateOf(car: DraftCar): DraftState = Drafts.stateOf(car)
    override fun draftOf(car: DraftCar): Draft? = Drafts.draftOf(car)
    override fun baseRevision(car: DraftCar): DraftRevision? = Drafts.baseRevision(car)
    override fun latest(car: DraftCar): DraftRevision? = Drafts.latest(car)
    override fun markableRevision(car: DraftCar): DraftRevision? = Drafts.markableRevision(car)
    override fun onTheCar(car: DraftCar): Int? = Drafts.onTheCar(car)
    override fun resolveWriteTarget(): WriteTarget = Drafts.resolveWriteTarget()

    override fun create(car: DraftCar, fromParent: Int?): Draft = Drafts.create(car, fromParent)
    override fun open(car: DraftCar): Draft? = Drafts.open(car)
    override fun finish(car: DraftCar, name: String): DraftRevision = Drafts.finish(car, name)
    override fun discard(car: DraftCar): Draft? = Drafts.discard(car)
    override fun markFlashed(car: DraftCar, number: Int, on: LocalDate) = Drafts.markFlashed(car, number, on)
    override fun lockedReason(file: File): String? = Drafts.lockedReason(file)
    override fun parentLogsOf(car: DraftCar, parentRevision: Int): List<File>? =
        Drafts.parentLogs.logsOf(car, parentRevision)
}

@OptIn(ExperimentalCoroutinesApi::class)
class LegacyCarLogLibraryRepository : CarLogLibraryRepository, Closeable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val choices = ConcurrentHashMap<String, CarLogLibraryRepository.ToolLogChoice>()
    private val reloads = ConcurrentHashMap<String, Int>()
    private val tick = AtomicLong(0L)
    private val _changes = MutableStateFlow(0L)
    override val changes: StateFlow<Long> = _changes.asStateFlow()

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            CurrentProject.store.flatMapLatest { ProjectAccess.logs().changes }.collect {
                _changes.value = tick.incrementAndGet()
            }
        }
    }

    private fun key(carId: String, toolKey: String) = "$carId/$toolKey"
    private fun bump() { _changes.value = tick.incrementAndGet() }

    override fun listCar(car: Car): Map<Int, List<StoredLog>> = ProjectAccess.logs().listCar(car)
    override fun list(carId: String, revision: Int): List<StoredLog> = ProjectAccess.logs().list(carId, revision)
    override fun count(carId: String, revision: Int): Int = ProjectAccess.logs().count(carId, revision)
    override fun find(carId: String, logId: String): StoredLog? = ProjectAccess.logs().find(carId, logId)

    override fun import(car: Car, revision: Int, files: List<File>): List<ImportResult> =
        ProjectAccess.logs().import(car, revision, files).also { bump() }

    override fun saveRecording(car: Car, revision: Int, session: LogSession, fileName: String): ImportResult =
        ProjectAccess.logs().saveRecording(car, revision, session, fileName).also { bump() }

    override fun onTheCar(car: Car): Revision? = ProjectAccess.onTheCar(car)
    override fun defaultRevision(car: Car): Revision? = ProjectAccess.defaultRevision(car)

    override fun getChoice(carId: String, toolKey: String): CarLogLibraryRepository.ToolLogChoice? =
        choices[key(carId, toolKey)]

    override fun setChoice(carId: String, toolKey: String, choice: CarLogLibraryRepository.ToolLogChoice) {
        choices[key(carId, toolKey)] = choice
        bump()
    }

    override fun resetChoice(carId: String, toolKey: String) {
        choices.remove(key(carId, toolKey))
        bump()
    }

    override fun reloadCount(carId: String, toolKey: String): Int = reloads[key(carId, toolKey)] ?: 0

    override fun bumpReload(carId: String, toolKey: String) {
        val k = key(carId, toolKey)
        reloads[k] = (reloads[k] ?: 0) + 1
        bump()
    }

    override fun clearChoices() {
        choices.clear()
        reloads.clear()
        bump()
    }

    override fun close() {
        scope.cancel()
    }
}
