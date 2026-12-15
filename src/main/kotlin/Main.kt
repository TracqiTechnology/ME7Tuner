import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.window.MenuBar
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import data.diagnostics.DiagnosticCollector
import data.logger.protocol.JSerialCommProvider
import data.parser.bin.EquationEvaluator
import data.preferences.AppUiPreferences
import data.preferences.PickerIds
import data.preferences.UiPreferencesStore
import data.project.ProjectStore
import data.repository.AppProjectController
import di.LocalMxTKoin
import di.MxTKoin
import di.mxTStoreAppModule
import domain.port.AppProjectRepository
import domain.port.CalibrationRepository
import domain.port.ProjectWorkspaceRepository
import domain.port.RecordingCoordinator
import ui.components.AlphaBetaDisclaimer
import ui.components.AwtFileChooser
import ui.components.EulaDialog
import ui.components.LocalFileChooser
import ui.components.WindowSizing
import ui.navigation.MxTApp
import ui.theme.MxTTheme
import java.awt.Desktop
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection
import java.io.File
import java.net.URI
import java.util.Locale
import javax.swing.UIManager
import kotlin.math.abs
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    // Headless MCP / CLI entrypoints — exit before any AWT/Swing/Compose/Skiko initialization
    if (args.any { it == "--mcp" }) {
        System.setProperty("java.awt.headless", "true")
        val storeArg = args.firstOrNull { it.startsWith("--store=") }?.substringAfter("=")
        val storeDir = if (!storeArg.isNullOrBlank()) File(storeArg) else ProjectStore.appDataDir()
        agent.MxTMcpServer.runProcessStdio(agent.MxTAgentEngine(storeDir))
        exitProcess(0)
    }
    if (args.any { it == "--cli" }) {
        System.setProperty("java.awt.headless", "true")
        val remaining = args.filterNot { it == "--cli" }.toTypedArray()
        cli.main(remaining)
        exitProcess(0)
    }

    val smokeTest = args.any { it == "--smoke-test" }
    val smokeOut = args.firstOrNull { it.startsWith("--smoke-out=") }?.substringAfter("=")

    Locale.setDefault(Locale.ENGLISH)
    System.setProperty("apple.awt.application.appearance", "NSAppearanceNameDarkAqua")
    if (System.getProperty("os.name", "").lowercase().contains("win")) {
        runCatching { UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName()) }
    }

    // Boot the pure store-backed project controller + Koin application container.
    val store = ProjectStore.atDefaultLocation()
    val controller = AppProjectController(store)
    val uiPrefs: UiPreferencesStore = AppUiPreferences()
    controller.startup()

    if (smokeTest) {
        val summary = runPackagedSmokeCheck()
        controller.close()
        if (!smokeOut.isNullOrBlank()) {
            File(smokeOut).apply { parentFile?.mkdirs(); writeText(summary + "\n") }
        }
        println(summary)
        exitProcess(0)
    }

    val koinApp = MxTKoin.createApplication(
        modules = listOf(mxTStoreAppModule(controller = controller, uiPreferences = uiPrefs))
    )
    val appKoin = koinApp.koin
    val projectRepo: AppProjectRepository = appKoin.get()
    val workspaceRepo: ProjectWorkspaceRepository = appKoin.get()
    val calibrationRepo: CalibrationRepository = appKoin.get()
    val recordingCoordinator: RecordingCoordinator = appKoin.get()

    application {
        @Suppress("DEPRECATION")
        val appIcon = painterResource("icons/icon.png")
        var eulaAccepted by remember { mutableStateOf(uiPrefs.eulaAccepted) }

        if (!eulaAccepted) {
            val eulaSize = remember { WindowSizing.initialSize(800, 700) }
            Window(
                onCloseRequest = {
                    koinApp.close()
                    exitApplication()
                },
                title = "TracQi MxT — License Agreement",
                icon = appIcon,
                state = rememberWindowState(
                    size = eulaSize,
                    position = WindowPosition.Aligned(Alignment.Center),
                ),
            ) {
                MxTTheme {
                    EulaDialog(
                        onAccept = {
                            uiPrefs.eulaAccepted = true
                            eulaAccepted = true
                        },
                        onDecline = {
                            koinApp.close()
                            exitApplication()
                        },
                    )
                }
            }
            return@application
        }

        var disclaimerAccepted by remember { mutableStateOf(uiPrefs.disclaimerAccepted) }

        if (!disclaimerAccepted) {
            val disclaimerSize = remember { WindowSizing.initialSize(800, 700) }
            Window(
                onCloseRequest = {
                    koinApp.close()
                    exitApplication()
                },
                title = "TracQi MxT — Feature Stability",
                icon = appIcon,
                state = rememberWindowState(
                    size = disclaimerSize,
                    position = WindowPosition.Aligned(Alignment.Center),
                ),
            ) {
                MxTTheme {
                    AlphaBetaDisclaimer(
                        onAccept = {
                            uiPrefs.disclaimerAccepted = true
                            disclaimerAccepted = true
                        },
                        onStickToME7 = {
                            uiPrefs.disclaimerAccepted = true
                            disclaimerAccepted = true
                        },
                    )
                }
            }
            return@application
        }

        val wsState by workspaceRepo.state.collectAsState()
        val binFile = wsState.binFile
        val xdfFile = wsState.xdfFile
        val kpFile = wsState.kpFile
        val csvFile = wsState.csvFile
        val customer by projectRepo.openCustomer.collectAsState()
        val car by projectRepo.openCar.collectAsState()
        val carOpen = car != null

        val title = remember(binFile, xdfFile, kpFile, csvFile, customer, car) {
            val open = car
            if (open == null) {
                "TracQi MxT"
            } else {
                val kpSuffix = if (kpFile.exists()) " | WinOLS KP - ${kpFile.name}" else ""
                val csvSuffix = if (csvFile.exists()) " | WinOLS CSV - ${csvFile.name}" else ""
                "TracQi MxT \u2014 ${customer?.name.orEmpty()} \u00B7 ${open.name} (${open.family.shortName})" +
                    " - ${binFile.name} | XDF File - ${xdfFile.name}$kpSuffix$csvSuffix"
            }
        }

        val mainSize = remember { WindowSizing.initialSize(1480, 1080) }
        Window(
            onCloseRequest = {
                // A recording is stopped and saved first, and every logger connection is closed.
                recordingCoordinator.request(RecordingCoordinator.Reason.QUIT) {
                    projectRepo.flushOnExit()
                    koinApp.close()
                    exitApplication()
                }
            },
            title = title,
            icon = appIcon,
            state = rememberWindowState(
                size = mainSize,
                position = WindowPosition.Aligned(Alignment.Center),
            )
        ) {
            val windowChooser = remember(window) { AwtFileChooser { window } }
            MenuBar {
                Menu("File") {
                    Item("Open Bin...", enabled = carOpen) {
                        val file = openWithExtension(windowChooser, "Open Bin File", "bin", uiPrefs.lastDirectory(PickerIds.BIN))
                        if (file != null) {
                            workspaceRepo.selectBinFile(file)
                        }
                    }
                }
                Menu("XDF") {
                    Item("Select XDF...", enabled = carOpen) {
                        val file = openWithExtension(windowChooser, "Select XDF File", "xdf", uiPrefs.lastDirectory(PickerIds.XDF))
                        if (file != null) {
                            workspaceRepo.selectXdfFile(file)
                        }
                    }
                }
                Menu("WinOLS") {
                    Item("Open KP File...", enabled = carOpen) {
                        val file = openWithExtension(windowChooser, "Open WinOLS KP File", "kp", uiPrefs.lastDirectory(PickerIds.KP))
                        if (file != null) {
                            workspaceRepo.selectKpFile(file)
                        }
                    }
                    Item("Clear KP File", enabled = carOpen) {
                        workspaceRepo.clearKpFile()
                    }
                    Item("Open WinOLS CSV Export...", enabled = carOpen) {
                        val file = openWithExtension(windowChooser, "Open WinOLS CSV Export", "csv", uiPrefs.lastDirectory(PickerIds.WINOLS_CSV))
                        if (file != null) {
                            workspaceRepo.selectCsvFile(file)
                        }
                    }
                    Item("Clear CSV Export", enabled = carOpen) {
                        workspaceRepo.clearCsvFile()
                    }
                }
                Menu("Profiles") {
                    Item("Load Profile...", enabled = carOpen) {
                        val file = openWithExtension(windowChooser, "Load Profile", "mxtprofile.json", "")
                        if (file != null) {
                            projectRepo.loadProfileFromFile(file).onSuccess { profile ->
                                // A profile of another ECU family is refused: the car carries its ECU.
                                val defs = calibrationRepo.state.value.tableDefinitions
                                if (projectRepo.applyProfile(profile, defs) == null) {
                                    projectRepo.addUserProfile(profile)
                                }
                            }
                        }
                    }
                    Item("Save Profile...") {
                        javax.swing.SwingUtilities.invokeLater {
                            val name = javax.swing.JOptionPane.showInputDialog(
                                window,
                                "Profile name:",
                                "Save Profile",
                                javax.swing.JOptionPane.PLAIN_MESSAGE
                            )
                            if (name != null && name.isNotBlank()) {
                                val safeName = name.replace(Regex("[^a-zA-Z0-9_ -]"), "").trim().trimEnd('.').ifBlank { "profile" }
                                val target = windowChooser.save("Save Profile", "$safeName.mxtprofile.json")
                                if (target != null) {
                                    runCatching {
                                        val profile = projectRepo.exportOpenCarProfile(name, calibrationRepo.state.value.tables)
                                        projectRepo.saveProfileToFile(profile, target)
                                    }
                                }
                            }
                        }
                    }
                }
                Menu("Preferences") {
                    Item("Reset Preferences") {
                        projectRepo.resetActiveWorkspace()
                        uiPrefs.clearLastDirectories()
                    }
                }
                Menu("Help") {
                    Item("Report Issue...") {
                        val calState = calibrationRepo.state.value
                        val wsNow = workspaceRepo.state.value
                        val diagnostics = DiagnosticCollector.collect(
                            platform = projectRepo.openEcuFamily.value,
                            binFile = wsNow.binFile,
                            xdfFile = wsNow.xdfFile,
                            mapCount = DiagnosticCollector.countMaps(calState.xdfDefinitions, calState.tableDefinitions),
                            profileName = projectRepo.openCar.value?.profileName ?: wsNow.defaultProfiles.firstOrNull()?.name,
                        )
                        val clipboard = Toolkit.getDefaultToolkit().systemClipboard
                        clipboard.setContents(StringSelection(diagnostics), null)
                        if (Desktop.isDesktopSupported()) {
                            Desktop.getDesktop().browse(
                                URI("https://github.com/TracqiTechnology/MxT/issues/new?template=bug_report.yml")
                            )
                        }
                    }
                }
            }

            MxTTheme {
                CompositionLocalProvider(
                    LocalMxTKoin provides appKoin,
                    LocalFileChooser provides windowChooser,
                ) {
                    MxTApp()
                }
            }
        }
    }
}

