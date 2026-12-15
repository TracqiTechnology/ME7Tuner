package domain.session

import data.project.CarContext
import domain.port.BinWriteGateway
import domain.port.CalibrationExportGateway
import domain.port.CalibrationRepository
import domain.port.CarSettingsRepository
import domain.port.DispatcherProvider
import domain.port.LogPlotterRepository
import domain.port.LogSessionRepository
import domain.port.LoggerGateway
import domain.port.ProjectWorkspaceRepository
import domain.port.SharedAxisWorkspace
import domain.port.SimulationGateway
import ecu.api.EcuModule
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.io.Closeable

/**
 * Per-car application session created when a car is opened and torn down automatically
 * when the car is closed or switched (via Koin `CarScope`).
 *
 * All screen ViewModels receive their dependencies from [CarSession] and launch background
 * work inside child jobs of [scope]. Closing [CarSession] cancels every in-flight parse,
 * analysis, and write-preparation coroutine belonging to the outgoing car in one step.
 */
class CarSession(
    val context: CarContext,
    val calibration: CalibrationRepository,
    val binWriter: BinWriteGateway,
    val settings: CarSettingsRepository,
    val logs: LogSessionRepository,
    val sharedAxes: SharedAxisWorkspace,
    val workspace: ProjectWorkspaceRepository,
    val simulator: SimulationGateway,
    val plotter: LogPlotterRepository,
    val loggerGateway: LoggerGateway,
    val exporter: CalibrationExportGateway,
    val dispatchers: DispatcherProvider
) : Closeable {

    val ecuModule: EcuModule get() = context.module
    val scope: CoroutineScope = CoroutineScope(SupervisorJob() + dispatchers.default)

    override fun close() {
        scope.cancel()
    }
}
