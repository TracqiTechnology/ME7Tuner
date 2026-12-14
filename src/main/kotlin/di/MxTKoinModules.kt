package di

import data.adapter.LegacyBinWriteGateway
import data.adapter.LegacyCalibrationRepository
import data.adapter.LegacyLogPlotterRepository
import data.adapter.LegacyLoggerGateway
import data.adapter.LegacyProjectWorkspaceRepository
import data.adapter.LegacySharedAxisWorkspace
import data.adapter.LegacySimulationGateway
import data.adapter.ParserLogSessionRepository
import data.adapter.PreferencesCarSettingsRepository
import data.project.CarContext
import domain.port.BinWriteGateway
import domain.port.CalibrationRepository
import domain.port.CarSettingsRepository
import domain.port.DispatcherProvider
import domain.port.LogPlotterRepository
import domain.port.LogSessionRepository
import domain.port.LoggerGateway
import domain.port.ProjectWorkspaceRepository
import domain.port.SharedAxisWorkspace
import domain.port.SimulationGateway
import domain.session.CarSession
import org.koin.core.module.Module
import org.koin.core.parameter.parametersOf
import org.koin.dsl.module
import ui.screens.closedloop.ClosedLoopViewModel
import ui.screens.configuration.ConfigurationViewModel
import ui.screens.dualinjection.DualInjectionViewModel
import ui.screens.fueling.FuelingViewModel
import ui.screens.fueltrim.FuelTrimViewModel
import ui.screens.kfmiop.KfmiopViewModel
import ui.screens.kfmirl.KfmirlViewModel
import ui.screens.kfvpdksd.KfvpdksdViewModel
import ui.screens.kfzw.KfzwViewModel
import ui.screens.kfzwop.KfzwopViewModel
import ui.screens.krkte.KrkteViewModel
import ui.screens.ldrpid.LdrpidViewModel
import ui.screens.logger.LoggerViewModel
import ui.screens.me7maps.Me7ProtectionViewModel
import ui.screens.mlhfm.MlhfmViewModel
import ui.screens.openloop.OpenLoopViewModel
import ui.screens.optimizer.OptimizerViewModel
import ui.screens.plotter.LogPlotterViewModel
import ui.screens.plsol.PlsolViewModel
import ui.screens.simulator.SimulatorViewModel
import ui.screens.wdkugdn.WdkugdnViewModel

/** Marker type for Koin's per-open-car scope (`AppScope -> CarScope`). */
class CarScopeOwner

/**
 * Production Koin DI wiring for MxT's layered architecture.
 *
 * Notice that `:core` and all `:ecu-*` subprojects stay 100% free of Koin imports and rely
 * strictly on constructor injection against `domain.port.*` interfaces; this module is the
 * composition root binding production data adapters, per-car [CarSession] scopes, and
 * presentation ViewModels.
 */
val mxTAppModule: Module = module {
    single<DispatcherProvider> { SwingDispatcherProvider }
    single<CalibrationRepository> { LegacyCalibrationRepository() }
    single<BinWriteGateway> { LegacyBinWriteGateway() }
    single<CarSettingsRepository> { PreferencesCarSettingsRepository() }
    single<SharedAxisWorkspace> { LegacySharedAxisWorkspace() }
    single<ProjectWorkspaceRepository> { LegacyProjectWorkspaceRepository() }
    single<SimulationGateway> { LegacySimulationGateway() }
    single<LogPlotterRepository> { LegacyLogPlotterRepository() }
    single<LoggerGateway> { LegacyLoggerGateway() }

    scope<CarScopeOwner> {
        scoped<LogSessionRepository> { ParserLogSessionRepository(dispatchers = get()) }
        scoped { (carContext: CarContext) ->
            CarSession(
                context = carContext,
                calibration = get(),
                binWriter = get(),
                settings = get(),
                logs = get(),
                sharedAxes = get(),
                workspace = get(),
                simulator = get(),
                plotter = get(),
                loggerGateway = get(),
                dispatchers = get()
            )
        }
        factory { (carContext: CarContext) ->
            ClosedLoopViewModel(session = get { parametersOf(carContext) })
        }
        factory { (carContext: CarContext) ->
            OpenLoopViewModel(session = get { parametersOf(carContext) })
        }
        factory { (carContext: CarContext) ->
            FuelTrimViewModel(session = get { parametersOf(carContext) })
        }
        factory { (carContext: CarContext) ->
            KfmiopViewModel(session = get { parametersOf(carContext) })
        }
        factory { (carContext: CarContext) ->
            KfmirlViewModel(session = get { parametersOf(carContext) })
        }
        factory { (carContext: CarContext) ->
            KfzwopViewModel(session = get { parametersOf(carContext) })
        }
        factory { (carContext: CarContext) ->
            MlhfmViewModel(session = get { parametersOf(carContext) })
        }
        factory { (carContext: CarContext) ->
            PlsolViewModel(session = get { parametersOf(carContext) })
        }
        factory { (carContext: CarContext) ->
            KfvpdksdViewModel(session = get { parametersOf(carContext) })
        }
        factory { (carContext: CarContext) ->
            KfzwViewModel(session = get { parametersOf(carContext) })
        }
        factory { (carContext: CarContext) ->
            KrkteViewModel(session = get { parametersOf(carContext) })
        }
        factory { (carContext: CarContext) ->
            FuelingViewModel(session = get { parametersOf(carContext) })
        }
        factory { (carContext: CarContext) ->
            DualInjectionViewModel(session = get { parametersOf(carContext) })
        }
        factory { (carContext: CarContext) ->
            Me7ProtectionViewModel(session = get { parametersOf(carContext) })
        }
        factory { (carContext: CarContext) ->
            WdkugdnViewModel(session = get { parametersOf(carContext) })
        }
        factory { (carContext: CarContext) ->
            LdrpidViewModel(session = get { parametersOf(carContext) })
        }
        factory { (carContext: CarContext) ->
            ConfigurationViewModel(session = get { parametersOf(carContext) })
        }
        factory { (carContext: CarContext) ->
            SimulatorViewModel(session = get { parametersOf(carContext) })
        }
        factory { (carContext: CarContext) ->
            OptimizerViewModel(session = get { parametersOf(carContext) })
        }
        factory { (carContext: CarContext) ->
            LogPlotterViewModel(session = get { parametersOf(carContext) })
        }
        factory { (carContext: CarContext) ->
            LoggerViewModel(session = get { parametersOf(carContext) })
        }
    }
}
