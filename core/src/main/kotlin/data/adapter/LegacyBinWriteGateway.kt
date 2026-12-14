package data.adapter

import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.project.draft.Drafts
import data.project.draft.WriteTarget
import data.writer.BinWriter
import domain.math.map.Map3d
import domain.port.BinWriteGateway
import domain.port.BinWriteOutcome
import kotlinx.coroutines.flow.StateFlow
import java.io.File

/**
 * Production [BinWriteGateway] adapter delegating draft resolution and binary persistence to
 * [Drafts] and [BinWriter] while mapping exceptions to [BinWriteOutcome].
 */
class LegacyBinWriteGateway : BinWriteGateway {

    override val commitCount: StateFlow<Long> = BinWriter.commitCount

    override val writeTargetFlow: StateFlow<WriteTarget> = Drafts.writeTarget

    override val lastChecksumStatus: StateFlow<BinWriter.ChecksumWriteStatus?> = BinWriter.lastChecksumStatus

    override fun resolveWriteTarget(): WriteTarget = Drafts.resolveWriteTarget()

    override fun writeToDraft(definition: TableDefinition, values: Map3d): BinWriteOutcome =
        when (val target = Drafts.resolveWriteTarget()) {
            is WriteTarget.Refused -> BinWriteOutcome.Error(target.reason)
            is WriteTarget.ToDraft -> try {
                BinWriter.write(target.draft.binFile, definition, values)
                BinWriteOutcome.Success
            } catch (e: Exception) {
                e.printStackTrace()
                BinWriteOutcome.Error(e.message ?: e.javaClass.simpleName)
            }
        }

    override fun writeBatchToDraft(writes: List<Pair<TableDefinition, Map3d>>): BinWriteOutcome =
        when (val target = Drafts.resolveWriteTarget()) {
            is WriteTarget.Refused -> BinWriteOutcome.Error(target.reason)
            is WriteTarget.ToDraft -> try {
                BinWriter.writeBatch(target.draft.binFile, writes)
                BinWriteOutcome.Success
            } catch (e: Exception) {
                e.printStackTrace()
                BinWriteOutcome.Error(e.message ?: e.javaClass.simpleName)
            }
        }

    override fun writeBatchToFile(file: File, writes: List<Pair<TableDefinition, Map3d>>) {
        BinWriter.writeBatch(file, writes)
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
