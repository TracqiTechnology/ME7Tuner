package ecu

import data.logger.LoggerMode
import data.logs.LogKind
import data.logs.LogPolicy
import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import data.project.CarContext
import domain.math.map.Map3d
import domain.model.simulator.PidSimulator
import ecu.api.EcuLogAdapter.LogConsumer
import ecu.api.EcuPhysicsModel
import ecu.api.MapWriteTargetPolicy.CalibrationMapFamily
import ecu.registry.EcuModules
import org.junit.jupiter.api.Test
import support.PrivateTestData
import support.RequiresPrivateTestData
import ui.navigation.CalibrationTab
import ui.navigation.ToolsTab
import ui.screens.kfmiop.KfmiopAxisConvention
import ui.screens.logs.LogTool
import java.io.File
import java.io.FileInputStream
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Architectural & contract tests for the plug-in [ecu.api.EcuModule] architecture.
 *
 * Verifies:
 * 1. Complete registry coverage for every [EcuPlatform].
 * 2. Strict UI-free boundary for `src/main/kotlin/ecu/` (zero Compose or `ui.*` imports).
 * 3. Authentic per-ECU physics laws (`ME7` velocity/100 + Finding 10 vs `MED17` parallel/1000 + adaptive VE, `MED9` transposed KFMIOP).
 * 4. Authoritative DS1 map-switching discovery & active-switch routing across real DAZA (`404E`) & DNWA (`404H`) XDFs.
 * 5. Exact parity between `EcuModules` workflow/log adapters and `CalibrationTab`, `ToolsTab`, `LogPolicy`, `LogTool`.
 * 6. Regression guard preventing scattered `EcuPlatform.*` branches from returning to the 28 refactored shell/domain files.
 */
class EcuModuleArchitectureTest {

    @Test
    fun `every EcuPlatform is registered uniquely in EcuModules`() {
        val allPlatforms = EcuModules.all.map { it.platform }
        assertEquals(EcuPlatform.entries.toSet(), allPlatforms.toSet())
        assertEquals(EcuPlatform.entries.size, allPlatforms.size)
        for (platform in EcuPlatform.entries) {
            val module = EcuModules.forPlatform(platform)
            assertEquals(platform, module.platform)
            assertEquals(platform, module.workflow.platform)
        }
    }

    @Test
    fun `core and ecu subprojects remain strictly UI-free and isolated from each other`() {
        val subprojectRoots = mapOf(
            "core" to File("core/src/main/kotlin"),
            "ecu-me7" to File("ecu-me7/src/main/kotlin"),
            "ecu-med17" to File("ecu-med17/src/main/kotlin"),
            "ecu-med9" to File("ecu-med9/src/main/kotlin"),
            "ecu-motronic" to File("ecu-motronic/src/main/kotlin")
        )
        for ((name, dir) in subprojectRoots) {
            assertTrue(dir.isDirectory, "Expected Gradle subproject source dir: ${dir.path}")
            if (name.startsWith("ecu-")) {
                val serviceFile = File("$name/src/main/resources/META-INF/services/ecu.api.EcuModule")
                assertTrue(serviceFile.isFile && serviceFile.readText().isNotBlank(), "Missing ServiceLoader descriptor: ${serviceFile.path}")
            }
        }

        val ecuFiles = subprojectRoots.filterKeys { it.startsWith("ecu-") }
            .values
            .flatMap { it.walkTopDown().filter { f -> f.isFile && f.extension == "kt" }.toList() }
        assertTrue(ecuFiles.size >= 20, "Expected >= 20 files across :ecu-* subprojects, found ${ecuFiles.size}")

        val forbiddenUi = Regex("""^\s*import\s+(androidx\.compose|ui\.)""", RegexOption.MULTILINE)
        val uiViolations = subprojectRoots.values
            .flatMap { it.walkTopDown().filter { f -> f.isFile && f.extension == "kt" }.toList() }
            .mapNotNull { file ->
                val match = forbiddenUi.find(file.readText())
                if (match != null) "${file.path}: ${match.value.trim()}" else null
            }
        assertTrue(uiViolations.isEmpty(), "UI imports found inside :core or :ecu-*:\n${uiViolations.joinToString("\n")}")

        val forbiddenConcreteEcu = Regex("""^\s*import\s+ecu\.(me7|med17|med9|motronic)\.""", RegexOption.MULTILINE)
        val crossEcuViolations = (subprojectRoots.values + File("src/main/kotlin"))
            .flatMap { it.walkTopDown().filter { f -> f.isFile && f.extension == "kt" }.toList() }
            .mapNotNull { file ->
                val match = forbiddenConcreteEcu.find(file.readText())
                if (match != null) "${file.path}: ${match.value.trim()}" else null
            }
        assertTrue(
            crossEcuViolations.isEmpty(),
            "Concrete ecu.<family> imports must stay encapsulated inside each :ecu-* subproject:\n${crossEcuViolations.joinToString("\n")}"
        )
    }

