package domain.port

import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import data.profile.ConfigurationProfile
import data.project.Car
import data.project.CarDefinitions
import data.project.CarSetup
import data.project.Customer
import data.project.DefinitionEntry
import data.project.Detection
import data.project.Revision
import data.project.UnreadableCar
import ecu.api.CalibrationStrategy
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.time.LocalDate

/**
 * App-scoped domain port managing customers, cars, revisions, definition libraries, and the
 * currently open customer/car selection.
 *
 * Replaces all direct `CurrentProject` and `ProjectStore` UI calls with constructor/Koin DI.
 */
interface AppProjectRepository {
    val customers: StateFlow<List<Customer>>
    val cars: StateFlow<List<Car>>
    val unreadableCars: StateFlow<List<UnreadableCar>>

    val openCustomer: StateFlow<Customer?>
    val openCar: StateFlow<Car?>
    val openEcuFamily: StateFlow<EcuPlatform?>
    val migrationError: StateFlow<String?>

    val defaultProfiles: StateFlow<List<ConfigurationProfile>>
    val userProfiles: StateFlow<List<ConfigurationProfile>>

    fun addCustomer(name: String, email: String? = null): Customer
    fun openCustomer(id: String)
    fun closeCustomer()

    fun createCar(
        customerId: String,
        name: String,
        family: EcuPlatform,
        stockBin: File,
        definitions: CarDefinitions,
        profileName: String?,
        partNumber: String?,
        workingBin: File = stockBin,
        r0Name: String = "Stock",
        setup: CarSetup = CarSetup(),
    ): Car

    fun createCarWithoutBin(
        customerId: String,
        name: String,
        family: EcuPlatform,
        workingBin: String?,
        definitions: CarDefinitions,
        profileName: String?,
        partNumber: String?,
        setup: CarSetup = CarSetup(),
    ): Car

    fun openCar(id: String)
    fun closeCar()

    fun openRevision(revisionNumber: Int)
    fun markRevisionOnTheCar(revisionNumber: Int)

    fun importRevision(
        carId: String,
        bin: File,
        name: String,
        flashedOn: LocalDate?,
        onTheCar: Boolean,
        parent: Int? = null,
        definitionId: String? = null,
    ): Revision

    fun addDefinition(carId: String, definitions: CarDefinitions): DefinitionEntry
    fun selectRevisionDefinition(revisionNumber: Int, definitionId: String)
    fun selectActiveDefinition(definitionId: String)

    fun switchDefinitionFile(
        xdf: File? = null,
        kp: File? = null,
        a2l: File? = null,
        winOlsCsv: File? = null,
        clearMapsOnNew: Boolean = true,
    )

    fun clearKpFile()
    fun clearWinOlsCsvFile()
    fun setWorkingBin(file: File)

    fun setVin(raw: String?)
    fun setHack5120(enabled: Boolean)
    fun setProfileName(name: String?)

    /** Apply [profile] to the open car; returns a refusal message on family mismatch, else `null`. */
    fun applyProfile(profile: ConfigurationProfile, tableDefinitions: List<TableDefinition> = emptyList()): String?
    fun addUserProfile(profile: ConfigurationProfile)
    fun loadProfileFromFile(file: File): Result<ConfigurationProfile>
    fun saveProfileToFile(profile: ConfigurationProfile, file: File): Result<Unit>
    fun exportOpenCarProfile(name: String, tables: List<Pair<TableDefinition, domain.math.map.Map3d>> = emptyList()): ConfigurationProfile

    fun detectEcuForBin(bin: File): Detection
    fun setCalibrationStrategy(carId: String, strategy: CalibrationStrategy)

    fun revisionBin(carId: String, revisionNumber: Int): File
    fun carDir(carId: String): File

    /** Resets the open car's definition/BIN file paths and map assignments (Preferences -> Reset). */
    fun resetActiveWorkspace()

    /** Flush any pending state before process exit (no-op on synchronous store-backed controller). */
    fun flushOnExit() {}
}
