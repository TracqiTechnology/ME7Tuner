package agent

import data.project.ProjectStore
import java.io.File

/**
 * Dedicated headless MCP entrypoint for `./gradlew -q --console=plain mcp`.
 *
 * Optional arguments:
 * - `--store=/path/to/store` — override the default local MxT project store directory.
 */
fun main(args: Array<String>) {
    System.setProperty("java.awt.headless", "true")
    val storePath = args.firstOrNull { it.startsWith("--store=") }?.substringAfter("=")
    val storeDir = if (!storePath.isNullOrBlank()) File(storePath) else ProjectStore.appDataDir()
    MxTAgentEngine(storeDir).use { engine ->
        MxTMcpServer.runProcessStdio(engine)
    }
}
