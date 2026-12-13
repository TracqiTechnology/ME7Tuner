package data.parser.afrlog

import data.contract.AfrLogFileContract
import data.contract.Me7LogFileContract
import data.logger.detectCsvDelimiter
import data.logger.parseLogDouble
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.apache.commons.csv.CSVFormat
import java.io.File
import java.io.FileReader
import java.util.concurrent.atomic.AtomicLong

object AfrLogParser {
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val generation = AtomicLong(0L)

    private val _logs = MutableSharedFlow<Map<String, List<Double>>>(extraBufferCapacity = 1)
    val logs: SharedFlow<Map<String, List<Double>>> = _logs.asSharedFlow()

    /**
     * Parses [file] in the background. A file that yields no sample emits an empty map on [logs], so no
     * earlier log stands in for it, and [onFailure] gets the reason to show.
     */
    fun load(file: File, onFailure: (String) -> Unit = {}) {
        val gen = generation.incrementAndGet()
        scope.launch {
            try {
                val logMap = parseFile(file)
                if (gen != generation.get()) return@launch
                _logs.emit(logMap)
                if (logMap[AfrLogFileContract.TIMESTAMP].isNullOrEmpty()) onFailure(noDataReason(file))
            } catch (e: Exception) {
                if (gen != generation.get()) return@launch
                e.printStackTrace()
                _logs.emit(emptyMap())
                onFailure(noDataReason(file))
            }
        }
    }

    /** Forgets the export read so far: nothing is chosen any more, so no earlier export stands in for it. */
    fun clear() {
        generation.incrementAndGet()
        scope.launch { _logs.emit(emptyMap()) }
    }

    private fun noDataReason(file: File) = "No usable AFR data in ${file.name}. A Zeitronix export needs the columns " +
        "${AfrLogFileContract.TIMESTAMP}, ${AfrLogFileContract.RPM_HEADER}, ${AfrLogFileContract.TPS_HEADER}, " +
        "${AfrLogFileContract.AFR_HEADER} and ${AfrLogFileContract.BOOST_HEADER}, and data rows that can be read."

    fun load(logs: Map<Me7LogFileContract.Header, List<Double>>) {
        val gen = generation.incrementAndGet()
        scope.launch {
            try {
                val logMap = parseMe7Log(logs)
                if (gen != generation.get()) return@launch
                _logs.emit(logMap)
            } catch (e: Exception) {
                if (gen != generation.get()) return@launch
                e.printStackTrace()
            }
        }
    }

    internal fun parseMe7Log(
        log: Map<Me7LogFileContract.Header, List<Double>>,
        stoichAfr: Double = 14.7
    ): Map<String, List<Double>> {
        val map = mutableMapOf<String, MutableList<Double>>()

        val wideBandO2 = log[Me7LogFileContract.Header.WIDE_BAND_O2_HEADER] ?: return emptyMap()
        if (wideBandO2.isEmpty()) return emptyMap()

        map[AfrLogFileContract.START_TIME] = mutableListOf()
        map[AfrLogFileContract.TIMESTAMP] = mutableListOf()
        map[AfrLogFileContract.RPM_HEADER] = mutableListOf()
        map[AfrLogFileContract.AFR_HEADER] = mutableListOf()
        map[AfrLogFileContract.TPS_HEADER] = mutableListOf()
        map[AfrLogFileContract.BOOST_HEADER] = mutableListOf()

        val startTime = log[Me7LogFileContract.Header.START_TIME_HEADER]?.firstOrNull() ?: 0.0
        map[AfrLogFileContract.START_TIME]!!.add(startTime)

        val absolutePressure = log[Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER]
        val barometricPressure = log[Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER]

        val timestamps = log[Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER] ?: return emptyMap()
        val rpms = log[Me7LogFileContract.Header.RPM_COLUMN_HEADER] ?: return emptyMap()
        val throttleAngles = log[Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER] ?: return emptyMap()
        val count = minOf(timestamps.size, rpms.size, wideBandO2.size, throttleAngles.size)
        val hasBoostData = absolutePressure != null && barometricPressure != null &&
            absolutePressure.size >= count && barometricPressure.size >= count
        val safeStoich = if (stoichAfr.isFinite() && stoichAfr > 0.0) stoichAfr else 14.7

        for (i in 0 until count) {
            map[AfrLogFileContract.TIMESTAMP]!!.add(timestamps[i])
            map[AfrLogFileContract.RPM_HEADER]!!.add(rpms[i])
            // ME7.5 afr is normalized lambda; convert using configured stoich AFR (14.7 gasoline, ~9.765 E85)
            map[AfrLogFileContract.AFR_HEADER]!!.add(wideBandO2[i] * safeStoich)
            map[AfrLogFileContract.TPS_HEADER]!!.add(throttleAngles[i])
            if (hasBoostData) {
                val relativePressure = (absolutePressure!![i] - barometricPressure!![i]) * 0.0145038
                map[AfrLogFileContract.BOOST_HEADER]!!.add(relativePressure)
            } else {
                map[AfrLogFileContract.BOOST_HEADER]!!.add(0.0)
            }
        }

        return map
    }

