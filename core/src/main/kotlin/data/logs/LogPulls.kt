package data.logs

import data.contract.Me7LogFileContract.Header
import data.logger.LogSample
import data.logger.LogVariable
import data.parser.med17log.Med17LogParser
import domain.model.optimizer.OptimizerCalculator
import domain.model.optimizer.PullSegmenter

/**
 * The WOT pulls of a recording, by the Optimizer's own rule: [OptimizerCalculator.filterWotEntries] with the
 * minimum throttle setting, then [PullSegmenter.segmentPulls] unchanged. Needs only the engine speed and the
 * throttle angle in the log; the other fields of a WOT entry are not used by the pull's range, length or
 * quality, so they are not read from the log and are not shown.
 */
object LogPulls {
    val RPM = listOf("nmot", "nmot_w")
    const val THROTTLE = "wdkba"
    const val GEAR = "gangi"
    const val NEED = "Pulls need nmot and wdkba"

    sealed interface Result {
        /** The log lacks the engine speed or the throttle angle. */
        data object MissingChannels : Result

        data class Found(val pulls: List<PullSegmenter.WotPull>, val minThrottle: Double) : Result {
            val good: Int get() = pulls.count { it.quality == PullSegmenter.PullQuality.GOOD }
        }
    }

    private fun find(variables: List<LogVariable>, names: List<String>): LogVariable? =
        names.firstNotNullOfOrNull { n ->
            variables.firstOrNull { v ->
                v.name.equals(n, ignoreCase = true) ||
                    Med17LogParser.extractSignalName(v.name).equals(n, ignoreCase = true)
            }
        }

    fun of(
        variables: List<LogVariable>,
        samples: List<LogSample>,
        minThrottle: Double,
        logHeaders: Map<Header, String> = emptyMap(),
    ): Result {
        val configuredRpm = logHeaders[Header.RPM_COLUMN_HEADER] ?: Header.RPM_COLUMN_HEADER.defaultHeader
        val configuredThrottle = logHeaders[Header.THROTTLE_PLATE_ANGLE_HEADER] ?: Header.THROTTLE_PLATE_ANGLE_HEADER.defaultHeader
        val configuredGear = logHeaders[Header.SELECTED_GEAR_HEADER] ?: Header.SELECTED_GEAR_HEADER.defaultHeader

        val rpmCandidates = (listOf(configuredRpm) + RPM).distinct()
        val throttleCandidates = listOf(configuredThrottle, THROTTLE).distinct()
        val gearCandidates = listOf(configuredGear, GEAR).distinct()
        val rpm = find(variables, rpmCandidates) ?: return Result.MissingChannels
        val throttle = find(variables, throttleCandidates) ?: return Result.MissingChannels
        val gear = find(variables, gearCandidates)
        val rows = samples.filter { s -> s.values.getOrNull(rpm.index) != null && s.values.getOrNull(throttle.index) != null }
        fun column(v: LogVariable) = rows.map { it.values[v.index] }
        val zeros = List(rows.size) { 0.0 }
        val values = buildMap<Header, List<Double>> {
            put(Header.RPM_COLUMN_HEADER, column(rpm))
            put(Header.THROTTLE_PLATE_ANGLE_HEADER, column(throttle))
            gear?.let { put(Header.SELECTED_GEAR_HEADER, column(it)) }
            for (h in listOf(
                Header.REQUESTED_LOAD_HEADER, Header.ENGINE_LOAD_HEADER, Header.REQUESTED_PRESSURE_HEADER,
                Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER, Header.WASTEGATE_DUTY_CYCLE_HEADER, Header.BAROMETRIC_PRESSURE_HEADER,
            )) put(h, zeros)
        }
        val entries = OptimizerCalculator.filterWotEntries(values, minThrottle)
        return Result.Found(PullSegmenter.segmentPulls(entries), minThrottle)
    }
}