    @Test
    fun `ME7 vs MED17 physics enforce authentic boost PID control laws and D-gain rules`() {
        val me7 = EcuModules.forPlatform(EcuPlatform.ME7).physics
        val med17 = EcuModules.forPlatform(EcuPlatform.MED17).physics

        assertEquals(EcuPhysicsModel.PidControlLaw.ME7_VELOCITY_PER_100_HPA, me7.pidControlLaw)
        assertEquals(EcuPhysicsModel.PidControlLaw.MED17_PARALLEL_PER_1000_HPA, med17.pidControlLaw)
        assertTrue(me7.supportsNativeChecksums)
        assertFalse(med17.supportsNativeChecksums)
        assertFalse(me7.supportsMdnormScaling)
        assertTrue(med17.supportsMdnormScaling)
        assertFalse(me7.usesAdaptiveVeModel)
        assertTrue(med17.usesAdaptiveVeModel)

        // ME7 velocity form: P = (Q0 - Q2) * lde / 100
        val me7Step = me7.computePidStep(
            mode = PidSimulator.PidMode.DYNAMIC,
            stepIndex = 1,
            lde = 200.0,
            previousLde = 150.0,
            q0 = 5.0,
            q1 = 1.0,
            q2 = 2.0,
            ldrq0s = 0.4,
            ldrq1st = 0.05,
            dtMs = 20.0
        )
        assertEquals(6.0, me7Step.ldptv, 1e-6)        // (5 - 2) * 200 / 100
        assertEquals(1.5, me7Step.deltaLditv, 1e-6)   // 1.0 * 150 / 100
        assertEquals(1.0, me7Step.ldrdtv, 1e-6)       // 2.0 * (200 - 150) / 100

        // MED17 parallel form: P = Q0 * lde / 1000 (does NOT subtract Q2 from Q0)
        val med17Step = med17.computePidStep(
            mode = PidSimulator.PidMode.DYNAMIC,
            stepIndex = 1,
            lde = 200.0,
            previousLde = 150.0,
            q0 = 50.0,
            q1 = 10.0,
            q2 = 20.0,
            ldrq0s = 0.4,
            ldrq1st = 0.05,
            dtMs = 20.0
        )
        assertEquals(10.0, med17Step.ldptv, 1e-6)     // 50 * 200 / 1000
        assertEquals(1.5, med17Step.deltaLditv, 1e-6) // 10 * 150 / 1000
        assertEquals(1.0, med17Step.ldrdtv, 1e-6)     // 20 * (200 - 150) / 1000

        // ME7 Finding 10: D-gain forbidden below 2500 RPM and capped at 0.6 * P
        val q0Map = Map3d(arrayOf(100.0, 200.0), arrayOf(2000.0, 4000.0), arrayOf(arrayOf(10.0, 10.0), arrayOf(10.0, 10.0)))
        val badQ2 = Map3d(arrayOf(100.0, 200.0), arrayOf(2000.0, 4000.0), arrayOf(arrayOf(3.0, 3.0), arrayOf(9.5, 9.5)))
        assertTrue(me7.validatePidDMap(badQ2, effectiveMaxP = 10.0).size == 2)
        assertTrue(med17.validatePidDMap(badQ2, effectiveMaxP = 10.0).isEmpty())
        assertTrue(me7.isPidDForbiddenAtRpm(2000.0))
        assertFalse(med17.isPidDForbiddenAtRpm(2000.0))
        assertEquals(0.0, me7.enforcePidDConstraints(4.0, rpm = 2000.0, lde = 100.0, referencePMap = q0Map), 1e-6)
        assertEquals(6.0, me7.enforcePidDConstraints(9.0, rpm = 4000.0, lde = 100.0, referencePMap = q0Map), 1e-6)
        assertEquals(9.0, med17.enforcePidDConstraints(9.0, rpm = 2000.0, lde = 100.0, referencePMap = q0Map), 1e-6)

        // MED17 native PLSOL round-trip: psrs_w = rl / fupsrls + pbrints
        val med17Params = EcuPhysicsModel.LoadPressureParams(fupsrls = 0.105, pbrintsMbar = 340.0, useNativeMed17Model = true)
        val rl = med17.pressureToLoad(3500.0, med17Params)
        assertEquals(3500.0, med17.loadToPressure(rl, med17Params), 1e-6)
    }

