package replay

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runSkikoComposeUiTest
import androidx.compose.ui.graphics.toAwtImage
import data.logs.ProjectAccess
import data.model.EcuPlatform
import data.project.CarDefinitions
import data.project.CurrentProject
import domain.model.logplotter.VehicleDynoProfile
import org.junit.jupiter.api.Tag
import support.GlobalTestStateSnapshot
import ui.components.LocalFileChooser
import ui.components.MultiPaneTraceCountKey
import ui.navigation.CarSection
import ui.navigation.MxTApp
import ui.navigation.NavigationState
import ui.theme.MxTTheme
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.PI
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * End-to-end Compose UI replay tests for the Log Plotter, Virtual Dyno, Arbitrary ET Calculator,
 * and Aggregate Sets (cohort) comparison view.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
@Tag("replay-windows")
class LogPlotterReplayTest : ProjectReplayTest() {

    private lateinit var globalState: GlobalTestStateSnapshot

    @BeforeTest
    fun captureGlobalState() {
        globalState = GlobalTestStateSnapshot.capture()
    }

    @AfterTest
    fun restoreGlobalState() {
        globalState.restore()
    }

    @Test
    fun `Log Plotter loads real ME7 logs, edits dyno gearing and custom ETs, toggles Crank and SAE, and exports CSV and PNG`() {
        val logFixture = File("example/me7/logs/me7/log_typical_20190105_094614.csv")
        assertTrue(logFixture.isFile, "Expected bundled ME7 log fixture")

        val root = tempDir("mxt-plotter")
        val store = firstStart(File(root, "store"))
        val customer = store.addCustomer("Plotter Tester")
        // Create a car WITHOUT an XDF/working BIN to verify Plotter works before calibration setup
        val car = store.createCarWithoutBin(
            customerId = customer.id,
            name = "2000 Audi S4",
            family = EcuPlatform.ME7,
            workingBin = null,
            definitions = CarDefinitions(),
            profileName = null,
            partNumber = "8D0907551M",
        )
        val stockBin = File("example/me7/bin/8D0907551M-0002.bin")
        store.importRevision(car.id, stockBin, name = "Stock", flashedOn = null, onTheCar = true)
        val refreshedCar = store.cars.value.first { it.id == car.id }
        ProjectAccess.logs().importOne(refreshedCar, 0, logFixture)
        CurrentProject.openCar(car.id)

        val csvOut = File(root, "exported_pulls.csv")
        val pngOut = File(root, "exported_dyno.png")
        val chooser = FakeFileChooser(saveAnswers = listOf(csvOut, pngOut))

        val nav = NavigationState()
        runSkikoComposeUiTest(size = Size(1440f, 900f), testTimeout = 5.minutes) {
            setContent {
                MxTTheme {
                    CompositionLocalProvider(LocalFileChooser provides chooser) {
                        MxTApp(nav)
                    }
                }
            }
            waitForIdle()

            // Navigate via left rail "Plotter"
            click("rail-sub-Plotter")
            waitForTag("plotter-chart-container", timeoutMs = 20_000)

            // Dyno preset rendered WHP + WTQ traces
            val dynoNode = onNodeWithTag("plotter-chart-container").fetchSemanticsNode()
            val traceCount = dynoNode.config[MultiPaneTraceCountKey]
            assertTrue(traceCount >= 2, "Expected at least WHP + WTQ traces on Dyno preset, got $traceCount")

            // Capture screenshot of default Log Plotter view for visual verification
            val shotDir = File("build/reports/ui-verification-screenshots").apply { mkdirs() }
            ImageIO.write(onRoot().captureToImage().toAwtImage(), "png", File(shotDir, "log_plotter_1440x900_dark.png"))

            // 1-click toolbar toggles: Wheel <-> Crank HP and Uncorrected -> SAE J1349 -> STD -> Uncorrected
            click("plotter-toolbar-crank-toggle")
            assertShows("BHP")
            click("plotter-toolbar-sae-toggle")
            assertShows("SAE J1349")
            click("plotter-toolbar-sae-toggle")
            assertShows("STD J607")
            click("plotter-toolbar-sae-toggle")
            click("plotter-toolbar-crank-toggle")

            // Select all good pulls to verify multi-pull overlay comparison
            click("plotter-pulls-good")
            ImageIO.write(onRoot().captureToImage().toAwtImage(), "png", File(shotDir, "log_plotter_overlay_1440x900_dark.png"))

            // Switch through Boost & Spool, Fueling & AFR, Ignition & Knock presets
            click("plotter-preset-BOOST_SPOOL")
            click("plotter-preset-FUELING_AFR")
            click("plotter-preset-IGNITION_KNOCK")
            click("plotter-preset-DYNO")

            // Toggle Imperial <-> Metric and back
            click("plotter-units-toggle")
            click("plotter-units-toggle")

            // Open Dyno Setup sidebar tab, edit Final Drive & G3 ratio, capture screenshot
            click("plotter-sidebar-DYNO_SETUP")
            onNodeWithTag("plotter-final-drive").performScrollTo().performTextReplacement("3.889")
            onNodeWithTag("plotter-gear-ratio-3").performScrollTo().performTextReplacement("1.300")
            waitForIdle()
            ImageIO.write(onRoot().captureToImage().toAwtImage(), "png", File(shotDir, "log_plotter_dyno_setup_1440x900_dark.png"))
            onNodeWithTag("plotter-crank-toggle").performScrollTo().performClick()
            waitForIdle()

            // Open ETs & Channels tab, add a custom 50–100 mph ET range, and filter channels
            click("plotter-sidebar-ETS_AND_CHANNELS")
            onNodeWithTag("plotter-et-start").performTextReplacement("50")
            onNodeWithTag("plotter-et-end").performTextReplacement("100")
            click("plotter-et-add")
            onNodeWithTag("plotter-et-chip-speed_mph_50_100").assertIsDisplayed()
            ImageIO.write(onRoot().captureToImage().toAwtImage(), "png", File(shotDir, "log_plotter_ets_channels_1440x900_dark.png"))
            onNodeWithTag("plotter-channel-search").performScrollTo().performTextReplacement("nmot")
            waitForIdle()

            // Switch back to Dyno preset and export CSV + PNG
            click("plotter-preset-DYNO")
            click("plotter-export-csv")
            waitUntil(timeoutMillis = 15_000) { csvOut.isFile && csvOut.length() > 20 }
            val csvText = csvOut.readText()
            assertTrue(csvText.contains("Peak_WHP"), "Exported CSV should contain Peak_WHP header: $csvText")
            assertTrue(csvText.contains("ET_50_100_mph_s"), "Exported CSV should include custom 50–100 mph ET column: $csvText")

            click("plotter-export-png")
            waitUntil(timeoutMillis = 20_000) { pngOut.isFile && pngOut.length() > 1000 }
            val pngHeader = pngOut.readBytes().take(4)
            assertTrue(
                pngHeader == listOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte()),
                "Exported file must be a valid PNG"
            )

            // Verify RevisionLogs -> "Plot" jump link opens Plotter cleanly
            nav.openCarSection(CarSection.RevisionLogs(0))
            waitForIdle()
            onNodeWithTag("revision-log-plot-R0/${logFixture.name}").assertIsDisplayed().performClick()
            waitForTag("log-plotter-screen", timeoutMs = 10_000)
        }
    }

    @Test
    fun `Aggregate Sets compares 2_7T and 2_8T multi-log folders with shaded bands, custom ETs, SAE toggle, and CSV export`() {
        val root = tempDir("mxt-plotter-agg")
        val store = firstStart(File(root, "store"))
        val customer = store.addCustomer("Aggregate Tester")
        val car = store.createCarWithoutBin(
            customerId = customer.id,
            name = "2000 Audi S4",
            family = EcuPlatform.ME7,
            workingBin = null,
            definitions = CarDefinitions(),
            profileName = null,
            partNumber = "8D0907551M",
        )
        CurrentProject.openCar(car.id)

        // Generate 5 synthetic logs per engine cohort (2.7T @ ~420 WHP sea level vs 2.8T @ ~495 WHP @ 900 mbar)
        val dir27t = File(root, "logs_2_7t").apply { mkdirs() }
        val dir28t = File(root, "logs_2_8t").apply { mkdirs() }
        listOf(412.0, 418.0, 421.0, 425.0, 430.0).forEachIndexed { idx, hp ->
            writeSyntheticPull(dir27t, "s4_27t_$idx.csv", hp, baroMbar = 1005.0, ambientC = 20.0)
        }
        listOf(485.0, 492.0, 496.0, 502.0, 508.0).forEachIndexed { idx, hp ->
            writeSyntheticPull(dir28t, "s4_28t_$idx.csv", hp, baroMbar = 900.0, ambientC = 26.0)
        }

        val aggCsvOut = File(root, "aggregate_27t_vs_28t.csv")
        val chooser = FakeFileChooser(
            directoryAnswers = listOf(dir27t, dir28t),
            saveAnswers = listOf(aggCsvOut),
        )

        val nav = NavigationState()
        runSkikoComposeUiTest(size = Size(1440f, 900f), testTimeout = 5.minutes) {
            setContent {
                MxTTheme {
                    CompositionLocalProvider(LocalFileChooser provides chooser) {
                        MxTApp(nav)
                    }
                }
            }
            waitForIdle()

            click("rail-sub-Plotter")
            waitForTag("log-plotter-screen", timeoutMs = 15_000)

            // Switch to Aggregate Sets mode
            click("plotter-mode-AGGREGATE_SETS")
            waitForTag("plotter-cohort-card-0", timeoutMs = 10_000)

            // Rename Set A -> 2.7T Engine and attach dir27t
            onNodeWithTag("plotter-cohort-name-0").performTextReplacement("2.7T Engine")
            click("plotter-cohort-0-add-folder")

            // Rename Set B -> 2.8T Engine and attach dir28t
            onNodeWithTag("plotter-cohort-name-1").performScrollTo().performTextReplacement("2.8T Engine")
            onNodeWithTag("plotter-cohort-1-add-folder").performScrollTo().performClick()
            waitForIdle()

            // Wait for asynchronous cohort loading & aggregation table to render both sets
            waitForTag("plotter-aggregate-table", timeoutMs = 20_000)
            awaitText("2.7T Engine", timeoutMs = 15_000)
            awaitText("2.8T Engine", timeoutMs = 15_000)
            awaitText("5 logs · 5 pulls", timeoutMs = 15_000)

            // Verify chart rendered mean HP/TQ traces for both cohorts
            val traceCount = onNodeWithTag("plotter-chart-container").fetchSemanticsNode().config[MultiPaneTraceCountKey]
            assertTrue(traceCount >= 4, "Expected at least 4 mean HP/TQ traces for 2 cohorts, got $traceCount")

            // Capture screenshot of Aggregate Sets comparison (Uncorrected)
            val shotDir = File("build/reports/ui-verification-screenshots").apply { mkdirs() }
            ImageIO.write(onRoot().captureToImage().toAwtImage(), "png", File(shotDir, "log_plotter_aggregate_1440x900_dark.png"))

            // Toggle SAE J1349 live on the toolbar and verify logged-baro SAE coverage updates immediately
            click("plotter-toolbar-sae-toggle")
            awaitText("SAE J1349", timeoutMs = 10_000)
            awaitText("5/5", timeoutMs = 10_000)
            ImageIO.write(onRoot().captureToImage().toAwtImage(), "png", File(shotDir, "log_plotter_aggregate_sae_1440x900_dark.png"))

            // Toggle Wheel -> Crank HP live on the toolbar
            click("plotter-toolbar-crank-toggle")
            awaitText("Crank", timeoutMs = 10_000)

            // Export Aggregate Comparison CSV and validate contents
            click("plotter-export-csv")
            waitUntil(timeoutMillis = 15_000) { aggCsvOut.isFile && aggCsvOut.length() > 40 }
            val csvText = aggCsvOut.readText()
            assertTrue(csvText.contains("2.7T Engine"), "Aggregate CSV should contain 2.7T Engine: $csvText")
            assertTrue(csvText.contains("2.8T Engine"), "Aggregate CSV should contain 2.8T Engine: $csvText")
            assertTrue(csvText.contains("Mean_WHP"), "Aggregate CSV should contain Mean_WHP: $csvText")
            assertTrue(csvText.contains("ET_60_90_mph_Mean_s"), "Aggregate CSV should contain 60–90 mph ET stats: $csvText")
        }
    }

    private fun writeSyntheticPull(dir: File, name: String, targetWhp: Double, baroMbar: Double, ambientC: Double) {
        val profile = VehicleDynoProfile.B5_S4
        val ratio = profile.totalRatioForGear(3)!!
        val circM = PI * (profile.tireDiameterMm / 1000.0)
        val effMass = profile.totalMassKg * profile.rotatingInertiaFactor
        val airDensity = (baroMbar * 100.0) / (287.058 * (ambientC + 273.15))
        val aeroK = 0.5 * airDensity * profile.dragCoefficientCd * profile.frontalAreaM2
        val rollF = profile.rollingResistanceCrr * profile.totalMassKg * 9.80665
        var v = (2500.0 / (60.0 * ratio)) * circM
        var t = 0.0
        val sb = StringBuilder()
        sb.appendLine("TimeStamp,nmot,wdkba,pvdks_w,plsol,pus_w,tumg_w,gangi,vfil_w,zwout,dwkrz_1,lamsoni_w")
        sb.appendLine("sec,rpm,%,mbar,mbar,mbar,C,gear,km/h,deg,deg,lambda")
        for (step in 0 until 260) {
            val rpm = (v / circM) * 60.0 * ratio
            if (rpm > 7000.0) break
            // Realistic twin-turbo V6 power shape: spools smoothly 2500->4000, peaks near 6200 RPM at targetWhp
            val spool = ((rpm - 2100.0) / 1800.0).coerceIn(0.35, 1.0)
            val norm = (rpm - 6200.0) / 2600.0
            val whpAtRpm = targetWhp * spool * (1.0 - 0.14 * norm * norm).coerceAtLeast(0.45)
            val watts = whpAtRpm * 745.699872
            sb.appendLine(
                String.format(
                    java.util.Locale.ROOT,
                    "%.3f,%.1f,99.6,2450.0,2450.0,%.1f,%.1f,3,%.2f,14.0,0.0,0.82",
                    t, rpm, baroMbar, ambientC, v * 3.6
                )
            )
            val a = (watts / v.coerceAtLeast(1.0) - aeroK * v * v - rollF) / effMass
            v += a * 0.05
            t += 0.05
        }
        File(dir, name).writeText(sb.toString())
    }
}
