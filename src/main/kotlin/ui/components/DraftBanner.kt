package ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import data.preferences.a2l.A2lFilePreferences
import data.preferences.bin.BinFilePreferences
import data.preferences.kp.KpFilePreferences
import data.preferences.xdf.XdfFilePreferences
import data.project.Car
import data.project.CurrentProject
import data.project.DefinitionEntry
import data.project.draft.Draft
import data.project.draft.DraftCar
import data.project.draft.DraftRefused
import data.project.draft.DraftState
import data.project.draft.Drafts
import ui.screens.draft.FinishDraftDialog
import ui.screens.projects.PickDefinitionDialog
import ui.screens.projects.definitionsFromFile
import ui.theme.TqTheme
import java.io.File

/**
 * The compact single-row bar at the top of Calibration, Optimizer and Revisions.
 *
 * Always shows which binary/revision and definition file are active, so the tuner never has to guess
 * what they are viewing or editing.
 *
 * - draft open: `R<n> DRAFT · From R<p>` (+ parent log count when available), the active definition
 *   (clickable to switch from the car's definition library), `View R<p>`, and `Finish R<n>`;
 * - otherwise a slim bar showing the active binary + definition, why nothing can be written, and
 *   `Continue R<n>` or `Create draft from R<active>`, plus `Mark R<latest> flashed`.
 *
 * Nothing shows while no car is open.
 */
@Composable
fun DraftBanner(onViewRevision: ((Int) -> Unit)? = null, modifier: Modifier = Modifier) {
    val car by Drafts.car.collectAsState()
    val version by Drafts.version.collectAsState()
    val bin by BinFilePreferences.file.collectAsState()
    val xdf by XdfFilePreferences.file.collectAsState()
    val kp by KpFilePreferences.file.collectAsState()
    val a2l by A2lFilePreferences.file.collectAsState()
    val openCar by CurrentProject.car.collectAsState()
    val store by CurrentProject.store.collectAsState()
    val chooser = LocalFileChooser.current
    val currentCar = car ?: return
    val projectCar = openCar?.takeIf { it.id == currentCar.id }

    var showDefPicker by remember { mutableStateOf(false) }

    // Recomputed when the folder, the car's revisions or the open BIN change.
    val state = remember(currentCar, version, bin) { Drafts.stateOf(currentCar) }
    val open = (state as? DraftState.Open)?.draft
    val isOpenFile = open != null && sameBin(bin, open)

    val activeDefName = remember(projectCar, xdf, kp, a2l) {
        activeDefinitionLabel(projectCar, xdf, kp, a2l)
    }
    val viewedRevNumber = remember(projectCar, bin, version) {
        if (projectCar == null) null
        else projectCar.revisions.firstOrNull { r ->
            bin.path.isNotEmpty() && runCatching {
                bin.canonicalFile == store.revisionBin(projectCar.id, r.number).canonicalFile
            }.getOrDefault(false)
        }?.number
    }
    val activeBinLabel = remember(projectCar, viewedRevNumber, bin) {
        val rev = viewedRevNumber?.let { n -> projectCar?.revisions?.firstOrNull { it.number == n } }
        when {
            rev != null -> "R${rev.number} · ${rev.name}"
            bin.path.isNotEmpty() -> bin.name
            else -> null
        }
    }

    val onPickDef: (() -> Unit)? = if (projectCar != null) ({ showDefPicker = true }) else null

    if (open != null && isOpenFile) {
        OpenDraftBar(
            car = currentCar,
            draft = open,
            definitionLabel = activeDefName,
            onPickDefinition = onPickDef,
            onViewRevision = onViewRevision,
            modifier = modifier,
        )
    } else {
        val target = Drafts.resolveWriteTarget()
        NoDraftBar(
            car = currentCar,
            state = state,
            reason = (target as? data.project.draft.WriteTarget.Refused)?.reason,
            binaryLabel = activeBinLabel,
            definitionLabel = activeDefName,
            onPickDefinition = onPickDef,
            modifier = modifier,
            version = version,
        )
    }

    if (showDefPicker && projectCar != null) {
        val library = projectCar.effectiveLibrary()
        val activeNorm = projectCar.definitions.normalized()
        val selectedId = library.firstOrNull { it.definitions.normalized() == activeNorm }?.id
        PickDefinitionDialog(
            title = if (open != null && isOpenFile) "Definition for draft R${open.number}"
                else viewedRevNumber?.let { "Definition for R$it" } ?: "Active definition",
            library = library,
            selectedId = selectedId,
            onAddDefinition = {
                val picked = chooser.open(
                    "Add definition file",
                    { n -> n.endsWith(".xdf", true) || n.endsWith(".kp", true) || n.endsWith(".a2l", true) }
                ) ?: return@PickDefinitionDialog null
                runCatching { store.addDefinition(projectCar.id, definitionsFromFile(picked)) }.getOrNull()
            },
            onSelect = { entry: DefinitionEntry ->
                if (open != null && isOpenFile) {
                    CurrentProject.selectActiveDefinition(entry.id)
                } else if (viewedRevNumber != null) {
                    CurrentProject.selectRevisionDefinition(viewedRevNumber, entry.id)
                } else {
                    CurrentProject.selectActiveDefinition(entry.id)
                }
                showDefPicker = false
            },
            onDismiss = { showDefPicker = false },
        )
    }
}

