package ecu.shared

import data.contract.LogHeaderConfig
import data.contract.Me7LogFileContract
import data.logs.LogKind
import data.parser.me7log.Me7LogParser
import data.parser.me7log.SetpointSource
import domain.model.me7.Hack5120Mode
import domain.model.optimizer.LogSummary
import domain.model.optimizer.OptimizerCalculator
import ecu.api.EcuLogAdapter
import ecu.api.EcuLogAdapter.LogConsumer
import java.io.File

/**
 * Reusable ME7-format CSV log adapter (`ME7Logger`, `MxT Logger`, `Zeitronix`) shared by
 * `:ecu-me7`, `:ecu-med9`, and `:ecu-motronic` with platform-specific [supportedConsumers]
 * and 5120 scaling flags.
 */
open class Me7StyleLogAdapter(
    private val supportedConsumers: Set<LogConsumer> = DEFAULT_ME7_CONSUMERS,
    private val support5120Scaling: Boolean = true
) : EcuLogAdapter {

    override val acceptedLogKinds: List<LogKind> =
        listOf(LogKind.ME7LOGGER_CSV, LogKind.MXT_LOGGER_CSV, LogKind.WIDEBAND_CSV)

    override fun supportsConsumer(consumer: LogConsumer): Boolean = consumer in supportedConsumers

    override fun parseOptimizerLogs(
        files: List<File>,
        label: String,
        minThrottleAngle: Double,
        onProgress: (Int, Int) -> Unit,
        headers: LogHeaderConfig,
    ): EcuLogAdapter.ParsedOptimizerLogs {
        var problem: String? = null
        var fatal = false
        val mergedValues: Map<Me7LogFileContract.Header, List<Double>> = try {
            val parser = Me7LogParser(headers.me7)
            parser.parseLogFiles(Me7LogParser.LogType.OPTIMIZER, files, onProgress).also {
                if (it[Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER].isNullOrEmpty()) {
                    problem = Me7LogParser.noUsableDataReason(label, parser.filesWithoutColumns, headers.me7)
                    fatal = true
                }
            }
        } catch (e: Exception) {
            fatal = true
            problem = "Could not read log data in $label: ${e.message ?: e::class.simpleName}"
            emptyMap()
        }

        val summaries = mutableListOf<LogSummary>()
        for (logFile in files) {
            try {
                val fileValues = Me7LogParser(headers.me7).parseLogFile(Me7LogParser.LogType.OPTIMIZER, logFile)
                val wotEntries = OptimizerCalculator.filterWotEntries(fileValues, minThrottleAngle)
                if (wotEntries.isNotEmpty()) {
                    val rpmRange = "${wotEntries.minOf { it.rpm }.toInt()} – ${wotEntries.maxOf { it.rpm }.toInt()}"
                    val avgPressureError = wotEntries.map { it.requestedMap - it.actualMap }.average()
                    summaries.add(
                        LogSummary(
                            fileName = logFile.name,
                            wotSampleCount = wotEntries.size,
                            rpmRange = rpmRange,
                            avgPressureError = avgPressureError
                        )
                    )
                }
            } catch (_: Exception) {
                // skip unparseable individual files
            }
        }

        val needs5120Scale = support5120Scaling &&
            Hack5120Mode.detectHintFromBaro(
                mergedValues[Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER].orEmpty()
            ) != null

        val normalized = if (needs5120Scale) {
            mergedValues.mapValues { (hdr, list) ->
                if (hdr in PRESSURE_HEADERS) list.map { if (it.isFinite()) it * 2.0 else it } else list
            }
        } else {
            mergedValues
        }

        return EcuLogAdapter.ParsedOptimizerLogs(
            me7FormatValues = normalized,
            rawMed17Values = null,
            logSummaries = summaries,
            boostChannel = null,
            diagnostics = null,
            warning = if (!fatal) problem else null,
            fatalError = if (fatal) problem else null,
            normalizedFrom5120 = needs5120Scale
        )
    }

    override fun parseLdrpidLogs(
        files: List<File>,
        label: String,
        emptyMessage: String?,
        kfldimxXSlope: Double?,
        carIs5120: Boolean,
        onProgress: (Int, Int) -> Unit,
        headers: LogHeaderConfig,
    ): EcuLogAdapter.ParsedLdrpidLogs {
        val parser = Me7LogParser(headers.me7)
        val parsed = parser.parseLogFiles(Me7LogParser.LogType.LDRPID, files, onProgress)
        require(!parsed[Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER].isNullOrEmpty()) {
            Me7LogParser.noUsableDataReason(label, parser.filesWithoutColumns, headers.me7)
        }
        val folders = files.associate { it.name to it.parentFile }
        val setpointLine = SetpointSource.describe(parser.setpointSources) { folders[it.file] }

        val normalized = if (support5120Scaling && kfldimxXSlope != null) {
            val baroList = parsed[Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER].orEmpty()
            val logIsRaw5120 = Hack5120Mode.detectHintFromBaro(baroList) != null
            val kfldimxIsPhysical5120 = kfldimxXSlope >= 0.055
            val pScale = when {
                logIsRaw5120 && kfldimxIsPhysical5120 -> 2.0
                !logIsRaw5120 && carIs5120 && !kfldimxIsPhysical5120 -> 0.5
                else -> 1.0
            }
            if (pScale != 1.0) {
                parsed.mapValues { (hdr, list) ->
                    if (hdr in PRESSURE_HEADERS) list.map { if (it.isFinite()) it * pScale else it } else list
                }
            } else {
                parsed
            }
        } else {
            parsed
        }

        return EcuLogAdapter.ParsedLdrpidLogs(
            me7FormatValues = normalized,
            consistencyWarning = null,
            setpointLine = setpointLine,
            skippedNote = null
        )
    }

    override fun parsePlsolLogs(
        files: List<File>,
        label: String,
        carIs5120: Boolean,
        onProgress: (Int, Int) -> Unit,
        headers: LogHeaderConfig,
    ): EcuLogAdapter.ParsedPlsolLogs {
        val parser = Me7LogParser(headers.me7)
        val values = parser.parseLogFiles(Me7LogParser.LogType.PLSOL, files, onProgress)
        val loadValues = values[Me7LogFileContract.Header.ENGINE_LOAD_HEADER] ?: emptyList()
        val pressureValues = values[Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER] ?: emptyList()
        val baroValues = values[Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER] ?: emptyList()
        val throttleValues = values[Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER] ?: emptyList()
        val problem = if (values[Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER].isNullOrEmpty()) {
            Me7LogParser.noUsableDataReason(label, parser.filesWithoutColumns, headers.me7)
        } else {
            null
        }

        val baroHint5120 = support5120Scaling && Hack5120Mode.detectHintFromBaro(baroValues) != null
        val pressureScale = if (support5120Scaling && (carIs5120 || baroHint5120) && (baroValues.isEmpty() || baroHint5120)) {
            2.0
        } else {
            1.0
        }

        return EcuLogAdapter.ParsedPlsolLogs(
            loadValues = loadValues,
            pressureValues = pressureValues,
            baroValues = baroValues,
            throttleValues = throttleValues,
            pressureScale = pressureScale,
            problem = problem
        )
    }

    companion object {
        val DEFAULT_ME7_CONSUMERS: Set<LogConsumer> = setOf(
            LogConsumer.LDRPID,
            LogConsumer.OPTIMIZER,
            LogConsumer.PLSOL,
            LogConsumer.CLOSED_LOOP,
            LogConsumer.OPEN_LOOP,
            LogConsumer.OPEN_LOOP_AFR,
            LogConsumer.KFVPDKSD,
            LogConsumer.WDKUGDN,
            LogConsumer.FKKVS,
            LogConsumer.KFZW_KNOCK,
            LogConsumer.SIMULATOR
        )

        private val PRESSURE_HEADERS = setOf(
            Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER,
            Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER,
            Me7LogFileContract.Header.REQUESTED_PRESSURE_HEADER,
            Me7LogFileContract.Header.REQUESTED_PRESSURE_MAX_HEADER,
            Me7LogFileContract.Header.RELATIVE_REQUESTED_PRESSURE_HEADER
        )
    }
}
