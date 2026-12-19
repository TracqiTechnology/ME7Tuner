package data.adapter

import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.project.Car
import data.project.draft.WriteTarget
import data.writer.BinWriter
import domain.math.map.Map3d
import domain.port.BinWriteGateway
import domain.port.BinWriteOutcome
import ecu.registry.EcuModules
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Optional write-commit listener hook implemented by [FileBinWriteGateway] and delegating wrappers
 * (such as `PinnedBinWriteGateway`) so `CarSharedAxisWorkspace` distinguishes MxT's own draft
 * writes from external edits.
 */
interface WriteCommitObservable {
    fun addWriteCommitListener(listener: (FileBinWriteGateway.WriteCommitStamp) -> Unit)
    fun removeWriteCommitListener(listener: (FileBinWriteGateway.WriteCommitStamp) -> Unit)
    fun writeCommitListenerCount(): Int
}

/**
 * Standalone, instance-scoped [BinWriteGateway] implementation with zero dependency on global
 * `Drafts` or `CurrentProject`. Used by headless `MxTAgentEngine` / CLI sessions and as the base
 * for store-backed `CarScope` write gateways.
 */
class FileBinWriteGateway(
    override val writeTargetFlow: StateFlow<WriteTarget> = MutableStateFlow(WriteTarget.Refused("No draft open")),
    private val resolveTarget: () -> WriteTarget = { writeTargetFlow.value },
    private val lockedReasonForFile: (File) -> String? = { null },
    private val knownDefinitionsProvider: () -> List<TableDefinition> = { emptyList() },
    private val activeCar: () -> Car? = { null },
    private val onCommitted: (File) -> Unit = {},
) : BinWriteGateway, WriteCommitObservable {

    /** Pre/post file freshness stamp captured synchronously around each committed BIN write. */
    data class WriteCommitStamp(
        val file: File,
        val preLength: Long,
        val preModified: Long,
        val postLength: Long,
        val postModified: Long,
    )

    private val writeCommitListeners = CopyOnWriteArrayList<(WriteCommitStamp) -> Unit>()

    override fun addWriteCommitListener(listener: (WriteCommitStamp) -> Unit) {
        writeCommitListeners += listener
    }

    override fun removeWriteCommitListener(listener: (WriteCommitStamp) -> Unit) {
        writeCommitListeners -= listener
    }

    override fun writeCommitListenerCount(): Int = writeCommitListeners.size

    private val _commitCount = MutableStateFlow(0L)
    override val commitCount: StateFlow<Long> = _commitCount.asStateFlow()

    private val _lastChecksumStatus = MutableStateFlow<BinWriter.ChecksumWriteStatus?>(null)
    override val lastChecksumStatus: StateFlow<BinWriter.ChecksumWriteStatus?> = _lastChecksumStatus.asStateFlow()

    override fun resolveWriteTarget(): WriteTarget = resolveTarget()

    override fun writeToDraft(definition: TableDefinition, values: Map3d): BinWriteOutcome =
        when (val target = resolveWriteTarget()) {
            is WriteTarget.Refused -> BinWriteOutcome.Error(target.reason)
            is WriteTarget.ToDraft -> try {
                writeBatchToFile(target.draft.binFile, listOf(definition to values))
                BinWriteOutcome.Success
            } catch (e: Exception) {
                BinWriteOutcome.Error(e.message ?: e.javaClass.simpleName)
            }
        }

    override fun writeBatchToDraft(writes: List<Pair<TableDefinition, Map3d>>): BinWriteOutcome =
        when (val target = resolveWriteTarget()) {
            is WriteTarget.Refused -> BinWriteOutcome.Error(target.reason)
            is WriteTarget.ToDraft -> try {
                writeBatchToFile(target.draft.binFile, writes)
                BinWriteOutcome.Success
            } catch (e: Exception) {
                BinWriteOutcome.Error(e.message ?: e.javaClass.simpleName)
            }
        }

    /** Validate at the write boundary as well as in previews, including headless and retained callers. */
    private fun definitionsForWrite(writes: List<Pair<TableDefinition, Map3d>>): List<TableDefinition> {
        val definitions = knownDefinitionsProvider()
        val car = activeCar() ?: return definitions
        val strategy = car.setup.calibrationStrategy ?: return definitions
        val policy = EcuModules.forPlatform(car.family).calibrationStrategies ?: return definitions
        val refusal = policy.writeRefusal(strategy, definitions, writes.map { it.first })
        check(refusal == null) { "Refusing to write '${writes.firstOrNull()?.first?.tableName}'. $refusal" }
        return definitions
    }

    override fun writeBatchToFile(file: File, writes: List<Pair<TableDefinition, Map3d>>) {
        lockedReasonForFile(file)?.let { throw IllegalStateException(it) }
        val preLen = if (file.isFile) file.length() else 0L
        val preMod = if (file.isFile) file.lastModified() else 0L
        val checksumStatus = BinWriter.writeBatch(file, writes, knownDefinitions = definitionsForWrite(writes))
        val postLen = if (file.isFile) file.length() else 0L
        val postMod = if (file.isFile) file.lastModified() else 0L
        val stamp = WriteCommitStamp(file.absoluteFile, preLen, preMod, postLen, postMod)
        writeCommitListeners.forEach { it(stamp) }
        _lastChecksumStatus.value = checksumStatus
        _commitCount.value = _commitCount.value + 1
        onCommitted(file)
    }

    override fun checkBatch(file: File, writes: List<Pair<TableDefinition, Map3d>>) {
        BinWriter.checkBatch(file, writes, knownDefinitions = definitionsForWrite(writes))
    }

    override fun changedCellCount(file: File, definition: TableDefinition, values: Map3d): Result<Int> =
        runCatching { BinWriter.changedCellCount(file, definition, values) }

    override fun encodableRange(axis: AxisDefinition): ClosedFloatingPointRange<Double>? =
        runCatching { BinWriter.encodableRange(axis) }.getOrNull()

    override fun decodeRaw(axis: AxisDefinition, raw: Long): Double =
        BinWriter.decodeRaw(axis, raw)

    override fun storedValue(axis: AxisDefinition, value: Double): Double =
        BinWriter.storedValue(axis, value)
}
