package data.repository

import data.logs.RevisionLogStore
import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import data.profile.ConfigurationProfile
import data.profile.ProfileCatalog
import data.project.Car
import data.project.CarDefinitions
import data.project.CarSetup
import data.project.Customer
import data.project.DefinitionEntry
import data.project.Detection
import data.project.EcuDetector
import data.project.LegacyPreferencesMigration
import data.project.MapAssignment
import data.project.ProjectMigration
import data.project.ProjectStore
import data.project.Revision
import data.project.UnreadableCar
import data.project.draft.DraftCar
import data.project.draft.DraftService
import data.project.draft.ParentLogs
import data.project.draft.StoreBackedDraftProjects
import domain.math.map.Map3d
import domain.port.AppProjectRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.Closeable
import java.io.File
import java.time.LocalDate
import java.util.UUID
import java.util.prefs.Preferences

/**
 * Pure store-backed app-level project controller replacing the legacy `CurrentProject`, `PrefsBridge`,
 * `Drafts`, `ProfileManager`, and `ProjectAccess` global singletons.
 *
 * Every mutation persists synchronously to [ProjectStore] (`car.json`) with zero OS preference
 * listeners, zero `EventQueue.invokeLater` capture races, and zero cross-car state bleed.
 */
class AppProjectController(
    val store: ProjectStore,
    val profileCatalog: ProfileCatalog = ProfileCatalog(),
) : AppProjectRepository, Closeable {

    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    private val _openCustomer = MutableStateFlow<Customer?>(null)
    override val openCustomer: StateFlow<Customer?> = _openCustomer.asStateFlow()

    private val _openCar = MutableStateFlow<Car?>(null)
    override val openCar: StateFlow<Car?> = _openCar.asStateFlow()

    private val _openEcuFamily = MutableStateFlow<EcuPlatform?>(null)
    override val openEcuFamily: StateFlow<EcuPlatform?> = _openEcuFamily.asStateFlow()

    private val _migrationError = MutableStateFlow<String?>(null)
    override val migrationError: StateFlow<String?> = _migrationError.asStateFlow()

    private val _activeCarId = MutableStateFlow<String?>(null)
    private val _openBinFlow = MutableStateFlow(File(""))
    val openBinFlow: StateFlow<File> = _openBinFlow.asStateFlow()

    private val _profileVersion = MutableStateFlow(0)
    val profileVersion: StateFlow<Int> = _profileVersion.asStateFlow()

    val logStore: RevisionLogStore = RevisionLogStore(store)

    val draftProjects: StoreBackedDraftProjects = StoreBackedDraftProjects(
        store = store,
        activeCarIdFlow = _activeCarId,
        onApplyDefinition = { carId, defId ->
            if (defId != null && _openCar.value?.id == carId) {
                selectActiveDefinition(defId)
            }
        },
    )

    val draftService: DraftService = DraftService(
        initialProjects = draftProjects,
        openBinFlow = _openBinFlow,
        onPointOpenBin = { _, bin -> _openBinFlow.value = bin },
    ).also { svc ->
        svc.parentLogs = object : ParentLogs {
            override fun logsOf(car: DraftCar, revision: Int): List<File>? =
                logStore.list(car.id, revision).map { it.file }.takeIf { it.isNotEmpty() }
        }
    }

    override val customers: StateFlow<List<Customer>> get() = store.customers
    override val cars: StateFlow<List<Car>> get() = store.cars
    override val unreadableCars: StateFlow<List<UnreadableCar>> get() = store.unreadableCars
    override val defaultProfiles: StateFlow<List<ConfigurationProfile>> get() = profileCatalog.defaultProfiles
    override val userProfiles: StateFlow<List<ConfigurationProfile>> get() = profileCatalog.userProfiles

    init {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            store.cars.collect { allCars ->
                val open = _openCar.value ?: return@collect
                allCars.firstOrNull { it.id == open.id }?.let { updated ->
                    _openCar.value = updated
                    _openEcuFamily.value = updated.family
                    syncOpenBinFromCar(updated)
                }
            }
        }
    }

    /**
     * Runs one-time v1/v2 `java.util.prefs` migration (read-only via [LegacyPreferencesMigration])
     * into [store], then opens the last active car cleanly.
     */
    fun startup(legacyPrefsRoot: Preferences = Preferences.userRoot()): Unit = synchronized(lock) {
        _openCar.value = null
        _activeCarId.value = null
        _openEcuFamily.value = null
        _openCustomer.value = null
        _openBinFlow.value = File("")
        _migrationError.value = null

        val hadCars = store.cars.value.isNotEmpty()
        migrateIfNeeded(legacyPrefsRoot)?.let { _migrationError.value = it }
        if (!hadCars && store.lastCarId == null) {
            store.cars.value.singleOrNull()?.let { store.lastCarId = it.id }
        }
        val last = store.lastCarId?.let { id -> store.cars.value.firstOrNull { it.id == id } }
        if (last != null) {
            openCar(last.id)
        }
    }

    private fun migrateIfNeeded(userRoot: Preferences): String? {
        if (store.migratedFromPreferences) return null
        val snap = LegacyPreferencesMigration.readSnapshot(userRoot = userRoot)
        if (snap == null) {
            store.markMigratedFromPreferences()
            return null
        }
        var customer: Customer? = null
        var car: Car? = null
        return try {
            customer = store.addCustomer(ProjectMigration.CUSTOMER_NAME)
            val bin = snap.workingBin?.let(::File)
            val firstDef = listOfNotNull(
                snap.definitions.xdf,
                snap.definitions.kp,
                snap.definitions.a2l,
                snap.definitions.winOlsCsv,
            ).firstOrNull()?.let(::File)
            val name = (bin ?: firstDef)?.nameWithoutExtension?.ifBlank { null } ?: "My car"
            car = if (bin != null && bin.isFile) {
                store.createCar(
                    customerId = customer.id,
                    name = name,
                    family = snap.family,
                    stockBin = bin,
                    definitions = snap.definitions,
                    profileName = null,
                    partNumber = null,
                    workingBin = bin,
                    r0Name = bin.name,
                    setup = snap.setup,
                )
            } else {
                store.createCarWithoutBin(
                    customerId = customer.id,
                    name = name,
                    family = snap.family,
                    workingBin = snap.workingBin,
                    definitions = snap.definitions,
                    profileName = null,
                    partNumber = null,
                    setup = snap.setup,
                )
            }
            store.markMigratedFromPreferences()
            null
        } catch (e: Exception) {
            car?.let { store.deleteCar(it.id) }
            customer?.let { store.deleteCustomer(it.id) }
            "Could not move your files and settings into MxT's project store: ${e.message}. MxT will try again at the next start."
        }
    }

    override fun addCustomer(name: String, email: String?): Customer = store.addCustomer(name, email)

    override fun openCustomer(id: String): Unit = synchronized(lock) {
        val customer = store.customers.value.firstOrNull { it.id == id } ?: return
        val open = _openCar.value
        if (open != null && open.customerId != id) closeCar()
        _openCustomer.value = customer
        store.lastCustomerId = id
    }

    override fun closeCustomer(): Unit = synchronized(lock) {
        closeCar()
        _openCustomer.value = null
    }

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
    ): Car = store.createCar(
        customerId = customerId,
        name = name,
        family = family,
        stockBin = stockBin,
        definitions = definitions,
        profileName = profileName,
        partNumber = partNumber,
        workingBin = workingBin,
        r0Name = r0Name,
        setup = setup,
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
    ): Car = store.createCarWithoutBin(
        customerId = customerId,
        name = name,
        family = family,
        workingBin = workingBin,
        definitions = definitions,
        profileName = profileName,
        partNumber = partNumber,
        setup = setup,
    )

    override fun openCar(id: String): Unit = synchronized(lock) {
        val car = store.cars.value.firstOrNull { it.id == id } ?: throw NoSuchElementException("No car $id")
        _openCustomer.value = store.customers.value.firstOrNull { it.id == car.customerId }
        _openCar.value = car
        _activeCarId.value = car.id
        _openEcuFamily.value = car.family
        syncOpenBinFromCar(car)
        store.lastCustomerId = car.customerId
        store.lastCarId = car.id
    }

    override fun closeCar(): Unit = synchronized(lock) {
        if (_openCar.value == null) return
        _openCar.value = null
        _activeCarId.value = null
        _openEcuFamily.value = null
        _openBinFlow.value = File("")
        store.lastCarId = null
    }

    override fun openRevision(revisionNumber: Int): Unit = synchronized(lock) {
        val open = _openCar.value ?: return
        val current = store.cars.value.firstOrNull { it.id == open.id } ?: return
        require(current.revisions.any { it.number == revisionNumber }) { "No revision R$revisionNumber" }
        val revBin = store.revisionBin(current.id, revisionNumber)
        val entry = current.definitionFor(revisionNumber)
        val nextDefs = entry?.definitions ?: current.definitions
        val defsChanged = entry != null && nextDefs.normalized() != current.definitions.normalized()
        val nextSetup = if (defsChanged) {
            current.setup.copy(maps = entry!!.maps, kfzwSwitchMaps = entry.kfzwSwitchMaps)
        } else {
            current.setup
        }
        val updated = store.updateCar(current.id) { c ->
            c.copy(
                activeRevision = revisionNumber,
                workingBin = revBin.absolutePath,
                definitions = nextDefs,
                setup = nextSetup,
            )
        }
        _openCar.value = updated
        syncOpenBinFromCar(updated)
    }

    override fun markRevisionOnTheCar(revisionNumber: Int): Unit = synchronized(lock) {
        val open = _openCar.value ?: return
        store.setOnTheCar(open.id, revisionNumber)
        val hasOpenDraft = draftService.draftOf(DraftCar(open.id, store.carDir(open.id))) != null
        if (!hasOpenDraft) {
            openRevision(revisionNumber)
        }
    }

    override fun importRevision(
        carId: String,
        bin: File,
        name: String,
        flashedOn: LocalDate?,
        onTheCar: Boolean,
        parent: Int?,
        definitionId: String?,
    ): Revision = store.importRevision(
        carId = carId,
        bin = bin,
        name = name,
        flashedOn = flashedOn,
        onTheCar = onTheCar,
        parent = parent,
        definitionId = definitionId,
    )

    override fun addDefinition(carId: String, definitions: CarDefinitions): DefinitionEntry =
        store.addDefinition(carId, definitions)

    override fun selectRevisionDefinition(revisionNumber: Int, definitionId: String): Unit = synchronized(lock) {
        val open = _openCar.value ?: return
        store.setRevisionDefinition(open.id, revisionNumber, definitionId)
        val current = store.cars.value.firstOrNull { it.id == open.id } ?: return
        val isViewingDraft = draftService.draftOf(DraftCar(current.id, store.carDir(current.id)))?.let { draft ->
            val wb = current.workingBin?.takeIf { it.isNotEmpty() }
            wb != null && runCatching { File(wb).canonicalFile == draft.binFile.canonicalFile }.getOrDefault(false)
        } ?: false
        val isViewingRevision = isWorkingBinForRevision(current, revisionNumber) ||
            (!isViewingDraft && (current.activeRevision == revisionNumber ||
                (current.activeRevision == null && current.resolvedActiveRevision()?.number == revisionNumber)))
        if (isViewingRevision) {
            val entry = current.definitionFor(revisionNumber) ?: return
            applyDefinitionEntryLocked(current, entry)
        }
    }

    override fun selectActiveDefinition(definitionId: String): Unit = synchronized(lock) {
        val open = _openCar.value ?: return
        val current = store.cars.value.firstOrNull { it.id == open.id } ?: return
        val entry = current.effectiveLibrary().firstOrNull { it.id == definitionId } ?: return
        applyDefinitionEntryLocked(current, entry)
    }

    override fun switchDefinitionFile(
        xdf: File?,
        kp: File?,
        a2l: File?,
        winOlsCsv: File?,
        clearMapsOnNew: Boolean,
    ): Unit = synchronized(lock) {
        val open = _openCar.value ?: return
        val current = store.cars.value.firstOrNull { it.id == open.id } ?: return
        val candidateDefs = current.definitions.copy(
            xdf = xdf?.absolutePath ?: current.definitions.xdf,
            kp = kp?.absolutePath ?: current.definitions.kp,
            a2l = a2l?.absolutePath ?: current.definitions.a2l,
            winOlsCsv = winOlsCsv?.absolutePath ?: current.definitions.winOlsCsv,
        ).normalized()
        val existing = current.effectiveLibrary().firstOrNull { it.definitions.normalized() == candidateDefs }
        if (existing != null) {
            applyDefinitionEntryLocked(current, existing)
            return
        }
        val nextSetup = if (clearMapsOnNew) {
            current.setup.copy(maps = emptyMap(), kfzwSwitchMaps = emptyList())
        } else {
            current.setup
        }
        updateOpenCarDefinitionsLocked(current, candidateDefs, nextSetup)
    }

    override fun clearKpFile(): Unit = synchronized(lock) {
        val open = _openCar.value ?: return
        val current = store.cars.value.firstOrNull { it.id == open.id } ?: return
        val nextDefs = current.definitions.copy(kp = null).normalized()
        store.updateCar(current.id) { it.copy(definitions = nextDefs) }
    }

    override fun clearWinOlsCsvFile(): Unit = synchronized(lock) {
        val open = _openCar.value ?: return
        val current = store.cars.value.firstOrNull { it.id == open.id } ?: return
        val nextDefs = current.definitions.copy(winOlsCsv = null).normalized()
        store.updateCar(current.id) { it.copy(definitions = nextDefs) }
    }

    override fun setWorkingBin(file: File): Unit = synchronized(lock) {
        val open = _openCar.value ?: return
        val updated = store.updateCar(open.id) { it.copy(workingBin = file.absolutePath) }
        _openCar.value = updated
        syncOpenBinFromCar(updated)
    }

    override fun setVin(raw: String?): Unit = synchronized(lock) {
        val open = _openCar.value ?: return
        store.setVin(open.id, raw)
    }

    override fun setHack5120(enabled: Boolean): Unit = synchronized(lock) {
        val open = _openCar.value ?: return
        store.setHack5120(open.id, enabled)
    }

    override fun setProfileName(name: String?): Unit = synchronized(lock) {
        val open = _openCar.value ?: return
        store.updateCar(open.id) { it.copy(profileName = name) }
    }

    override fun applyProfile(
        profile: ConfigurationProfile,
        tableDefinitions: List<TableDefinition>,
    ): String? = synchronized(lock) {
        val open = _openCar.value ?: return null
        val profileFamily = EcuPlatform.entries.firstOrNull { it.name == profile.ecuPlatform }
        if (profileFamily != null && profileFamily != open.family) {
            return "This profile is for ${profileFamily.shortName}; this car is ${open.family.shortName}"
        }
        applyProfileToCarLocked(open.id, profile, tableDefinitions, recordProfileName = true)
        null
    }

    fun autoApplyProfile(profile: ConfigurationProfile, tableDefinitions: List<TableDefinition>): Unit = synchronized(lock) {
        val open = _openCar.value ?: return
        applyProfileToCarLocked(open.id, profile, tableDefinitions, recordProfileName = false)
    }

    /** Atomically updates the open car's [CarSetup] (and matching definition library entry) in [ProjectStore]. */
    fun updateOpenCarSetup(transform: (CarSetup) -> CarSetup): Car? = synchronized(lock) {
        val open = _openCar.value ?: return null
        updateCarSetup(open.id, transform)
    }

    fun updateCarSetup(carId: String, transform: (CarSetup) -> CarSetup): Car = synchronized(lock) {
        store.updateCar(carId) { current ->
            val nextSetup = transform(current.setup)
            val normDefs = current.definitions.normalized()
            val updatedLib = if (normDefs.hasDefinitionSource && current.definitionLibrary.isNotEmpty()) {
                current.definitionLibrary.map { entry ->
                    if (entry.definitions.normalized() == normDefs) {
                        entry.copy(maps = nextSetup.maps, kfzwSwitchMaps = nextSetup.kfzwSwitchMaps)
                    } else entry
                }
            } else current.definitionLibrary
            current.copy(setup = nextSetup, definitionLibrary = updatedLib)
        }
    }

    override fun addUserProfile(profile: ConfigurationProfile) {
        profileCatalog.addUserProfile(profile)
    }

    override fun loadProfileFromFile(file: File): Result<ConfigurationProfile> =
        runCatching { ProfileCatalog.loadFromFile(file) }

    override fun saveProfileToFile(profile: ConfigurationProfile, file: File): Result<Unit> =
        runCatching { ProfileCatalog.saveToFile(profile, file) }

    override fun exportOpenCarProfile(
        name: String,
        tables: List<Pair<TableDefinition, Map3d>>,
    ): ConfigurationProfile {
        val open = _openCar.value
            ?: return ConfigurationProfile(name = name)
        return ProfileCatalog.exportCarProfile(open, name, tables)
    }

    override fun detectEcuForBin(bin: File): Detection =
        EcuDetector.detect(bin, profileCatalog.allProfiles)

    override fun revisionBin(carId: String, revisionNumber: Int): File =
        store.revisionBin(carId, revisionNumber)

    override fun carDir(carId: String): File = store.carDir(carId)

    override fun resetActiveWorkspace(): Unit = synchronized(lock) {
        val open = _openCar.value ?: return
        val updated = store.updateCar(open.id) { c ->
            c.copy(
                workingBin = null,
                definitions = CarDefinitions(),
                setup = c.setup.copy(maps = emptyMap(), kfzwSwitchMaps = emptyList()),
            )
        }
        _openCar.value = updated
        syncOpenBinFromCar(updated)
    }

    private fun applyProfileToCarLocked(
        carId: String,
        profile: ConfigurationProfile,
        tableDefinitions: List<TableDefinition>,
        recordProfileName: Boolean,
    ) {
        store.updateCar(carId) { current ->
            val resolvedMaps = ProfileCatalog.resolveProfileMaps(
                profile = profile,
                tableDefs = tableDefinitions,
                existingMaps = current.setup.maps,
                existingKfzwSwitch = current.setup.kfzwSwitchMaps,
            )
            val normalizedSettings = ProfileCatalog.normalizeSettingsFromProfile(profile, current.setup.settings)
            val nextSetup = current.setup.copy(
                maps = resolvedMaps.resolvedMaps,
                kfzwSwitchMaps = resolvedMaps.resolvedKfzwSwitch,
                settings = normalizedSettings,
            )
            val normDefs = current.definitions.normalized()
            val updatedLib = current.definitionLibrary.map { entry ->
                if (entry.definitions.normalized() == normDefs) {
                    entry.copy(maps = nextSetup.maps, kfzwSwitchMaps = nextSetup.kfzwSwitchMaps)
                } else entry
            }
            current.copy(
                profileName = if (recordProfileName) profile.name else current.profileName,
                setup = nextSetup,
                definitionLibrary = updatedLib,
            )
        }
        _profileVersion.value = _profileVersion.value + 1
    }

    private fun applyDefinitionEntryLocked(current: Car, entry: DefinitionEntry) {
        val nextDefs = entry.definitions
        if (nextDefs.normalized() == current.definitions.normalized()) return
        val updated = store.updateCar(current.id) { c ->
            c.copy(
                definitions = nextDefs,
                setup = c.setup.copy(maps = entry.maps, kfzwSwitchMaps = entry.kfzwSwitchMaps),
            )
        }
        _openCar.value = updated
    }

    private fun updateOpenCarDefinitionsLocked(current: Car, normDefs: CarDefinitions, nextSetup: CarSetup) {
        val base = current.definitionLibrary.ifEmpty {
            if (current.definitions.hasDefinitionSource) {
                listOf(
                    DefinitionEntry(
                        id = UUID.randomUUID().toString(),
                        name = current.definitions.primaryFileName ?: "Default",
                        definitions = current.definitions.normalized(),
                        maps = current.setup.maps,
                        kfzwSwitchMaps = current.setup.kfzwSwitchMaps,
                    )
                )
            } else emptyList()
        }
        val nextEntry = DefinitionEntry(
            id = UUID.randomUUID().toString(),
            name = normDefs.primaryFileName ?: "Definition",
            definitions = normDefs,
            maps = nextSetup.maps,
            kfzwSwitchMaps = nextSetup.kfzwSwitchMaps,
        )
        val updatedLib = if (normDefs.hasDefinitionSource) base + nextEntry else base
        val wb = current.workingBin?.takeIf { it.isNotEmpty() }
        val viewedRev = if (wb != null) {
            current.revisions.firstOrNull { r ->
                runCatching { File(wb).canonicalFile == store.revisionBin(current.id, r.number).canonicalFile }.getOrDefault(false)
            }?.number
        } else null
        val updatedRevs = if (normDefs.hasDefinitionSource && viewedRev != null) {
            current.revisions.map { r -> if (r.number == viewedRev) r.copy(definitionId = nextEntry.id) else r }
        } else current.revisions

        val updated = store.updateCar(current.id) { c ->
            c.copy(
                definitions = normDefs,
                setup = nextSetup,
                definitionLibrary = updatedLib,
                revisions = updatedRevs,
            )
        }
        _openCar.value = updated
    }

    private fun isWorkingBinForRevision(car: Car, revisionNumber: Int): Boolean {
        val wb = car.workingBin?.takeIf { it.isNotEmpty() } ?: return false
        val revBin = store.revisionBin(car.id, revisionNumber)
        return runCatching { File(wb).canonicalFile == revBin.canonicalFile }.getOrDefault(false)
    }

    private fun syncOpenBinFromCar(car: Car) {
        val f = car.workingBin?.takeIf { it.isNotEmpty() }?.let(::File) ?: File("")
        if (_openBinFlow.value.path != f.path) _openBinFlow.value = f
    }

    override fun close() {
        scope.cancel()
        runCatching { draftService.close() }
        runCatching { draftProjects.close() }
    }
}