    @Test
    fun `MED9 defaults KFMIOP to transposed RPM-on-X while preserving metadata-first precedence`() {
        fun axis(id: String, unit: String) = AxisDefinition(
            id = id,
            type = 0,
            address = 0,
            indexCount = 11,
            sizeBits = 16,
            rowCount = 1,
            columnCount = 11,
            unit = unit,
            equation = "X",
            varId = "X",
            axisValues = emptyList()
        )
        val zAxis = axis("z", "%")

        val unlabeled = TableDefinition(
            tableName = "KFMIOP",
            tableDescription = "",
            xAxis = axis("", ""),
            yAxis = axis("", ""),
            zAxis = zAxis
        )
        assertTrue(KfmiopAxisConvention.storedRpmOnX(unlabeled, EcuPlatform.MED9))
        assertFalse(KfmiopAxisConvention.storedRpmOnX(unlabeled, EcuPlatform.ME7))
        assertFalse(KfmiopAxisConvention.storedRpmOnX(unlabeled, EcuPlatform.MED17))

        val explicitLoadOnX = TableDefinition(
            tableName = "KFMIOP",
            tableDescription = "",
            xAxis = axis("rl_w", "%"),
            yAxis = axis("nmot_w", "1/min"),
            zAxis = zAxis
        )
        assertFalse(KfmiopAxisConvention.storedRpmOnX(explicitLoadOnX, EcuPlatform.MED9))
    }

    @Test
    fun `workflow descriptors, tabs, log policy, and log tools are consistent across all platforms`() {
        for (platform in EcuPlatform.entries) {
            val module = EcuModules.forPlatform(platform)
            assertEquals(module.logs.acceptedLogKinds, LogPolicy.accepted(platform))

            val expectedTabs = module.workflow.calibrationWorkflows.toSet()
            val actualTabs = CalibrationTab.entries.filter { platform in it.platforms }.map { it.workflowId }.toSet()
            assertEquals(expectedTabs, actualTabs, "CalibrationTab mismatch for $platform")

            val expectedTools = module.workflow.toolsWorkflows.toSet()
            val actualTools = ToolsTab.entries.filter { platform in it.platforms }.map { it.workflowId }.toSet()
            assertEquals(expectedTools, actualTools, "ToolsTab mismatch for $platform")

            for (tool in LogTool.entries) {
                assertEquals(
                    module.logs.supportsConsumer(tool.consumer),
                    tool.appliesTo(platform),
                    "LogTool.${tool.name} mismatch for $platform"
                )
            }
        }

        // Spot-check key nomenclature and capability distinctions
        assertEquals("KFLMIOP", CalibrationTab.KFMIOP.labelFor(EcuPlatform.MED17))
        assertEquals("KFMDOPT", CalibrationTab.KFMIOP.labelFor(EcuPlatform.MOTRONIC))
        assertEquals("KFVPDKLD", CalibrationTab.KFVPDKSD.labelFor(EcuPlatform.MED9))
        assertEquals("KRKATE", EcuModules.forPlatform(EcuPlatform.MED17).workflow.nomenclature.krkteLabel)
        assertEquals("FGAT0", EcuModules.forPlatform(EcuPlatform.MOTRONIC).workflow.nomenclature.fuelingPrimaryTabLabel)
        assertFalse(EcuModules.forPlatform(EcuPlatform.MOTRONIC).optimizer.supported)
        assertNull(EcuModules.forPlatform(EcuPlatform.MOTRONIC).writeTargetPolicy.nativeWriteOverwriteWarning(CalibrationMapFamily.KFZW_MAIN, emptyList()))
        assertTrue(EcuModules.forPlatform(EcuPlatform.MED17).logs.acceptedLogKinds.contains(LogKind.DS1_CSV))
        assertTrue(EcuModules.forPlatform(EcuPlatform.ME7).logs.supportsConsumer(LogConsumer.OPEN_LOOP_AFR))
        assertFalse(EcuModules.forPlatform(EcuPlatform.MED17).logs.supportsConsumer(LogConsumer.OPEN_LOOP_AFR))

        // Map catalog & logger adapter parity across all 4 platforms
        assertEquals(19, EcuModules.forPlatform(EcuPlatform.ME7).mapCatalog.setupSlots.size)
        assertEquals(14, EcuModules.forPlatform(EcuPlatform.MED17).mapCatalog.setupSlots.size)
        assertEquals(16, EcuModules.forPlatform(EcuPlatform.MED9).mapCatalog.setupSlots.size)
        assertEquals(11, EcuModules.forPlatform(EcuPlatform.MOTRONIC).mapCatalog.setupSlots.size)
        for (platform in EcuPlatform.entries) {
            val module = EcuModules.forPlatform(platform)
            assertTrue(module.mapCatalog.agentKeyMapNames.isNotEmpty())
            assertTrue(module.logger.supportedModes.isNotEmpty())
            for (mode in LoggerMode.entries) {
                assertEquals(
                    mode in module.logger.supportedModes,
                    platform in mode.platforms,
                    "LoggerMode.${mode.name} mismatch for $platform"
                )
            }
        }
        assertEquals(listOf(LoggerMode.NATIVE_UDS), EcuModules.forPlatform(EcuPlatform.MED17).logger.supportedModes)
        assertEquals(
            listOf(LoggerMode.ME7LOGGER_EXE, LoggerMode.NATIVE_KWP2000),
            EcuModules.forPlatform(EcuPlatform.ME7).logger.supportedModes
        )

        // CarContext scoping respects platform capabilities
        val med17Ctx = CarContext.forPlatform(EcuPlatform.MED17)
        assertEquals(EcuPlatform.MED17, med17Ctx.family)
        assertEquals(EcuModules.forPlatform(EcuPlatform.MED17), med17Ctx.module)
        assertFalse(med17Ctx.hack5120)
    }

