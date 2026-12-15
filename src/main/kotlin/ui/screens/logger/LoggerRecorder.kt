package ui.screens.logger

import data.logger.LoggerManager
import di.MxTKoin
import domain.port.RecordingCoordinator

/**
 * Temporary test-compatibility shims delegating to the process-default Koin [RecordingCoordinator].
 * Production UI uses [RecordingCoordinator] directly from Koin. Deleted in Slice B6 once tests
 * and ScreenshotHarness migrate to store-backed Koin containers.
 */
internal object LoggerHolder {
    private fun coordinator(): RecordingCoordinator = MxTKoin.defaultKoin.get()

    fun get(key: String, create: () -> LoggerManager): LoggerManager =
        coordinator().getOrCreateLogger(key, create)

    fun all(): List<LoggerManager> = coordinator().allLoggers()

    fun clear() = coordinator().clearLoggers()
}

internal object LoggerRecorder {
    private fun coordinator(): RecordingCoordinator = MxTKoin.defaultKoin.get()

    fun reset() = coordinator().reset()
}
