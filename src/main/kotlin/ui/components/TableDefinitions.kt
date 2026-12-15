package ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import data.parser.xdf.TableDefinition
import di.rememberCalibrationRepository

/**
 * The table definitions a screen offers and searches: the same list the BIN is read with, XDF first, then
 * whatever a CSV export, a KP or an A2L adds.
 */
@Composable
fun rememberTableDefinitions(): List<TableDefinition> =
    rememberCalibrationRepository().state.collectAsState().value.tableDefinitions