    @Test
    @RequiresPrivateTestData
    fun `Ds1MapWriteTargetPolicy discovers all DS1 switch families on real 404E DAZA and 404H DNWA XDFs`() {
        val policy = EcuModules.forPlatform(EcuPlatform.MED17).writeTargetPolicy
        assertTrue(policy.supportsMapSwitching)

        fun loadMaps(xdfRel: String, binRel: String): List<Pair<TableDefinition, Map3d>> {
            val xdfFile = PrivateTestData.file(xdfRel)
            val binFile = PrivateTestData.file(binRel)
            val (_, defs) = FileInputStream(xdfFile).use { XdfParser.parseToList(it) }
            return FileInputStream(binFile).use { BinParser.parseToList(it, defs) }
        }

        // DAZA 404E
        val maps404e = loadMaps("example/med17/404E/404E_normal.xdf", "example/med17/404E/MED17_1_62_STOCK.bin")
        val warm404e = policy.discoverTargets(CalibrationMapFamily.PFI_SHARE_WARM, maps404e)
        val avg404e = policy.discoverTargets(CalibrationMapFamily.PFI_SHARE_AVG_TEMP, maps404e)
        val kfzw404e = policy.discoverTargets(CalibrationMapFamily.KFZW_MAIN, maps404e)
        val krktePfi404e = policy.discoverTargets(CalibrationMapFamily.KRKATE_PFI, maps404e)
        val krkteGdi404e = policy.discoverTargets(CalibrationMapFamily.KRKATE_GDI, maps404e)
        val rkw404e = policy.discoverTargets(CalibrationMapFamily.RKW_TRIM, maps404e)

        assertEquals(20, warm404e.totalSwitchSlots, "404E warm PFI share slots")
        assertEquals(20, avg404e.totalSwitchSlots, "404E avg temp PFI share slots")
        assertEquals(20, kfzw404e.totalSwitchSlots, "404E KFZW MAIN switch slots")
        assertTrue(krktePfi404e.totalSwitchSlots >= 18, "404E KRKATEPFI switch slots")
        assertTrue(krkteGdi404e.totalSwitchSlots >= 18, "404E KRKATE GDI switch slots")
        assertTrue(rkw404e.totalSwitchSlots >= 18, "404E rk_w switch slots")
        assertNotNull(policy.nativeWriteOverwriteWarning(CalibrationMapFamily.PFI_SHARE_WARM, maps404e))

        // Active-switch targeting: E85 -> Ethanol 2, E10 -> Gasoline 2, E40 -> both
        val e85Targets = policy.resolveActiveTargets(CalibrationMapFamily.PFI_SHARE_WARM, maps404e, mapSwitch = 2, ethanolPercent = 85.0)
        assertEquals(1, e85Targets.size)
        assertTrue(e85Targets.single().first.tableName.endsWith("Ethanol 2"))

        val e10Targets = policy.resolveActiveTargets(CalibrationMapFamily.PFI_SHARE_WARM, maps404e, mapSwitch = 2, ethanolPercent = 10.0)
        assertEquals(1, e10Targets.size)
        assertTrue(e10Targets.single().first.tableName.endsWith("Gasoline 2"))

        val flexTargets = policy.resolveActiveTargets(CalibrationMapFamily.PFI_SHARE_WARM, maps404e, mapSwitch = 2, ethanolPercent = 40.0)
        assertEquals(2, flexTargets.size)

        // DNWA 404H
        val maps404h = loadMaps("example/med17/404H/404H_normal.xdf", "example/med17/404H/MED17_1_62_STOCK.bin")
        assertEquals(20, policy.discoverTargets(CalibrationMapFamily.PFI_SHARE_WARM, maps404h).totalSwitchSlots, "404H warm PFI share slots")
        assertEquals(20, policy.discoverTargets(CalibrationMapFamily.KFZW_MAIN, maps404h).totalSwitchSlots, "404H DNWA GDI+-PFI MAIN KFZW switch slots")
    }

