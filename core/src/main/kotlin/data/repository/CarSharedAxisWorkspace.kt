package data.repository

import data.adapter.FileBinWriteGateway
import data.model.EcuPlatform
import domain.math.map.Map3d
import domain.port.BinWriteGateway
import domain.port.CalibrationMapSlot
import domain.port.CalibrationRepository
import domain.port.SharedAxisWorkspace
import domain.port.SharedWorkspaceValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.Closeable
import java.io.File

/**
 * Pure car-scoped in-memory [SharedAxisWorkspace].
 *
 * Scoped to one `CarScope`: automatically torn down when the car closes or switches, eliminating
 * both `SharedAxisPreferences` and `LdrpidOptimizerBridge` global singletons.
 *
 * Preserves Bug #13 identity + freshness-stamp semantics: a stored KFMIOP calculated map or edited
 * axis is tagged with `(binPath, platform, kfmiopMapName)` and `(binLength, binModified)`. MxT's
 * own committed draft writes advance the stamp synchronously so the calculate -> write -> KFMIRL
 * workflow survives, while switching BINs, switching KFMIOP definitions, or external file edits
 * drop stale values with a user-visible [SharedWorkspaceValue.Dropped] reason.
 */
class CarSharedAxisWorkspace(
    private val calibration: CalibrationRepository? = null,
    private val binWriteGateway: BinWriteGateway? = null,
    private val platform: EcuPlatform = EcuPlatform.ME7,
) : SharedAxisWorkspace, Closeable {

    private data class WorkspaceIdentity(
        val binPath: String,
        val platform: EcuPlatform,
        val kfmiopMapName: String?,
    )

    private data class WorkspaceStamp(
        val binLength: Long,
        val binModified: Long,
    )

    private data class ScopedValue<T>(
        val identity: WorkspaceIdentity,
        val stamp: WorkspaceStamp,
        val value: T,
        val tombstoned: Boolean = false,
    )

    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

    private var kfmiopY: ScopedValue<Array<Double>>? = null
    private var kfmirlY: ScopedValue<Array<Double>>? = null
    private var kfmiopX: ScopedValue<Array<Double>>? = null
    private var kfmiopCalc: ScopedValue<Map3d>? = null

    private val _kfmiopEditedYAxis = MutableStateFlow<Array<Double>?>(null)
    override val kfmiopEditedYAxis: Flow<Array<Double>?> = _kfmiopEditedYAxis.asStateFlow()

    private val _kfmirlEditedYAxis = MutableStateFlow<Array<Double>?>(null)
    override val kfmirlEditedYAxis: Flow<Array<Double>?> = _kfmirlEditedYAxis.asStateFlow()

    private val _kfmiopEditedXAxis = MutableStateFlow<Array<Double>?>(null)
    override val kfmiopEditedXAxis: Flow<Array<Double>?> = _kfmiopEditedXAxis.asStateFlow()

    private val _kfmiopCalculatedMap = MutableStateFlow<SharedWorkspaceValue<Map3d>>(SharedWorkspaceValue.Empty)
    override val kfmiopCalculatedMap: Flow<SharedWorkspaceValue<Map3d>> = _kfmiopCalculatedMap.asStateFlow()

    @Volatile private var exportedKfldrl: Map3d? = null
    @Volatile private var exportedKfldimx: Map3d? = null

    private val commitListener: (FileBinWriteGateway.WriteCommitStamp) -> Unit = { commit ->
        onBinWriteCommitted(
            file = commit.file,
            preStamp = WorkspaceStamp(commit.preLength, commit.preModified),
            postStamp = WorkspaceStamp(commit.postLength, commit.postModified),
        )
    }

    init {
        (binWriteGateway as? FileBinWriteGateway)?.addWriteCommitListener(commitListener)
        if (calibration != null) {
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                calibration.state.collect {
                    republishAll()
                }
            }
        }
    }

    private fun activeBinFile(): File? =
        calibration?.state?.value?.binFile?.takeIf { it.path.isNotEmpty() }?.absoluteFile

    private fun currentIdentity(): WorkspaceIdentity {
        val binPath = activeBinFile()?.path.orEmpty()
        val kfmiopName = calibration?.findMap(CalibrationMapSlot.KFMIOP)?.first?.tableName
        return WorkspaceIdentity(binPath = binPath, platform = platform, kfmiopMapName = kfmiopName)
    }

    private fun currentStamp(): WorkspaceStamp {
        val bin = activeBinFile()
        return WorkspaceStamp(
            binLength = if (bin != null && bin.isFile) bin.length() else 0L,
            binModified = if (bin != null && bin.isFile) bin.lastModified() else 0L,
        )
    }

    private fun <T : Any> classify(stored: ScopedValue<T>?): SharedWorkspaceValue<T> {
        if (stored == null) return SharedWorkspaceValue.Empty
        if (calibration == null) return SharedWorkspaceValue.Available(stored.value)
        val identity = currentIdentity()
        return when {
            stored.identity.binPath != identity.binPath ->
                SharedWorkspaceValue.Dropped("a different BIN file is loaded")
            stored.identity.platform != identity.platform ->
                SharedWorkspaceValue.Dropped("a different ECU platform is selected")
            stored.identity.kfmiopMapName != identity.kfmiopMapName ->
                SharedWorkspaceValue.Dropped("a different KFMIOP map is selected")
            stored.tombstoned ->
                SharedWorkspaceValue.Dropped("the BIN or platform selection changed")
            stored.stamp != currentStamp() ->
                SharedWorkspaceValue.Dropped("the BIN was modified outside MxT")
            else -> SharedWorkspaceValue.Available(stored.value)
        }
    }

    private fun availableAxisOrNull(stored: ScopedValue<Array<Double>>?): Array<Double>? =
        (classify(stored) as? SharedWorkspaceValue.Available)?.value?.copyOf()

    private fun republishAll() {
        val (yKfmiop, yKfmirl, xKfmiop, calc) = synchronized(lock) {
            Quad(
                availableAxisOrNull(kfmiopY),
                availableAxisOrNull(kfmirlY),
                availableAxisOrNull(kfmiopX),
                classify(kfmiopCalc),
            )
        }
        _kfmiopEditedYAxis.value = yKfmiop
        _kfmirlEditedYAxis.value = yKfmirl
        _kfmiopEditedXAxis.value = xKfmiop
        _kfmiopCalculatedMap.value = calc
    }

    private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

    private fun onBinWriteCommitted(file: File, preStamp: WorkspaceStamp, postStamp: WorkspaceStamp) {
        val writtenPath = file.absoluteFile.path
        fun <T> rebase(stored: ScopedValue<T>?): ScopedValue<T>? {
            if (stored == null || stored.tombstoned) return stored
            return if (stored.identity.binPath == writtenPath && stored.stamp == preStamp) {
                stored.copy(stamp = postStamp)
            } else stored
        }
        synchronized(lock) {
            kfmiopY = rebase(kfmiopY)
            kfmirlY = rebase(kfmirlY)
            kfmiopX = rebase(kfmiopX)
            kfmiopCalc = rebase(kfmiopCalc)
        }
        republishAll()
    }

    override fun setKfmiopEditedYAxis(axis: Array<Double>?) {
        synchronized(lock) {
            kfmiopY = axis?.let { ScopedValue(currentIdentity(), currentStamp(), it.copyOf()) }
        }
        republishAll()
    }

    override fun setKfmirlEditedYAxis(axis: Array<Double>?) {
        synchronized(lock) {
            kfmirlY = axis?.let { ScopedValue(currentIdentity(), currentStamp(), it.copyOf()) }
        }
        republishAll()
    }

    override fun setKfmiopEditedXAxis(axis: Array<Double>?) {
        synchronized(lock) {
            kfmiopX = axis?.let { ScopedValue(currentIdentity(), currentStamp(), it.copyOf()) }
        }
        republishAll()
    }

    override fun setKfmiopCalculatedMap(map: Map3d?) {
        synchronized(lock) {
            kfmiopCalc = map?.let { ScopedValue(currentIdentity(), currentStamp(), Map3d(it)) }
        }
        republishAll()
    }

    override fun exportLdrpidKfldrl(map: Map3d) {
        exportedKfldrl = Map3d(map)
    }

    override fun exportLdrpidKfldimx(map: Map3d) {
        exportedKfldimx = Map3d(map)
    }

    override fun importLdrpidKfldrl(): Map3d? {
        val v = exportedKfldrl
        exportedKfldrl = null
        return v
    }

    override fun peekLdrpidKfldrl(): Map3d? = exportedKfldrl

    override fun importLdrpidKfldimx(): Map3d? {
        val v = exportedKfldimx
        exportedKfldimx = null
        return v
    }

    override fun peekLdrpidKfldimx(): Map3d? = exportedKfldimx

    override fun clearLdrpidTransfer() {
        exportedKfldrl = null
        exportedKfldimx = null
    }

    override fun close() {
        (binWriteGateway as? FileBinWriteGateway)?.removeWriteCommitListener(commitListener)
        scope.cancel()
    }
}
