package data.repository

import data.adapter.FileBinWriteGateway
import data.adapter.WriteCommitObservable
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
import kotlinx.coroutines.flow.map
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
    private val platformProvider: () -> EcuPlatform = { platform },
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

    private data class Revisioned<T>(
        val seq: Long,
        val entry: ScopedValue<T>?,
    )

    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private var seqCounter = 0L
    private var lastObservedBinPath: String? = null

    private val _kfmiopY = MutableStateFlow<Revisioned<Array<Double>>>(Revisioned(0L, null))
    private val _kfmirlY = MutableStateFlow<Revisioned<Array<Double>>>(Revisioned(0L, null))
    private val _kfmiopX = MutableStateFlow<Revisioned<Array<Double>>>(Revisioned(0L, null))
    private val _kfmiopCalc = MutableStateFlow<Revisioned<Map3d>>(Revisioned(0L, null))

    override val kfmiopEditedYAxis: Flow<Array<Double>?> =
        _kfmiopY.map { availableAxisOrNull(it.entry) }

    override val kfmirlEditedYAxis: Flow<Array<Double>?> =
        _kfmirlY.map { availableAxisOrNull(it.entry) }

    override val kfmiopEditedXAxis: Flow<Array<Double>?> =
        _kfmiopX.map { availableAxisOrNull(it.entry) }

    override val kfmiopCalculatedMap: Flow<SharedWorkspaceValue<Map3d>> =
        _kfmiopCalc.map { rev ->
            when (val result = classify(rev.entry)) {
                is SharedWorkspaceValue.Available -> SharedWorkspaceValue.Available(Map3d(result.value))
                is SharedWorkspaceValue.Dropped -> result
                SharedWorkspaceValue.Empty -> SharedWorkspaceValue.Empty
            }
        }

    @Volatile private var exportedKfldrl: Map3d? = null
    @Volatile private var exportedKfldimx: Map3d? = null

    private val commitListener: (FileBinWriteGateway.WriteCommitStamp) -> Unit = { commit ->
        onBinWriteCommitted(commit)
    }

    init {
        lastObservedBinPath = activeBinFile()?.path
        (binWriteGateway as? WriteCommitObservable)?.addWriteCommitListener(commitListener)
        if (calibration != null) {
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                calibration.state.collect { state ->
                    val currentBinPath = state.binFile?.takeIf { it.path.isNotEmpty() }?.absoluteFile?.path
                    synchronized(lock) {
                        val binChanged = lastObservedBinPath != null && currentBinPath != lastObservedBinPath
                        lastObservedBinPath = currentBinPath
                        if (binChanged) {
                            tombstoneAllLocked()
                        } else {
                            bumpAllLocked()
                        }
                    }
                }
            }
        }
    }

    private fun activeBinFile(): File? =
        calibration?.state?.value?.binFile?.takeIf { it.path.isNotEmpty() }?.absoluteFile

    private fun currentIdentity(): WorkspaceIdentity {
        val binPath = activeBinFile()?.path.orEmpty()
        val kfmiopName = calibration?.findMap(CalibrationMapSlot.KFMIOP)?.first?.tableName
        return WorkspaceIdentity(binPath = binPath, platform = platformProvider(), kfmiopMapName = kfmiopName)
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
        if (calibration == null) {
            return if (stored.tombstoned) {
                SharedWorkspaceValue.Dropped("the BIN or platform selection changed")
            } else {
                SharedWorkspaceValue.Available(stored.value)
            }
        }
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

    private fun nextSeqLocked(): Long {
        seqCounter += 1L
        return seqCounter
    }

    private fun tombstoneAllLocked() {
        fun <T> mark(flow: MutableStateFlow<Revisioned<T>>) {
            val cur = flow.value.entry ?: return
            flow.value = Revisioned(nextSeqLocked(), cur.copy(tombstoned = true))
        }
        mark(_kfmiopY)
        mark(_kfmirlY)
        mark(_kfmiopX)
        mark(_kfmiopCalc)
    }

    private fun bumpAllLocked() {
        fun <T> bump(flow: MutableStateFlow<Revisioned<T>>) {
            val cur = flow.value.entry ?: return
            flow.value = Revisioned(nextSeqLocked(), cur)
        }
        bump(_kfmiopY)
        bump(_kfmirlY)
        bump(_kfmiopX)
        bump(_kfmiopCalc)
    }

    /**
     * Bug #13: synchronously advances any matching workspace stamps after an MxT-committed BIN write
     * so calculated values survive MxT's own writes without racing concurrent publishers.
     */
    fun onBinWriteCommitted(commit: FileBinWriteGateway.WriteCommitStamp) {
        val writtenPath = commit.file.absoluteFile.path
        val preStamp = WorkspaceStamp(commit.preLength, commit.preModified)
        val postStamp = WorkspaceStamp(commit.postLength, commit.postModified)
        fun <T> rebase(flow: MutableStateFlow<Revisioned<T>>) {
            val stored = flow.value.entry ?: return
            if (stored.tombstoned) return
            if (stored.identity.binPath == writtenPath && stored.stamp == preStamp) {
                flow.value = Revisioned(nextSeqLocked(), stored.copy(stamp = postStamp))
            }
        }
        synchronized(lock) {
            rebase(_kfmiopY)
            rebase(_kfmirlY)
            rebase(_kfmiopX)
            rebase(_kfmiopCalc)
        }
    }

    /**
     * Bug #13: marks any waiting workspace values as tombstoned rather than empty so screens can
     * still surface why a previously calculated value was dropped.
     */
    fun clear() {
        synchronized(lock) {
            tombstoneAllLocked()
        }
    }

    /** Explicitly clears every workspace slot back to [SharedWorkspaceValue.Empty] / `null`. */
    fun reset() {
        synchronized(lock) {
            _kfmiopY.value = Revisioned(nextSeqLocked(), null)
            _kfmirlY.value = Revisioned(nextSeqLocked(), null)
            _kfmiopX.value = Revisioned(nextSeqLocked(), null)
            _kfmiopCalc.value = Revisioned(nextSeqLocked(), null)
        }
    }

    override fun setKfmiopEditedYAxis(axis: Array<Double>?) {
        synchronized(lock) {
            val entry = axis?.let { ScopedValue(currentIdentity(), currentStamp(), it.copyOf()) }
            _kfmiopY.value = Revisioned(nextSeqLocked(), entry)
        }
    }

    override fun setKfmirlEditedYAxis(axis: Array<Double>?) {
        synchronized(lock) {
            val entry = axis?.let { ScopedValue(currentIdentity(), currentStamp(), it.copyOf()) }
            _kfmirlY.value = Revisioned(nextSeqLocked(), entry)
        }
    }

    override fun setKfmiopEditedXAxis(axis: Array<Double>?) {
        synchronized(lock) {
            val entry = axis?.let { ScopedValue(currentIdentity(), currentStamp(), it.copyOf()) }
            _kfmiopX.value = Revisioned(nextSeqLocked(), entry)
        }
    }

    override fun setKfmiopCalculatedMap(map: Map3d?) {
        synchronized(lock) {
            val entry = map?.let { ScopedValue(currentIdentity(), currentStamp(), Map3d(it)) }
            _kfmiopCalc.value = Revisioned(nextSeqLocked(), entry)
        }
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

    @Volatile
    var isClosed: Boolean = false
        private set

    override fun close() {
        isClosed = true
        (binWriteGateway as? WriteCommitObservable)?.removeWriteCommitListener(commitListener)
        scope.cancel()
    }
}
