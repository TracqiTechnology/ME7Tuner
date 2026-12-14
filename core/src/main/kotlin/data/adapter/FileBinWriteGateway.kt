package data.adapter

import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.project.draft.WriteTarget
import data.writer.BinWriter
import domain.math.map.Map3d
import domain.port.BinWriteGateway
import domain.port.BinWriteOutcome
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File

/**
 * Standalone, instance-scoped [BinWriteGateway] implementation with zero dependency on global
 * `Drafts` or `CurrentProject`. Used by headless `MxTAgentEngine` / CLI sessions and as the base
 * for store-backed `CarScope` write gateways.
 */
class FileBinWriteGateway(
    override val writeTargetFlow: StateFlow<WriteTarget> = MutableStateFlow(WriteTarget.Refused("No draft open")),
    private val resolveTarget: () -> WriteTarget = { writeTargetFlow.value },
    private val lockedReasonForFile: (File) -> String? = { null },
    private val onCommitted: (File) -> Unit = {},
) : BinWriteGateway {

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

    override fun writeBatchToFile(file: File, writes: List<Pair<TableDefinition, Map3d>>) {
        lockedReasonForFile(file)?.let { throw IllegalStateException(it) }
        BinWriter.writeBatch(file, writes)
        _lastChecksumStatus.value = BinWriter.lastChecksumStatus.value
        _commitCount.value = _commitCount.value + 1
        onCommitted(file)
    }

    override fun checkBatch(file: File, writes: List<Pair<TableDefinition, Map3d>>) {
        BinWriter.checkBatch(file, writes)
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