    @Test
    fun `MapWriteTargetPolicy resolveFuelSlotWeights handles per-bank asymmetric fallback and non-DS1 default`() {
        val med17Policy = EcuModules.forPlatform(EcuPlatform.MED17).writeTargetPolicy
        val me7Policy = EcuModules.forPlatform(EcuPlatform.ME7).writeTargetPolicy
        val unit2x2 = Map3d(arrayOf(50.0, 200.0), arrayOf(2000.0, 6000.0), arrayOf(arrayOf(0.5, 0.5), arrayOf(0.5, 0.5)))
        val gas1Def = TableDefinition(
            "PFI share normal op HOM warm Gasoline 1", "PFI Gas 1", null, null,
            data.parser.xdf.AxisDefinition("z", 0x02, 0x10, 4, 16, 2, 2, "-", "0.000030517578125 * X", "X", emptyList())
        )
        val eth0Def = TableDefinition(
            "PFI share normal op HOM warm Ethanol 0", "PFI Eth 0", null, null,
            data.parser.xdf.AxisDefinition("z", 0x02, 0x20, 4, 16, 2, 2, "-", "0.000030517578125 * X", "X", emptyList())
        )
        val asymMaps = listOf(gas1Def to unit2x2, eth0Def to unit2x2)

        // Asymmetric per-bank fallback with targetDef == null across all 4 ethanolPercent branches:
        val e85 = med17Policy.resolveFuelSlotWeights(CalibrationMapFamily.PFI_SHARE_WARM, asymMaps, targetDef = null, mapSwitch = 99, ethanolPercent = 85.0)
        assertEquals("Ethanol 0", e85.primaryLabel)
        assertNull(e85.secondaryLabel)

        val e10 = med17Policy.resolveFuelSlotWeights(CalibrationMapFamily.PFI_SHARE_WARM, asymMaps, targetDef = null, mapSwitch = 99, ethanolPercent = 10.0)
        assertEquals("Gasoline 1", e10.primaryLabel)
        assertNull(e10.secondaryLabel)

        val e40 = med17Policy.resolveFuelSlotWeights(CalibrationMapFamily.PFI_SHARE_WARM, asymMaps, targetDef = null, mapSwitch = 99, ethanolPercent = 40.0)
        assertEquals("Gasoline 1", e40.primaryLabel)
        assertEquals("Ethanol 0", e40.secondaryLabel)
        assertEquals(0.40, e40.secondaryWeight, 1e-6)

        val noEth = med17Policy.resolveFuelSlotWeights(CalibrationMapFamily.PFI_SHARE_WARM, asymMaps, targetDef = null, mapSwitch = 99, ethanolPercent = null)
        assertEquals("Gasoline 1", noEth.primaryLabel)
        assertNull(noEth.secondaryLabel)

        // Non-DS1 default interface method:
        val me7Default = me7Policy.resolveFuelSlotWeights(CalibrationMapFamily.PFI_SHARE_WARM, asymMaps, targetDef = null, mapSwitch = 2, ethanolPercent = 85.0)
        assertEquals("Gasoline 0", me7Default.primaryLabel)
        assertNull(me7Default.secondaryLabel)
    }

