package data.repository

import data.adapter.FileBinWriteGateway
import data.parser.xdf.TableDefinition
import data.project.draft.DraftService
import domain.port.BinWriteGateway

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
