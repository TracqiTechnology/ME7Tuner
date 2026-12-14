package di

import domain.port.DispatcherProvider
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers

/**
 * Desktop UI [DispatcherProvider] using Swing's EDT dispatcher when available, falling back
 * cleanly to [Dispatchers.Default] in headless CLI/MCP/unit-test environments.
 */
object SwingDispatcherProvider : DispatcherProvider {
    override val main: CoroutineDispatcher
        get() = runCatching { Dispatchers.Main.immediate }.getOrElse { Dispatchers.Default }
    override val io: CoroutineDispatcher
        get() = Dispatchers.IO
    override val default: CoroutineDispatcher
        get() = Dispatchers.Default
}
