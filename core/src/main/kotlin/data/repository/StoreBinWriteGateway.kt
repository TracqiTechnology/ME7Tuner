package data.repository

import data.adapter.FileBinWriteGateway
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.project.draft.DraftService
import data.project.draft.WriteTarget
import data.writer.BinWriter
import domain.math.map.Map3d
import domain.port.BinWriteGateway
import domain.port.BinWriteOutcome
import kotlinx.coroutines.flow.StateFlow
import java.io.File

/**
 * Factory creating a store-backed [BinWriteGateway] wired to an instance-scoped [DraftService]
 * with zero references to global `Drafts` or `CurrentProject`.
 */
fun createStoreBinWriteGateway(
    draftService: DraftService,
    knownDefinitionsProvider: () -> List<TableDefinition> = { emptyList() },
): BinWriteGateway =
    FileBinWriteGateway(
        writeTargetFlow = draftService.writeTarget,
        resolveTarget = { draftService.resolveWriteTarget() },
        lockedReasonForFile = { file -> draftService.lockedReason(file) },
        knownDefinitionsProvider = knownDefinitionsProvider,
    )

/**
 * Per-`CarScope` [BinWriteGateway] pinned to [carId] so a retained ViewModel or session from a
 * previously open car refuses draft writes after a car switch instead of mutating the newly open
 * car's draft BIN.
 */
class PinnedBinWriteGateway(
    private val delegate: BinWriteGateway,
    private val controller: AppProjectController,
    private val carId: String,
) : BinWriteGateway {

    override val writeTargetFlow: StateFlow<WriteTarget> get() = delegate.writeTargetFlow
    override val commitCount: StateFlow<Long> get() = delegate.commitCount
    override val lastChecksumStatus: StateFlow<BinWriter.ChecksumWriteStatus?> get() = delegate.lastChecksumStatus

    private fun refuseIfInactiveCar(): WriteTarget.Refused? =
        if (controller.openCar.value?.id == carId) null
        else WriteTarget.Refused("Active car changed — reopen this car before writing")

    override fun resolveWriteTarget(): WriteTarget =
        refuseIfInactiveCar() ?: delegate.resolveWriteTarget()

    override fun writeToDraft(definition: TableDefinition, values: Map3d): BinWriteOutcome =
        refuseIfInactiveCar()?.let { BinWriteOutcome.Error(it.reason) }
            ?: delegate.writeToDraft(definition, values)

    override fun writeBatchToDraft(writes: List<Pair<TableDefinition, Map3d>>): BinWriteOutcome =
        refuseIfInactiveCar()?.let { BinWriteOutcome.Error(it.reason) }
            ?: delegate.writeBatchToDraft(writes)

    override fun writeBatchToFile(file: File, writes: List<Pair<TableDefinition, Map3d>>) {
        delegate.writeBatchToFile(file, writes)
    }

    override fun checkBatch(file: File, writes: List<Pair<TableDefinition, Map3d>>) {
        delegate.checkBatch(file, writes)
    }

    override fun changedCellCount(file: File, definition: TableDefinition, values: Map3d): Result<Int> =
        delegate.changedCellCount(file, definition, values)

    override fun encodableRange(axis: AxisDefinition): ClosedFloatingPointRange<Double>? =
        delegate.encodableRange(axis)

    override fun decodeRaw(axis: AxisDefinition, raw: Long): Double =
        delegate.decodeRaw(axis, raw)

    override fun storedValue(axis: AxisDefinition, value: Double): Double =
        delegate.storedValue(axis, value)
}