    @Test
    fun `refactored shared shell and domain files contain zero hardcoded EcuPlatform branches`() {
        val guardedFiles = listOf(
            "domain/model/simulator/PidSimulator.kt",
            "domain/model/optimizer/PidGainOptimizer.kt",
            "ui/screens/kfmiop/KfmiopAxisConvention.kt",
            "ui/navigation/CalibrationTab.kt",
            "ui/navigation/ToolsTab.kt",
            "data/logs/LogPolicy.kt",
            "ui/screens/logs/ToolLogs.kt",
            "ui/screens/fueling/FuelingScreen.kt",
            "ui/screens/krkte/KrkteScreen.kt",
            "ui/screens/kfmiop/KfmiopScreen.kt",
            "ui/screens/kfmirl/KfmirlScreen.kt",
            "ui/screens/plsol/PlsolScreen.kt",
            "ui/screens/ldrpid/LdrpidScreen.kt",
            "ui/screens/kfzw/KfzwScreen.kt",
            "ui/screens/kfzw/KfzwConfigPanels.kt",
            "ui/screens/kfzw/KfzwComparisonAndWrite.kt",
            "ui/screens/kfzwop/KfzwopScreen.kt",
            "ui/screens/closedloop/ClosedLoopScreen.kt",
            "ui/screens/openloop/OpenLoopScreen.kt",
            "ui/screens/kfvpdksd/KfvpdksdScreen.kt",
            "ui/components/DraftBanner.kt",
            "ui/screens/draft/FinishDraftDialog.kt",
            "domain/model/simulator/plant/ClosedLoopEngineSimulator.kt",
            "domain/model/simulator/plant/EnginePlantModel.kt",
            "domain/model/optimizer/SignalChain.kt",
            "ui/screens/optimizer/SignalChainView.kt",
            "ui/screens/optimizer/OptimizerScreen.kt",
            "ui/screens/optimizer/OptimizerOverviewTab.kt",
            "ui/screens/optimizer/OptimizerBoostVeTabs.kt",
            "ui/screens/optimizer/OptimizerAnalysisTabs.kt",
            "ui/screens/optimizer/OptimizerSharedUi.kt",
            "ui/screens/simulator/SimulatorScreen.kt",
            "ui/screens/configuration/ConfigurationScreen.kt",
            "ui/screens/logger/LoggerScreen.kt",
            "ui/screens/logger/LoggerConnectionTab.kt",
            "ui/screens/logger/LoggerVariablesTab.kt",
            "ui/screens/logger/LoggerLiveChartTabs.kt",
            "data/logger/LoggerModel.kt",
            "domain/model/simulator/plant/EcuCalibrationSnapshot.kt",
            "domain/model/logplotter/LogPlotterModel.kt",
            "agent/MxTAgentCalibrators.kt"
        )
        val branchPattern = Regex(
            """(==|!=|in\s+setOf\([^)]*)\s*EcuPlatform\.(ME7|MED17|MED9|MOTRONIC)|EcuPlatform\.(ME7|MED17|MED9|MOTRONIC)\s*->"""
        )
        val roots = listOf(File("src/main/kotlin"), File("core/src/main/kotlin"))
        val violations = mutableListOf<String>()
        for (rel in guardedFiles) {
            val file = roots.map { File(it, rel) }.firstOrNull { it.isFile }
            assertNotNull(file, "Guarded file missing across root/:core: $rel")
            val match = branchPattern.find(file.readText())
            if (match != null) {
                violations += "$rel matched '${match.value}'"
            }
        }
        assertTrue(
            violations.isEmpty(),
            "Hardcoded EcuPlatform branches crept back into refactored files (route via EcuModules instead):\n" +
                violations.joinToString("\n")
        )
    }
}