private fun openWithExtension(
    chooser: AwtFileChooser,
    title: String,
    extension: String,
    initialDir: String,
): File? = chooser.open(
    title = title,
    filter = { name -> name.endsWith(".$extension", ignoreCase = true) },
    initialDirectory = initialDir.takeIf { it.isNotEmpty() }?.let(::File),
)

/**
 * Verifies the packaged runtime end-to-end without opening a GUI window: bundled JRE modules,
 * GraalVM Truffle JS `--add-opens`, ProjectStore appDataDir resolution, WindowSizing, serial
 * library availability, and Windows wildcard filter inference.
 */
internal fun runPackagedSmokeCheck(): String {
    val jsResult = EquationEvaluator.evaluate(16.0, "Math.sqrt(X) * 2.5")
    check(abs(jsResult - 10.0) < 1e-9) { "GraalJS smoke check failed: expected 10.0, got $jsResult" }
    val size = WindowSizing.initialSize(1480, 1080)
    check(size.width.value >= 320f && size.height.value >= 240f) { "WindowSizing smoke check failed: $size" }
    check(JSerialCommProvider.isAvailable()) { "jSerialComm library unavailable in packaged runtime" }
    val jnaPtr = com.sun.jna.Native.malloc(16L)
    check(jnaPtr != 0L) { "JNA native dispatch library failed to initialize in packaged runtime" }
    com.sun.jna.Native.free(jnaPtr)
    val pcanEnv = data.logger.uds.PcanTransport.inspectEnvironment()
    val mask = AwtFileChooser.inferWindowsWildcardFilter { it.endsWith(".bin", ignoreCase = true) }
    check(mask == "*.bin") { "Windows filter mask smoke check failed: $mask" }
    val appData = ProjectStore.appDataDir()
    return "MXT_SMOKE_TEST_OK os=${System.getProperty("os.name")} jna=${com.sun.jna.Native.VERSION} pcanDriver=${pcanEnv.driverLoaded} appData=${appData.absolutePath} window=${size.width.value.toInt()}x${size.height.value.toInt()}"
}