private fun activeDefinitionLabel(car: Car?, xdf: File, kp: File, a2l: File): String? {
    val live = listOf(xdf, kp, a2l).firstOrNull { it.path.isNotEmpty() }?.name
    if (live != null) return live
    return car?.definitions?.primaryFileName
}

private fun sameBin(a: File, draft: Draft): Boolean =
    runCatching { a.canonicalFile == draft.binFile.canonicalFile }.getOrDefault(false)

@Composable
private fun OpenDraftBar(
    car: DraftCar,
    draft: Draft,
    definitionLabel: String?,
    onPickDefinition: (() -> Unit)?,
    onViewRevision: ((Int) -> Unit)?,
    modifier: Modifier,
) {
    var showFinish by remember { mutableStateOf(false) }
    val parentLogs = remember(car, draft.parent) { Drafts.parentLogs.logsOf(car, draft.parent) }
    val summary = buildString {
        append("R${draft.number} DRAFT · From R${draft.parent}")
        if (parentLogs != null) {
            append(" · R${draft.parent}'s ${parentLogs.size} ${if (parentLogs.size == 1) "log" else "logs"} loaded")
        }
    }
    DraftBannerPlate(modifier = modifier.testTag("draft-banner")) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    summary,
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag("draft-banner-summary")
                )
                if (definitionLabel != null) {
                    Text("·", style = MaterialTheme.typography.labelSmall, color = TqTheme.colors.text3)
                    Text(
                        text = definitionLabel,
                        style = TqTheme.typography.monoNumbers,
                        color = when {
                            onPickDefinition == null -> TqTheme.colors.text2
                            TqTheme.colors.isDark -> TqTheme.colors.amber
                            else -> MaterialTheme.colorScheme.onTertiaryContainer
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .weight(1f, fill = false)
                            .then(if (onPickDefinition != null) Modifier.clickable(onClick = onPickDefinition) else Modifier)
                            .testTag("draft-context-def"),
                    )
                }
            }
            if (onViewRevision != null) {
                TextButton(
                    onClick = { onViewRevision(draft.parent) },
                    modifier = Modifier.height(BAR_ACTION_HEIGHT).testTag("draft-view-parent"),
                    contentPadding = BAR_ACTION_PADDING
                ) {
                    Text("View R${draft.parent}")
                }
            }
            DraftPrimaryAction("Finish R${draft.number}", "draft-finish") { showFinish = true }
        }
    }
    if (showFinish) FinishDraftDialog(car, onFinished = { showFinish = false }, onDismiss = { showFinish = false })
}

@Composable
private fun NoDraftBar(
    car: DraftCar,
    state: DraftState,
    reason: String?,
    binaryLabel: String?,
    definitionLabel: String?,
    onPickDefinition: (() -> Unit)?,
    modifier: Modifier,
    version: Long,
) {
    var failure by remember { mutableStateOf<String?>(null) }
    val base = remember(car, version) { Drafts.baseRevision(car) }
    val markable = remember(car, version) { Drafts.markableRevision(car) }
    DraftBarPlate(modifier = modifier.testTag("draft-bar")) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (binaryLabel != null) {
                    Text(
                        text = binaryLabel,
                        style = TqTheme.typography.monoNumbers.copy(fontWeight = FontWeight.SemiBold),
                        color = TqTheme.colors.text,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.widthIn(max = 200.dp).testTag("draft-context-bin"),
                    )
                }
                if (definitionLabel != null) {
                    if (binaryLabel != null) {
                        Text("·", style = MaterialTheme.typography.bodySmall, color = TqTheme.colors.text3)
                    }
                    Text(
                        text = definitionLabel,
                        style = TqTheme.typography.monoNumbers,
                        color = when {
                            onPickDefinition == null -> TqTheme.colors.text2
                            TqTheme.colors.isDark -> TqTheme.colors.amber
                            else -> MaterialTheme.colorScheme.primary
                        },
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .widthIn(max = 220.dp)
                            .then(if (onPickDefinition != null) Modifier.clickable(onClick = onPickDefinition) else Modifier)
                            .testTag("draft-context-def"),
                    )
                }
                if (binaryLabel != null || definitionLabel != null) {
                    Text("·", style = MaterialTheme.typography.bodySmall, color = TqTheme.colors.text3)
                }
                Text(
                    failure ?: reason ?: "",
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false).testTag("draft-bar-reason")
                )
            }
            if (markable != null) {
                DraftSecondaryAction("Mark R${markable.number} flashed", "draft-mark-flashed") {
                    failure = try { Drafts.markFlashed(car, markable.number); null } catch (e: DraftRefused) { e.reason }
                }
            }
            when (state) {
                is DraftState.Open ->
                    DraftPrimaryAction("Continue R${state.draft.number}", "draft-continue") { failure = null; Drafts.open(car) }
                DraftState.None, is DraftState.Lost -> if (base != null) {
                    DraftPrimaryAction("Create draft from R${base.number}", "draft-create") {
                        failure = try { Drafts.create(car, base.number); null } catch (e: DraftRefused) { e.reason }
                    }
                }
                is DraftState.Unreadable -> Unit
            }
        }
    }
}
