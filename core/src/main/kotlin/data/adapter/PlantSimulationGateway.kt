package data.adapter

import domain.model.simulator.plant.BinComparisonResult
import domain.model.simulator.plant.ClosedLoopEngineSimulator
import domain.model.simulator.plant.EcuCalibrationSnapshot
import domain.model.simulator.plant.EngineLogSample
import domain.model.simulator.plant.EnginePlantCalibrator
import domain.model.simulator.plant.PlantLogLoader
import domain.port.SimulationBinChoice
import domain.port.SimulationGateway
import domain.port.SimulationLogRef
import domain.port.SimulationRunRequest
import ecu.registry.EcuModules
import java.io.File

/**
 * Production [SimulationGateway] executing closed-loop plant calibration and 50 Hz
 * Base-vs-Candidate BIN comparison via [EcuCalibrationSnapshot], [PlantLogLoader],
 * [EnginePlantCalibrator], and [ClosedLoopEngineSimulator].
 */
class PlantSimulationGateway : SimulationGateway {

    override fun runComparison(request: SimulationRunRequest): BinComparisonResult {
        val activeProfile = request.openCarProfileName?.takeIf { it.isNotBlank() }?.let { name ->
            request.allProfiles.firstOrNull { it.name == name }
        } ?: EcuCalibrationSnapshot.defaultProfileFor(request.platform)

        // Prefer the open car's profile displacement/cylinders so an ME7 global preference (2.7L/6-cyl)
        // never leaks into a MED17 RS3 (2.48L/5-cyl) or vice versa.
        val ecuModule = EcuModules.forPlatform(request.platform)
        val disp = activeProfile?.primaryFueling?.displacement?.takeIf { it in 0.5..10.0 }
            ?: request.primaryDisplacementLiters.takeIf { it in 0.5..10.0 && !request.hasOpenCar }
            ?: ecuModule.physics.defaultDisplacementLiters
        val cyl = activeProfile?.primaryFueling?.numCylinders?.takeIf { it in 2..16 }
            ?: request.primaryNumCylinders.takeIf { it in 2..16 && !request.hasOpenCar }
            ?: ecuModule.physics.defaultCylinders

        val resolvedProfile = activeProfile ?: EcuCalibrationSnapshot.defaultProfileFor(request.platform)
        val activeBin = request.activeBinFile

        fun snapshotFor(choice: SimulationBinChoice?, fallbackLabel: String): EcuCalibrationSnapshot {
            if (choice != null && choice.file.isFile && request.activeDefinitions.isNotEmpty()) {
                if (activeBin != null && activeBin.isFile && sameFile(choice.file, activeBin) && request.activeTables.isNotEmpty()) {
                    return EcuCalibrationSnapshot.fromMapList(
                        mapList = request.activeTables,
                        platform = request.platform,
                        label = choice.label,
                        binFile = choice.file,
                        profile = resolvedProfile,
                        displacementLiters = disp,
                        cylinders = cyl,
                        ds1MapSwitchLabel = request.ds1MapSwitchLabel,
                        hack5120 = request.hack5120,
                        selectedMaps = request.selectedMaps
                    )
                }
                return EcuCalibrationSnapshot.fromBin(
                    binFile = choice.file,
                    definitions = request.activeDefinitions,
                    platform = request.platform,
                    label = choice.label,
                    profile = resolvedProfile,
                    displacementLiters = disp,
                    cylinders = cyl,
                    ds1MapSwitchLabel = request.ds1MapSwitchLabel,
                    hack5120 = request.hack5120,
                    selectedMaps = request.selectedMaps
                )
            }
            return EcuCalibrationSnapshot.fromMapList(
                mapList = request.activeTables,
                platform = request.platform,
                label = fallbackLabel,
                binFile = activeBin?.takeIf { it.isFile },
                profile = resolvedProfile,
                displacementLiters = disp,
                cylinders = cyl,
                ds1MapSwitchLabel = request.ds1MapSwitchLabel,
                hack5120 = request.hack5120,
                selectedMaps = request.selectedMaps
            )
        }

        val baseSnap = snapshotFor(request.baseChoice, "Base BIN")
        val candSnap = snapshotFor(request.candidateChoice, "Active BIN")

        val logFiles = request.effectiveLogs.map { it.file }
        val samples = if (logFiles.isNotEmpty()) {
            PlantLogLoader.loadFiles(logFiles, request.platform, hack5120Fallback = request.hack5120)
        } else {
            emptyList()
        }

        // If the base revision's logs ran 0% WGDC (e.g. a wastegate-spring tune with KFLDRL zeroed),
        // automatically scan prior same-ECU revisions of this car for active N75 WGDC logs so the
        // turbo boost-vs-WGDC curve is still calibrated from the car's real history.
        var supplementalTurboSamples: List<EngineLogSample> = emptyList()
        var supplementalTurboNote: String? = null
        if (request.allowSupplementalTurboScan && samples.isNotEmpty()) {
            val baseWotWgdc = samples.filter { it.isWot && it.wgdcPct.isFinite() }.map { it.wgdcPct }
            val wgMin = baseWotWgdc.minOrNull() ?: 0.0
            val wgMax = baseWotWgdc.maxOrNull() ?: 0.0
            if (baseWotWgdc.isNotEmpty() && wgMax <= 15.0 && (wgMax - wgMin) < 5.0) {
                val baseRev = request.baseRevisionNumber
                val priorRevs = request.sameEcuLogsByRevision.entries
                    .filter { (rev, list) -> rev != baseRev && list.isNotEmpty() }
                    .sortedWith(
                        compareByDescending<Map.Entry<Int, List<SimulationLogRef>>> { baseRev != null && it.key < baseRev }
                            .thenByDescending { it.key }
                    )
                val collected = mutableListOf<EngineLogSample>()
                val usedRevs = mutableListOf<Int>()
                var activeWotCount = 0
                for ((rev, logs) in priorRevs) {
                    val activeFiles = logs.map { it.file }.filter { PlantLogLoader.hasActiveWgdc(it) }
                    if (activeFiles.isEmpty()) continue
                    val loaded = PlantLogLoader.loadFiles(
                        activeFiles.take(4),
                        request.platform,
                        hack5120Fallback = request.hack5120
                    )
                    val wotWithWgdc = loaded.count { it.isWot && it.wgdcPct.isFinite() && it.wgdcPct > 20.0 }
                    if (wotWithWgdc >= 12) {
                        collected += loaded
                        usedRevs += rev
                        activeWotCount += wotWithWgdc
                    }
                    if (activeWotCount >= 220 || usedRevs.size >= 4) break
                }
                if (collected.isNotEmpty()) {
                    supplementalTurboSamples = collected
                    val revText = usedRevs.joinToString(", ") { "R$it" }
                    val baseLabel = baseRev?.let { "R$it" } ?: "base"
                    supplementalTurboNote = "Turbo WGDC response calibrated from $revText ($baseLabel logs ran 0% WGDC)."
                }
            }
        }

        val plant = EnginePlantCalibrator.calibrate(
            samples = samples,
            baseCalibration = baseSnap,
            supplementalTurboSamples = supplementalTurboSamples,
            supplementalTurboSourceNote = supplementalTurboNote
        )
        val defaultCond = ClosedLoopEngineSimulator.defaultConditionsFor(plant)
        val cond = defaultCond.copy(
            baroMbar = request.baroOverrideMbar ?: defaultCond.baroMbar,
            iatC = request.iatOverrideC ?: defaultCond.iatC,
            gear = if (request.gear in 1..7) request.gear else defaultCond.gear,
            hardwareInjectorFlowRatio = request.injectorFlowRatio,
            targetLoadOverridePct = request.targetLoadOverridePct
        )

        return ClosedLoopEngineSimulator.compareBins(plant, baseSnap, candSnap, cond)
    }

    private fun sameFile(a: File, b: File): Boolean =
        runCatching { a.canonicalFile == b.canonicalFile }.getOrDefault(a.absolutePath == b.absolutePath)
}
