package domain.port

import data.contract.Me7LogFileContract
import data.contract.Med17LogFileContract
import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import data.profile.ConfigurationProfile
import data.profile.MapDefinitionRef
import domain.math.map.Map3d
import kotlinx.coroutines.flow.StateFlow
import java.io.File

/** Descriptor for one platform-specific map slot shown in Setup / Configuration. */
data class SetupMapSlotDescriptor(
    val slotId: String,
    val title: String,
    val isKfzwPrimary: Boolean = false,
    val recommendedPredicate: ((TableDefinition) -> Boolean)? = null
)

/** Metadata for one stored revision BIN of the open car. */
data class WorkspaceRevisionBin(
    val number: Int,
    val name: String,
    val onTheCar: Boolean,
    val file: File
)

/** Metadata for an open draft BIN of the open car. */
data class WorkspaceOpenDraft(
    val number: Int,
    val parent: Int,
    val binFile: File
)

/**
 * Immutable snapshot of open-car workspace files, parse errors, profiles, revision BINs,
 * and ME7 log column header mappings.
 */
data class ProjectWorkspaceState(
    val openCarId: String? = null,
    val openCarFamily: EcuPlatform? = null,
    val openCarVin: String? = null,
    val openCarHack5120: Boolean = false,
    val openCarProfileName: String? = null,
    val xdfFile: File = File(""),
    val binFile: File = File(""),
    val a2lFile: File = File(""),
    val kpFile: File = File(""),
    val csvFile: File = File(""),
    val xdfParseError: String? = null,
    val a2lParseError: String? = null,
    val a2lCharacteristicCount: Int = 0,
    val defaultProfiles: List<ConfigurationProfile> = emptyList(),
    val userProfiles: List<ConfigurationProfile> = emptyList(),
    val unresolvedMapRefsBySlotId: Map<String, MapDefinitionRef> = emptyMap(),
    val unresolvedKfzwSwitchRefs: List<MapDefinitionRef> = emptyList(),
    val revisions: List<WorkspaceRevisionBin> = emptyList(),
    val openDraft: WorkspaceOpenDraft? = null,
    val draftVersion: Long = 0L,
    val logHeaders: Map<Me7LogFileContract.Header, String> =
        Me7LogFileContract.Header.entries.associateWith { it.defaultHeader },
    val med17LogHeaders: Map<Med17LogFileContract.Header, String> =
        Med17LogFileContract.Header.entries.associateWith { it.defaultHeader }
) {
    val hasOpenCar: Boolean get() = openCarId != null
    val xdfLoaded: Boolean get() = xdfFile.exists() && xdfFile.isFile
    val binLoaded: Boolean get() = binFile.exists() && binFile.isFile
    val a2lLoaded: Boolean get() = a2lFile.exists() && a2lFile.isFile
    val kpLoaded: Boolean get() = kpFile.exists() && kpFile.isFile
    val csvLoaded: Boolean get() = csvFile.exists() && csvFile.isFile
    val filesLoaded: Boolean get() = binLoaded && (xdfLoaded || a2lLoaded || kpLoaded)
}

/**
 * Domain port for open-car workspace state: definition/BIN files, car metadata, configuration
 * profiles, platform setup map slots, revision/draft BIN handles, and ME7 log header overrides.
 */
interface ProjectWorkspaceRepository {
    val state: StateFlow<ProjectWorkspaceState>

    fun lastXdfDirectory(): String
    fun lastBinDirectory(): String
    fun lastKpDirectory(): String
    fun lastCsvDirectory(): String = ""

    fun selectXdfFile(file: File)
    fun selectBinFile(file: File)
    fun selectA2lFile(file: File)
    fun selectKpFile(file: File)
    fun selectCsvFile(file: File) {}
    fun clearKpFile() {}
    fun clearCsvFile() {}

    fun setVin(vin: String)
    fun setHack5120(enabled: Boolean)

    fun setupSlots(platform: EcuPlatform): List<SetupMapSlotDescriptor>
    fun selectedSetupMap(slotId: String, tables: List<Pair<TableDefinition, Map3d>>): Pair<TableDefinition, Map3d>?
    fun selectSetupMap(slotId: String, definition: TableDefinition)
    fun configuredMapCount(tables: List<Pair<TableDefinition, Map3d>>): Int

    fun resolveMapRef(ref: MapDefinitionRef, definitions: List<TableDefinition>): TableDefinition?

    /** Apply [profile] to the active car; returns a refusal message if incompatible, or `null` on success. */
    fun applyProfileToCar(profile: ConfigurationProfile): String?

    /** Apply [profile] automatically (when no maps are yet configured) and persist the project snapshot. */
    fun autoApplyProfile(profile: ConfigurationProfile)

    fun loadProfileFromFile(file: File): Result<ConfigurationProfile>
    fun addUserProfile(profile: ConfigurationProfile)
    fun exportCurrentProfile(name: String): ConfigurationProfile
    fun saveProfileToFile(profile: ConfigurationProfile, file: File): Result<Unit>

    fun setLogHeader(header: Me7LogFileContract.Header, value: String)
    fun setMed17LogHeader(header: Med17LogFileContract.Header, value: String) {}
}
