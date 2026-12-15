package domain.port

import data.parser.xdf.TableDefinition
import domain.model.optimizer.MapDelta
import domain.model.optimizer.OptimizerCalculator
import java.io.File

/**
 * Domain port for exporting calibration artifacts (XDF patches and HTML diagnostic reports)
 * so presentation ViewModels remain decoupled from `data.writer.*` implementations.
 */
interface CalibrationExportGateway {
    fun writeXdfPatch(target: File, corrections: List<Pair<TableDefinition, MapDelta>>)
    fun exportOptimizerHtmlReport(outputFile: File, result: OptimizerCalculator.OptimizerResult)
}