    @JvmName("parseFile")
    internal fun parseFile(file: File): Map<String, List<Double>> {
        var timeColumnIndex = -1
        var rpmColumnIndex = -1
        var tpsColumnIndex = -1
        var afrColumnIndex = -1
        var boostColumnIndex = -1
        var lastPsi = 0.0

        val map = mutableMapOf<String, MutableList<Double>>(
            AfrLogFileContract.START_TIME to mutableListOf(),
            AfrLogFileContract.TIMESTAMP to mutableListOf(),
            AfrLogFileContract.RPM_HEADER to mutableListOf(),
            AfrLogFileContract.AFR_HEADER to mutableListOf(),
            AfrLogFileContract.TPS_HEADER to mutableListOf(),
            AfrLogFileContract.BOOST_HEADER to mutableListOf()
        )

        try {
            val delimiter = detectCsvDelimiter(file)
            file.bufferedReader(Charsets.ISO_8859_1).use { reader ->
                var headersFound = false
                val records = CSVFormat.RFC4180.withDelimiter(delimiter).parse(reader)
                val iterator = records.iterator()

                while (iterator.hasNext()) {
                    val record = iterator.next()
                    var ti = -1
                    var ri = -1
                    var tpsi = -1
                    var afri = -1
                    var bi = -1
                    for (i in 0 until record.size()) {
                        val header = record.get(i).trim()
                            .removePrefix("\uFEFF")
                            .removePrefix("\u00EF\u00BB\u00BF")
                            .removeSurrounding("\"")
                            .trim()
                        when (header) {
                            AfrLogFileContract.TIMESTAMP -> ti = i
                            AfrLogFileContract.TPS_HEADER -> tpsi = i
                            AfrLogFileContract.RPM_HEADER -> ri = i
                            AfrLogFileContract.AFR_HEADER -> afri = i
                            AfrLogFileContract.BOOST_HEADER -> bi = i
                        }
                    }
                    if (ti != -1 && ri != -1 && tpsi != -1 && afri != -1 && bi != -1) {
                        timeColumnIndex = ti
                        rpmColumnIndex = ri
                        tpsColumnIndex = tpsi
                        afrColumnIndex = afri
                        boostColumnIndex = bi
                        headersFound = true
                        break
                    }
                }

                if (headersFound) {
                    val minCol = maxOf(timeColumnIndex, rpmColumnIndex, tpsColumnIndex, afrColumnIndex, boostColumnIndex)
                    var previousTimestamp: Double? = null
                    var dayOffset = 0.0

                    while (iterator.hasNext()) {
                        val record = iterator.next()
                        if (record.size() <= minCol) continue

                        val split = record.get(timeColumnIndex).trim().split(":")
                        if (split.size != 3) continue
                        val hours = parseLogDouble(split[0], delimiter) ?: continue
                        val minutes = parseLogDouble(split[1], delimiter) ?: continue
                        val seconds = parseLogDouble(split[2], delimiter) ?: continue
                        val tps = parseLogDouble(record.get(tpsColumnIndex), delimiter) ?: continue
                        val rpm = parseLogDouble(record.get(rpmColumnIndex), delimiter) ?: continue
                        val afr = parseLogDouble(record.get(afrColumnIndex), delimiter) ?: continue
                        var psi = parseLogDouble(record.get(boostColumnIndex), delimiter) ?: continue

                        var timestamp = hours * 3600.0 + minutes * 60.0 + seconds
                        if (previousTimestamp != null && timestamp + dayOffset < previousTimestamp - 43200.0) {
                            dayOffset += 86400.0
                        }
                        timestamp += dayOffset
                        previousTimestamp = timestamp

                        if (psi > 50) {
                            psi = lastPsi
                        } else {
                            lastPsi = psi
                        }

                        // zeit reports psi for positive pressure and inHg for negative pressure
                        val mbar = if (psi >= 0) {
                            psi * 68.9476
                        } else {
                            psi * 33.8639
                        }

                        map[AfrLogFileContract.TIMESTAMP]!!.add(timestamp)
                        map[AfrLogFileContract.TPS_HEADER]!!.add(tps)
                        map[AfrLogFileContract.RPM_HEADER]!!.add(rpm)
                        map[AfrLogFileContract.AFR_HEADER]!!.add(afr)
                        map[AfrLogFileContract.BOOST_HEADER]!!.add(mbar)
                    }
                }

                val timestamps = map[AfrLogFileContract.TIMESTAMP]!!
                if (timestamps.isEmpty()) return emptyMap()

                map[AfrLogFileContract.START_TIME]!!.add(timestamps.first())
                return map
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }

        return emptyMap()
    }
}
