package ecu.api

import data.logger.LoggerMode

/**
 * Declares which live data-logging protocols/transports this ECU family supports
 * (e.g., ME7/MED9/Motronic K-line KWP2000 & ME7Logger.exe vs MED17 UDS over CAN/PCAN/SLCAN).
 */
interface EcuLoggerAdapter {

    /** Ordered list of live logging modes supported by this ECU family. */
    val supportedModes: List<LoggerMode>

    /** Default logging mode selected when opening the Logger for this ECU family. */
    val defaultMode: LoggerMode
        get() = supportedModes.first()
}

/** Standard K-line / ME7Logger.exe logger adapter (ME7, MED9, Motronic). */
object KlineLoggerAdapter : EcuLoggerAdapter {
    override val supportedModes: List<LoggerMode> = listOf(
        LoggerMode.ME7LOGGER_EXE,
        LoggerMode.NATIVE_KWP2000
    )
}

/** Standard CAN / UDS logger adapter (MED17). */
object UdsCanLoggerAdapter : EcuLoggerAdapter {
    override val supportedModes: List<LoggerMode> = listOf(
        LoggerMode.NATIVE_UDS
    )
}
