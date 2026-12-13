import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.window.MenuBar
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import data.logger.protocol.JSerialCommProvider
import data.parser.a2l.A2lCalibrationParser
import data.parser.bin.BinParser
import data.parser.bin.EquationEvaluator
import data.parser.csv.WinOlsCsvParser
import data.parser.kp.KpHintParser
import data.parser.xdf.XdfParser
import data.preferences.MapPreferenceManager
import data.preferences.bin.BinFilePreferences
import data.preferences.csv.WinOlsCsvFileChooserPreferences
import data.preferences.csv.WinOlsCsvFilePreferences
import data.preferences.disclaimer.AlphaBetaDisclaimerPreferences
import data.preferences.eula.EulaPreferences
import data.preferences.filechooser.BinFileChooserPreferences
import data.preferences.filechooser.XdfFileChooserPreferences
import data.preferences.kp.KpFileChooserPreferences
import data.preferences.kp.KpFilePreferences
import data.preferences.logheaderdefinition.LogHeaderPreference
import data.preferences.xdf.XdfFilePreferences
import data.profile.ProfileManager
import data.project.CurrentProject
import data.project.ProjectStore
import data.diagnostics.DiagnosticCollector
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

    // Initialize data layer flows
    XdfParser.init()
    A2lCalibrationParser.init()
    BinParser.init()
    KpHintParser.init()
    WinOlsCsvParser.init()
    LogHeaderPreference.loadHeaders()

    // The project store: migrate today's preferences on the first start, then apply the last open
    // car's record to the preferences before any screen reads them (the car wins).
    CurrentProject.startup(ProjectStore.atDefaultLocation())

    if (smokeTest) {
        val summary = runPackagedSmokeCheck()
        if (!smokeOut.isNullOrBlank()) {
            File(smokeOut).apply { parentFile?.mkdirs(); writeText(summary + "\n") }
        }
        println(summary)
        exitProcess(0)
    }

    application {
        @Suppress("DEPRECATION")
        val appIcon = painterResource("icons/icon.png")
        var eulaAccepted by remember { mutableStateOf(EulaPreferences.accepted) }

        if (!eulaAccepted) {
            val eulaSize = remember { WindowSizing.initialSize(800, 700) }
            Window(
                onCloseRequest = ::exitApplication,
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
                            EulaPreferences.accepted = true
                            eulaAccepted = true
                        },
                        onDecline = ::exitApplication,
                    )
                }
            }
            return@application
        }

        var disclaimerAccepted by remember { mutableStateOf(AlphaBetaDisclaimerPreferences.accepted) }

        if (!disclaimerAccepted) {
            val disclaimerSize = remember { WindowSizing.initialSize(800, 700) }
            Window(
                onCloseRequest = ::exitApplication,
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
                            AlphaBetaDisclaimerPreferences.accepted = true
                            disclaimerAccepted = true
                        },
                        onStickToME7 = {
                            AlphaBetaDisclaimerPreferences.accepted = true
                            disclaimerAccepted = true
                        },
                    )
                }
            }
            return@application
        }

        val binFile by BinFilePreferences.file.collectAsState()
        val xdfFile by XdfFilePreferences.file.collectAsState()
        val kpFile by KpFilePreferences.file.collectAsState()
        val csvFile by WinOlsCsvFilePreferences.file.collectAsState()
        val customer by CurrentProject.customer.collectAsState()
        val car by CurrentProject.car.collectAsState()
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
                ui.screens.logger.RecordingGuard.request(ui.screens.logger.RecordingGuard.Reason.QUIT) {
                    // The car's record is the durable copy: persist the open car before the app exits.
                    CurrentProject.captureNow()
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
                        val file = openWithExtension(windowChooser, "Open Bin File", "bin", BinFileChooserPreferences.lastDirectory)
                        if (file != null) {
                            BinFilePreferences.setFile(file)
                            BinFileChooserPreferences.lastDirectory = file.parent
                        }
                    }
                }
                Menu("XDF") {
                    Item("Select XDF...", enabled = carOpen) {
                        val file = openWithExtension(windowChooser, "Select XDF File", "xdf", XdfFileChooserPreferences.lastDirectory)
                        if (file != null) {
                            MapPreferenceManager.clear()
                            XdfFilePreferences.setFile(file)
                            XdfFileChooserPreferences.lastDirectory = file.parent
                        }
                    }
                }
                Menu("WinOLS") {
                    Item("Open KP File...", enabled = carOpen) {
                        val file = openWithExtension(windowChooser, "Open WinOLS KP File", "kp", KpFileChooserPreferences.lastDirectory)
                        if (file != null) {
                            KpFilePreferences.setFile(file)
                            KpFileChooserPreferences.lastDirectory = file.parent
                        }
                    }
                    Item("Clear KP File", enabled = carOpen) {
                        KpFilePreferences.clear()
                    }
                    Item("Open WinOLS CSV Export...", enabled = carOpen) {
                        val file = openWithExtension(windowChooser, "Open WinOLS CSV Export", "csv", WinOlsCsvFileChooserPreferences.lastDirectory)
                        if (file != null) {
                            WinOlsCsvFilePreferences.setFile(file)
                            WinOlsCsvFileChooserPreferences.lastDirectory = file.parent
                        }
                    }
                    Item("Clear CSV Export", enabled = carOpen) {
                        WinOlsCsvFilePreferences.clear()
                    }
                }
                Menu("Profiles") {
                    Item("Load Profile...", enabled = carOpen) {
                        val file = openWithExtension(windowChooser, "Load Profile", "mxtprofile.json", "")
                        if (file != null) {
                            runCatching {
                                val profile = ProfileManager.loadFromFile(file)
                                // A profile of another ECU family is refused: the car carries its ECU.
                                if (CurrentProject.applyProfile(profile) == null) ProfileManager.addUserProfile(profile)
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
                                        val profile = ProfileManager.exportCurrentProfile(name)
                                        ProfileManager.saveToFile(profile, target)
                                    }
                                }
                            }
                        }
                    }
                }
                Menu("Preferences") {
                    Item("Reset Preferences") {
                        MapPreferenceManager.clear()
                        LogHeaderPreference.loadHeaders()
                        XdfFilePreferences.clear()
                        BinFilePreferences.clear()
                        XdfFileChooserPreferences.clear()
                        BinFileChooserPreferences.clear()
                        KpFilePreferences.clear()
                        KpFileChooserPreferences.clear()
                    }
                }
                Menu("Help") {
                    Item("Report Issue...") {
                        val diagnostics = DiagnosticCollector.collect()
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
                CompositionLocalProvider(LocalFileChooser provides windowChooser) {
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
