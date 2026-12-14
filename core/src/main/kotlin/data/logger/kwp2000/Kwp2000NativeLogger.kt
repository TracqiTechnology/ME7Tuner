package data.logger.kwp2000

import data.logger.*
import data.logger.protocol.ProtocolConstants
import data.logger.protocol.SerialPortProvider
import data.parser.a2l.EcuEntry
import data.parser.ecu.CfgFileParser
import data.parser.ecu.EcuFileParser
import data.parser.ecu.EcuFile
import data.parser.ecu.CfgFile
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.io.File

/**
 * Native KWP2000 logger — implements [LoggerManager] for K-line communication
 * with Motronic 3.8-5.9, ME7, and MED9 ECUs.
 *
 * Uses KWP2000 services:
 * - 0xB7 (Bosch DefineVariables) to define what to log
 * - 0xB8 (Bosch ReadVariables) to poll data
 * - Falls back to standard 0x2C/0x21 if Bosch extensions unavailable
 */
class Kwp2000NativeLogger(
    private val portProvider: SerialPortProvider,
    private val littleEndian: Boolean = false
) : LoggerManager {

    private val _status = MutableStateFlow(LoggerStatus.DISCONNECTED)
    override val status: StateFlow<LoggerStatus> = _status.asStateFlow()

    private val _statusMessage = MutableStateFlow("")
    override val statusMessage: StateFlow<String> = _statusMessage.asStateFlow()

    private val _samples = MutableSharedFlow<LogSample>(extraBufferCapacity = 1000)
    override val samples: SharedFlow<LogSample> = _samples.asSharedFlow()

    private val _variables = MutableStateFlow<List<LogVariable>>(emptyList())
    override val variables: StateFlow<List<LogVariable>> = _variables.asStateFlow()

    private val _session = MutableStateFlow<LogSession?>(null)
    override val session: StateFlow<LogSession?> = _session.asStateFlow()

    private var transport: KLineTransport? = null
    private var kwpSession: Kwp2000Session? = null
    private var pollJob: Job? = null
    private var config: LoggerConfig? = null
    private var ecuFile: EcuFile? = null
    private var cfgFile: CfgFile? = null
    private var logEntries: List<EcuEntry> = emptyList()
    private var recordGroups: List<Pair<Byte, List<EcuEntry>>> = emptyList()
    private var pollScope: CoroutineScope? = null

    override suspend fun connect(config: LoggerConfig) {
        this.config = config
        _status.value = LoggerStatus.CONNECTING
        _statusMessage.value = "Parsing ECU definition..."

        try {
            // Parse .ecu file
            val ecuFilePath = File(config.ecuFile)
            if (!ecuFilePath.exists()) {
                throw Kwp2000Exception(".ecu file not found: ${config.ecuFile}")
            }
            ecuFile = EcuFileParser.parse(ecuFilePath)

            // Parse .cfg file if provided
            if (config.cfgFile.isNotEmpty()) {
                val cfgFilePath = File(config.cfgFile)
                if (cfgFilePath.exists()) {
                    cfgFile = CfgFileParser.parse(cfgFilePath)
                }
            }

            // Resolve log variables from .cfg → .ecu
            logEntries = resolveLogEntries()
            if (logEntries.isEmpty()) {
                throw Kwp2000Exception("No valid log variables found")
            }

            // Build LogVariable list for UI — index is 1-based because sample.values[0] is timestamp
            val vars = logEntries.mapIndexed { i, entry ->
                LogVariable(
                    name = entry.name,
                    alias = entry.alias.ifEmpty { entry.name },
                    unit = entry.unit,
                    index = i + 1
                )
            }
            _variables.value = vars

            _status.value = LoggerStatus.CONNECTED
            _statusMessage.value = "Ready. ${logEntries.size} variables from ${ecuFilePath.name}"
        } catch (e: Exception) {
            _status.value = LoggerStatus.ERROR
            _statusMessage.value = "Connect failed: ${e.message}"
        }
    }

    override suspend fun startLogging() {
        val cfg = config ?: run {
            _status.value = LoggerStatus.ERROR
            _statusMessage.value = "Not configured"
            return
        }

        _status.value = LoggerStatus.CONNECTING
        _statusMessage.value = "Opening serial port..."

        try {
            // Open transport
            val kline = KLineTransport(portProvider)
            kline.open(cfg.comPort)
            transport = kline

            _statusMessage.value = "5-baud init..."

            // Parse target address from connect method (e.g., "SLOW-0x01" → 0x01)
            val ecu = ecuFile!!
            val targetAddress = parseTargetAddress(ecu.connectMethod)
            kline.slowInit(targetAddress)

            // Negotiate KWP2000 diagnostic session (and baud rate if != 10400) at 10400 baud;
            // Kwp2000Session switches the host serial port only after the ECU acknowledges.
            val baudRate = if (cfg.overrideBaudRate) cfg.baudRate else ecu.logSpeed
            val targetBaud = baudRate.takeIf { it > 0 && it != 10400 }
            _statusMessage.value = if (targetBaud != null) {
                "Starting diagnostic session ($targetBaud baud)..."
            } else {
                "Starting diagnostic session..."
            }
            val session = Kwp2000Session(kline)
            session.startSession(baudRate = targetBaud)
            kwpSession = session

            // Define variables
            _statusMessage.value = "Defining log variables..."
            recordGroups = defineVariables(session)

            // Start poll loop
            _session.value = LogSession(variables = _variables.value)
            _status.value = LoggerStatus.LOGGING
            _statusMessage.value = "Logging ${logEntries.size} variables..."

            val pScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            pollScope = pScope
            pollJob = pScope.launch {
                pollLoop(session)
            }
        } catch (e: Exception) {
            _status.value = LoggerStatus.ERROR
            _statusMessage.value = "Start failed: ${e.message}"
            cleanup()
        }
    }

    override suspend fun stopLogging() {
        _statusMessage.value = "Stopping..."
        pollJob?.cancelAndJoin()
        pollJob = null
        pollScope?.cancel()
        pollScope = null

        // Clear dynamic definitions (ISO 14230-3: [0x2C, recordId, 0x04])
        try {
            kwpSession?.let { session ->
                for ((recordId, _) in recordGroups) {
                    val clearReq = byteArrayOf(
                        ProtocolConstants.KWP_DYNAMICALLY_DEFINE_LOCAL_ID,
                        recordId,
                        ProtocolConstants.KWP_CLEAR_DEFINITION
                    )
                    session.sendService(clearReq)
                }
            }
            kwpSession?.stopSession()
        } catch (_: Exception) {
            // Best effort cleanup
        } finally {
            cleanup()
        }

        _session.value?.endTime = System.currentTimeMillis()
        _status.value = LoggerStatus.CONNECTED
        _statusMessage.value = "Stopped. ${_session.value?.sampleCount ?: 0} samples recorded."
    }

    override suspend fun disconnect() {
        stopLogging()
        cleanup()
        _status.value = LoggerStatus.DISCONNECTED
        _statusMessage.value = ""
        _variables.value = emptyList()
        config = null
        ecuFile = null
        cfgFile = null
        logEntries = emptyList()
    }

    // ── Internal ─────────────────────────────────────────────────────────

    private fun resolveLogEntries(): List<EcuEntry> {
        val ecu = ecuFile ?: return emptyList()
        val cfg = cfgFile
        val selected = config?.selectedVariableNames ?: emptyList()

        return when {
            selected.isNotEmpty() -> selected.mapNotNull { name -> ecu.entries[name] }
            cfg != null -> cfg.variables.mapNotNull { cfgVar -> ecu.entries[cfgVar.name] }
            else -> ecu.entries.values.take(20).toList()
        }
    }

    /**
     * Define log variables on the ECU using Bosch 0xB7 service.
     *
     * Variables are packed into record IDs (0xF0, 0xF1...), splitting across
     * multiple IDs if they exceed the max frame payload.
     */
    private suspend fun defineVariables(session: Kwp2000Session): List<Pair<Byte, List<EcuEntry>>> {
        val groups = mutableListOf<Pair<Byte, List<EcuEntry>>>()
        var currentId = ProtocolConstants.KWP_FIRST_RECORD_ID
        val currentPayload = mutableListOf<Byte>()
        val currentEntries = mutableListOf<EcuEntry>()
        var currentByteCount = 0

        // Each variable adds: 3 bytes (address) + 1 byte (size)
        val bytesPerVar = 4
        val maxPayloadPerRecord = 240 // conservative limit

        for (entry in logEntries) {
            if (currentByteCount + bytesPerVar > maxPayloadPerRecord && currentPayload.isNotEmpty()) {
                sendDefineRecord(session, currentId, currentPayload.toByteArray())
                groups.add(currentId to currentEntries.toList())
                currentId = (currentId.toInt() + 1).toByte()
                currentPayload.clear()
                currentEntries.clear()
                currentByteCount = 0
            }

            // Add entry: address (3 bytes big-endian) + size
            val addr = entry.address.toInt()
            currentPayload.add(((addr shr 16) and 0xFF).toByte())
            currentPayload.add(((addr shr 8) and 0xFF).toByte())
            currentPayload.add((addr and 0xFF).toByte())
            currentPayload.add(entry.size.toByte())
            currentEntries.add(entry)
            currentByteCount += bytesPerVar
        }

        if (currentPayload.isNotEmpty()) {
            sendDefineRecord(session, currentId, currentPayload.toByteArray())
            groups.add(currentId to currentEntries.toList())
        }

        return groups
    }

    private suspend fun sendDefineRecord(session: Kwp2000Session, recordId: Byte, payload: ByteArray) {
        val request = ByteArray(3 + payload.size)
        request[0] = ProtocolConstants.KWP_BOSCH_DEFINE_VARIABLES
        request[1] = ProtocolConstants.KWP_DEFINE_BY_MEMORY_ADDRESS
        request[2] = recordId
        payload.copyInto(request, 3)
        session.sendService(request)
    }

    /**
     * Main poll loop: repeatedly reads all defined records and emits samples.
     */
    private suspend fun pollLoop(session: Kwp2000Session) {
        val startTime = System.currentTimeMillis()
        val samplesPerSecond = (cfgFile?.samplesPerSecond ?: config?.samplesPerSecond ?: 20).coerceAtLeast(1)
        val intervalMs = 1000L / samplesPerSecond

        try {
            while (currentCoroutineContext().isActive) {
                val sampleStart = System.currentTimeMillis()
                val rawValues = mutableListOf<Int>()

                // Read each record ID and decode using THAT record's exact entry slice
                for ((recordId, entries) in recordGroups) {
                    val request = byteArrayOf(
                        ProtocolConstants.KWP_BOSCH_READ_VARIABLES,
                        recordId
                    )
                    val response = session.sendService(request)

                    // Response: [0xF8] [recordId] [data...]
                    if (response.size >= 2) {
                        val data = response.copyOfRange(2, response.size)
                        rawValues.addAll(parseRawValues(data, entries))
                    }
                }

                // Convert raw → physical
                val timestamp = (sampleStart - startTime) / 1000.0
                val physicalValues = DoubleArray(logEntries.size + 1)
                physicalValues[0] = timestamp
                for (i in logEntries.indices) {
                    if (i < rawValues.size) {
                        physicalValues[i + 1] = convert(rawValues[i], logEntries[i])
                    }
                }

                val sample = LogSample(timestamp = timestamp, values = physicalValues)
                _session.value?.let { s -> synchronized(s.samples) { s.samples.add(sample) } }
                _samples.tryEmit(sample)

                // Pace to target sample rate
                val elapsed = System.currentTimeMillis() - sampleStart
                if (elapsed < intervalMs) {
                    delay(intervalMs - elapsed)
                }
            }
        } catch (_: CancellationException) {
            // Normal shutdown
        } catch (e: Exception) {
            _status.value = LoggerStatus.ERROR
            _statusMessage.value = "Poll error: ${e.message}"
        }
    }

    /**
     * Parse raw integer values from response data bytes.
     * Uses entry sizes to determine byte grouping.
     */
    private fun parseRawValues(data: ByteArray, entries: List<EcuEntry>): List<Int> {
        val values = mutableListOf<Int>()
        var offset = 0

        for (entry in entries) {
            if (offset >= data.size) break

            val raw = when (entry.size) {
                1 -> {
                    val v = data[offset].toInt() and 0xFF
                    offset++
                    v
                }
                2 -> {
                    if (offset + 1 >= data.size) break
                    val b0 = data[offset].toInt() and 0xFF
                    val b1 = data[offset + 1].toInt() and 0xFF
                    offset += 2
                    if (littleEndian) (b1 shl 8) or b0 else (b0 shl 8) or b1
                }
                4 -> {
                    if (offset + 3 >= data.size) break
                    val b0 = data[offset].toInt() and 0xFF
                    val b1 = data[offset + 1].toInt() and 0xFF
                    val b2 = data[offset + 2].toInt() and 0xFF
                    val b3 = data[offset + 3].toInt() and 0xFF
                    offset += 4
                    if (littleEndian) (b3 shl 24) or (b2 shl 16) or (b1 shl 8) or b0
                    else (b0 shl 24) or (b1 shl 16) or (b2 shl 8) or b3
                }
                else -> {
                    if (entry.size <= 0 || offset + entry.size > data.size) break
                    offset += entry.size
                    0
                }
            }

            // Apply bitmask and normalize single/multi-bit flags by shifting trailing zero bits
            val masked = if (entry.bitmask != 0) {
                val shift = entry.bitmask.countTrailingZeroBits()
                (raw and entry.bitmask) ushr shift
            } else raw
            values.add(masked)
        }

        return values
    }

    private fun cleanup() {
        transport?.close()
        transport = null
        kwpSession = null
    }

    companion object {
        /**
         * Parse target address from connect method string.
         * E.g., "SLOW-0x01" → 1, "SLOW-0x11" → 17
         */
        fun parseTargetAddress(connectMethod: String): Int {
            val match = Regex("""0x([0-9A-Fa-f]+)""").find(connectMethod)
            return match?.groupValues?.get(1)?.toIntOrNull(16) ?: 0x01
        }

        /**
         * Convert raw ECU value to physical value using EcuEntry parameters.
         *
         * Normal:  physical = factor * raw - offset
         * Inverse: physical = factor / (raw - offset)
         */
        fun convert(raw: Int, entry: EcuEntry): Double {
            val v = if (entry.signed == 1) {
                when (entry.size) {
                    1 -> raw.toByte().toDouble()
                    2 -> raw.toShort().toDouble()
                    else -> raw.toDouble()
                }
            } else {
                if (entry.size == 4) raw.toUInt().toDouble() else raw.toDouble()
            }
            return if (entry.inverse == 1) {
                val denom = v - entry.offset
                if (denom == 0.0) 0.0 else entry.factor / denom
            } else {
                entry.factor * v - entry.offset
            }
        }
    }
}
