package di

import data.adapter.LegacyAppProjectRepository
import data.adapter.LegacyBinWriteGateway
import data.adapter.LegacyCalibrationRepository
import data.adapter.LegacyCarLogLibraryRepository
import data.adapter.LegacyDraftRepository
import data.adapter.LegacyLogPlotterRepository
import data.adapter.LegacyLoggerGateway
import data.adapter.LegacyProjectWorkspaceRepository
import data.adapter.LegacySharedAxisWorkspace
import data.adapter.LegacySimulationGateway
import data.adapter.ParserLogSessionRepository
import data.adapter.PreferencesCarSettingsRepository
import data.preferences.AppUiPreferences
import data.preferences.UiPreferencesStore
import data.project.CarContext
import data.repository.AppProjectController
import data.repository.CarSharedAxisWorkspace
import data.repository.StoreCalibrationRepository
import data.repository.StoreCarLogLibraryRepository
import data.repository.StoreCarSettingsRepository
import data.repository.StoreDraftRepository
import data.repository.StoreLogPlotterRepository
import data.repository.StoreLoggerGateway
import data.repository.StoreProjectWorkspaceRepository
import data.repository.createStoreBinWriteGateway
import domain.port.A2lToolsGateway
import domain.port.AppProjectRepository
import domain.port.BinWriteGateway
import domain.port.CalibrationRepository
import domain.port.CarLogLibraryRepository
import domain.port.CarSettingsRepository
import domain.port.DefaultA2lToolsGateway
import domain.port.DefaultRamSnifferGateway
import domain.port.DispatcherProvider
import domain.port.DraftRepository
import domain.port.LogPlotterRepository
import domain.port.LogSessionRepository
import domain.port.LoggerGateway
import domain.port.ProjectWorkspaceRepository
import domain.port.RamSnifferGateway
import domain.port.RecordingCoordinator
import domain.port.SharedAxisWorkspace
import domain.port.SimulationGateway
import domain.session.CarSession
import org.koin.core.module.Module
import org.koin.core.parameter.parametersOf
import org.koin.dsl.ScopeDSL
import org.koin.dsl.module
import org.koin.dsl.onClose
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

private fun ScopeDSL.registerCarSessionAndViewModels() {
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
    registerCarViewModels()
}

private fun ScopeDSL.registerCarViewModels() {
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
        LoggerViewModel(
            session = get { parametersOf(carContext) },
            recordingCoordinator = get()
        )
    }
}

/**
 * Pure store-backed Koin DI module for MxT's layered architecture.
 *
 * Binds 100% pure [AppProjectController] / `Store*` repositories with ZERO legacy preference
 * singletons, ZERO `CurrentProject`/`Drafts`/`ProfileManager`, and ZERO `PrefsBridge`.
 * Used by `Main.kt` and all store-backed tests.
 */
fun mxTStoreAppModule(
    controller: AppProjectController,
    uiPreferences: UiPreferencesStore = AppUiPreferences(),
    dispatchers: DispatcherProvider = SwingDispatcherProvider,
    a2lTools: A2lToolsGateway = DefaultA2lToolsGateway(),
    ramSniffer: RamSnifferGateway = DefaultRamSnifferGateway(),
): Module = module {
    single<DispatcherProvider> { dispatchers }
    single<UiPreferencesStore> { uiPreferences }
    single<AppProjectController> { controller } onClose { it?.close() }
    single<AppProjectRepository> { controller }
    single<DraftRepository> { StoreDraftRepository(controller.draftService, controller.logStore) }
    single<CarLogLibraryRepository> { StoreCarLogLibraryRepository(controller) }
    single<RecordingCoordinator> {
        RecordingCoordinator(projects = get(), logs = get(), dispatchers = get())
    } onClose { it?.close() }
    single<A2lToolsGateway> { a2lTools }
    single<RamSnifferGateway> { ramSniffer }
    single<BinWriteGateway> {
        createStoreBinWriteGateway(
            draftService = controller.draftService,
            knownDefinitionsProvider = { get<StoreCalibrationRepository>().state.value.tables.map { it.first } },
        )
    }
    single {
        StoreCalibrationRepository(
            controller = controller,
            binWriteGateway = get(),
            dispatchers = get(),
        )
    } onClose { it?.close() }
    single<CalibrationRepository> { get<StoreCalibrationRepository>() }
    single<CarSettingsRepository> { StoreCarSettingsRepository(controller) } onClose {
        (it as? StoreCarSettingsRepository)?.close()
    }
    single<ProjectWorkspaceRepository> {
        StoreProjectWorkspaceRepository(
            controller = controller,
            calibration = get<StoreCalibrationRepository>(),
            drafts = get(),
            uiPrefs = get(),
        )
    } onClose { (it as? StoreProjectWorkspaceRepository)?.close() }
    single<SimulationGateway> { LegacySimulationGateway() }
    single<LogPlotterRepository> {
        StoreLogPlotterRepository(project = get(), logLibrary = get())
    } onClose { (it as? StoreLogPlotterRepository)?.close() }
    single<LoggerGateway> { StoreLoggerGateway(project = get(), logLibrary = get()) }

    scope<CarScopeOwner> {
        scoped<SharedAxisWorkspace> { (carContext: CarContext) ->
            CarSharedAxisWorkspace(
                calibration = get(),
                binWriteGateway = get(),
                platform = carContext.family,
            )
        }
        scoped<LogSessionRepository> { ParserLogSessionRepository(dispatchers = get()) }
        scoped { (carContext: CarContext) ->
            CarSession(
                context = carContext,
                calibration = get(),
                binWriter = get(),
                settings = get(),
                logs = get(),
                sharedAxes = get { parametersOf(carContext) },
                workspace = get(),
                simulator = get(),
                plotter = get(),
                loggerGateway = get(),
                dispatchers = get()
            )
        }
        registerCarViewModels()
    }
}

/**
 * Legacy-adapted Koin DI module kept temporarily during the strangler-fig migration so unmigrated
 * test suites continue passing until Slice B4 flips the test harness to [mxTStoreAppModule].
 */
val mxTAppModule: Module = module {
    single<DispatcherProvider> { SwingDispatcherProvider }
    single<UiPreferencesStore> { AppUiPreferences() }
    single<AppProjectRepository> { LegacyAppProjectRepository() }
    single<DraftRepository> { LegacyDraftRepository() }
    single<CarLogLibraryRepository> { LegacyCarLogLibraryRepository() }
    single<RecordingCoordinator> {
        RecordingCoordinator(projects = get(), logs = get(), dispatchers = get())
    } onClose { it?.close() }
    single<A2lToolsGateway> { DefaultA2lToolsGateway() }
    single<RamSnifferGateway> { DefaultRamSnifferGateway() }
    single<CalibrationRepository> { LegacyCalibrationRepository() }
    single<BinWriteGateway> { LegacyBinWriteGateway() }
    single<CarSettingsRepository> { PreferencesCarSettingsRepository() }
    single<SharedAxisWorkspace> { LegacySharedAxisWorkspace() }
    single<ProjectWorkspaceRepository> { LegacyProjectWorkspaceRepository() }
    single<SimulationGateway> { LegacySimulationGateway() }
    single<LogPlotterRepository> { LegacyLogPlotterRepository() }
    single<LoggerGateway> { LegacyLoggerGateway() }

    scope<CarScopeOwner> {
        registerCarSessionAndViewModels()
    }
}
