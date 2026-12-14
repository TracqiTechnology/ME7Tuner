package data.logger.kwp2000

import data.logger.protocol.NegativeResponseCode
import data.logger.protocol.ProtocolConstants
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * KWP2000 session layer.
 *
 * Manages:
 * - StartDiagnosticSession / StopDiagnosticSession
 * - Mutex-serialized TesterPresent keepalive
 * - Negative response handling (retry on busy, loop on repeated responsePending)
 */
class Kwp2000Session(
    private val transport: KLineTransport,
    private val keepaliveIntervalMs: Long = 2000L
) {
    private val ioMutex = Mutex()
    private var keepaliveScope: CoroutineScope? = null
    private var keepaliveJob: Job? = null
    @Volatile private var lastActivityMs: Long = 0L
    @Volatile private var _isActive = false
    val isActive: Boolean get() = _isActive

    /**
     * Start a diagnostic session (service 0x10, sub-function 0x89).
     *
     * When [baudRate] is non-null and differs from the 10400 baud init speed, appends the Bosch
     * ME7 KWP2000 baud-rate identifier byte (`[0x10, 0x89, baudCode]`) at 10400 baud and switches
     * the host serial port only AFTER the ECU sends a positive `0x50` response.
     */
    suspend fun startSession(baudRate: Int? = null) {
        val targetBaud = baudRate?.takeIf { it > 0 && it != 10400 }
        val baudCode = if (targetBaud != null) {
            ProtocolConstants.kwp2000BaudRateCode(targetBaud)
                ?: throw Kwp2000Exception(
                    "Unsupported KWP2000 baud rate: $targetBaud (supported: 9600, 10400, 14400, 19200, 38400, 56000, 57600, 76800, 124800, 125000)"
                )
        } else {
            null
        }

        val request = if (baudCode != null) {
            byteArrayOf(
                ProtocolConstants.KWP_START_DIAGNOSTIC_SESSION,
                ProtocolConstants.KWP_SESSION_DIAGNOSTIC,
                baudCode
            )
        } else {
            byteArrayOf(
                ProtocolConstants.KWP_START_DIAGNOSTIC_SESSION,
                ProtocolConstants.KWP_SESSION_DIAGNOSTIC
            )
        }
        val response = sendWithRetry(request)

        // Positive response: 0x50, 0x89 (optionally echoed baudCode)
        if (response.isEmpty() || response[0] != (ProtocolConstants.KWP_START_DIAGNOSTIC_SESSION.toInt() + ProtocolConstants.POSITIVE_RESPONSE_OFFSET).toByte()) {
            throw Kwp2000Exception("Unexpected session response: ${if (response.isNotEmpty()) "0x${String.format(java.util.Locale.ROOT, "%02X", response[0])}" else "empty"}")
        }

        if (targetBaud != null) {
            transport.switchBaudRate(targetBaud)
        }

        _isActive = true
        startKeepalive()
    }

    /**
     * Stop the diagnostic session.
     */
    suspend fun stopSession() {
        stopKeepalive()

        if (_isActive) {
            try {
                val request = byteArrayOf(ProtocolConstants.KWP_STOP_DIAGNOSTIC_SESSION)
                sendWithRetry(request)
            } catch (_: Exception) {
                // Best effort
            }
            _isActive = false
        }
    }

    /**
     * Send a KWP2000 service request and receive the response.
     * Handles negative responses: retry on busy, wait on responsePending.
     */
    suspend fun sendService(request: ByteArray): ByteArray = sendWithRetry(request)

    private suspend fun sendWithRetry(request: ByteArray, maxRetries: Int = 3): ByteArray = ioMutex.withLock {
        var retries = 0
        var finalResponse: ByteArray
        while (true) {
            delay(ProtocolConstants.KWP_P3_MIN_MS)
            transport.sendFrame(request)
            var response = transport.receiveFrame(ProtocolConstants.KWP_P2_MAX_MS * 10)
            lastActivityMs = System.currentTimeMillis()

            // Loop while ECU responds with NRC 0x78 (RESPONSE_PENDING)
            var pendingCount = 0
            while (response.size >= 3 &&
                response[0] == ProtocolConstants.KWP_NEGATIVE_RESPONSE &&
                NegativeResponseCode.fromCode(response[2].toInt() and 0xFF) == NegativeResponseCode.RESPONSE_PENDING
            ) {
                pendingCount++
                if (pendingCount > 10) throw Kwp2000Exception("ECU exceeded maximum ResponsePending frames")
                response = transport.receiveFrame(ProtocolConstants.UDS_P2_STAR_MS)
                lastActivityMs = System.currentTimeMillis()
            }

            // Validate final response for negative response codes
            if (response.isNotEmpty() && response[0] == ProtocolConstants.KWP_NEGATIVE_RESPONSE) {
                if (response.size >= 3) {
                    val nrc = response[2].toInt() and 0xFF
                    when (NegativeResponseCode.fromCode(nrc)) {
                        NegativeResponseCode.BUSY_REPEAT_REQUEST -> {
                            retries++
                            if (retries > maxRetries) {
                                throw Kwp2000Exception("ECU busy after $maxRetries retries")
                            }
                            delay(100)
                            continue
                        }
                        else -> {
                            val code = NegativeResponseCode.fromCode(nrc)
                            throw Kwp2000Exception(
                                "Negative response: ${code?.description ?: "unknown"} (0x${String.format(java.util.Locale.ROOT, "%02X", nrc)})"
                            )
                        }
                    }
                }
                throw Kwp2000Exception("Malformed negative response")
            }

            finalResponse = response
            break
        }
        finalResponse
    }

    private fun startKeepalive() {
        stopKeepalive()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        keepaliveScope = scope
        keepaliveJob = scope.launch {
            while (isActive && _isActive) {
                delay(keepaliveIntervalMs)
                if (System.currentTimeMillis() - lastActivityMs < keepaliveIntervalMs) continue
                try {
                    ioMutex.withLock {
                        if (!_isActive) return@withLock
                        transport.sendFrame(byteArrayOf(ProtocolConstants.KWP_TESTER_PRESENT))
                        transport.receiveFrame(ProtocolConstants.KWP_P2_MAX_MS * 5)
                        lastActivityMs = System.currentTimeMillis()
                    }
                } catch (_: Exception) {
                    // Keepalive failure — session may have expired
                }
            }
        }
    }

    private fun stopKeepalive() {
        keepaliveJob?.cancel()
        keepaliveJob = null
        keepaliveScope?.cancel()
        keepaliveScope = null
    }
}

class Kwp2000Exception(message: String, cause: Throwable? = null) : Exception(message, cause)
