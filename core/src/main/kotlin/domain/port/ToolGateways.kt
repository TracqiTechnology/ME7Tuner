package domain.port

import data.generator.A2lToXdfGenerator
import data.model.EcuPlatform
import data.parser.a2l.A2lParser
import data.parser.a2l.EcuEntry
import data.parser.xdf.TableDefinition
import data.sniffer.RamSnifferEngine
import data.sniffer.SignatureDatabase
import data.sniffer.SniffResult
import data.sniffer.SnifferState
import data.writer.EcuWriter
import kotlinx.coroutines.flow.StateFlow
import java.io.File

/** Domain port for standalone A2L -> ECU and A2L -> XDF utility screens. */
interface A2lToolsGateway {
    data class A2lEcuBuildResult(
        val compuMethodCount: Int,
        val measurementCount: Int,
        val entries: List<EcuEntry>,
    )

    fun parseA2lForEcu(file: File): A2lEcuBuildResult

    fun writeEcuAndDefaultCfgs(
        entries: List<EcuEntry>,
        ecuFile: File,
        partNumber: String,
        swNumber: String,
        engineId: String,
    ): Triple<File, File, Pair<Int, Int>>

    fun generateXdf(tableDefinitions: List<TableDefinition>, title: String): String
}

class DefaultA2lToolsGateway : A2lToolsGateway {
    override fun parseA2lForEcu(file: File): A2lToolsGateway.A2lEcuBuildResult {
        val parseResult = A2lParser.parse(file)
        val entries = A2lParser.buildEcuEntries(parseResult.measurements, parseResult.compuMethods)
        return A2lToolsGateway.A2lEcuBuildResult(
            compuMethodCount = parseResult.compuMethods.size,
            measurementCount = parseResult.measurements.size,
            entries = entries,
        )
    }

    override fun writeEcuAndDefaultCfgs(
        entries: List<EcuEntry>,
        ecuFile: File,
        partNumber: String,
        swNumber: String,
        engineId: String,
    ): Triple<File, File, Pair<Int, Int>> {
        EcuWriter.writeEcuFile(
            entries,
            ecuFile,
            partNumber = partNumber,
            swNumber = swNumber,
            engineId = engineId,
        )
        val baseName = ecuFile.nameWithoutExtension
        val ecuFilename = ecuFile.name
        val cfgBasic = File(ecuFile.parentFile, "${baseName}_basic.cfg")
        EcuWriter.writeCfgFile(
            cfgBasic,
            ecuFilename,
            EcuWriter.BASIC_VARIABLES,
            description = "Basic tuning log config",
        )
        val cfgLdrpid = File(ecuFile.parentFile, "${baseName}_ldrpid.cfg")
        EcuWriter.writeCfgFile(
            cfgLdrpid,
            ecuFilename,
            EcuWriter.LDRPID_VARIABLES,
            description = "LDRPID/boost tuning log config",
        )
        return Triple(cfgBasic, cfgLdrpid, EcuWriter.BASIC_VARIABLES.size to EcuWriter.LDRPID_VARIABLES.size)
    }

    override fun generateXdf(tableDefinitions: List<TableDefinition>, title: String): String =
        A2lToXdfGenerator.generate(tableDefinitions = tableDefinitions, title = title)
}

/** Domain port for the RAM Address Sniffer utility screen. */
interface RamSnifferGateway {
    val state: StateFlow<SnifferState>

    suspend fun buildFromDamos(ref: File, bin: File, platform: EcuPlatform): SignatureDatabase
    suspend fun buildFromEcu(ref: File, bin: File, platform: EcuPlatform): SignatureDatabase
    suspend fun buildFromA2l(ref: File, bin: File, platform: EcuPlatform): SignatureDatabase
    suspend fun sniff(targetBin: File, db: SignatureDatabase): List<SniffResult>
    fun exportToEcuAndCfg(
        results: List<SniffResult>,
        db: SignatureDatabase,
        ecuFile: File,
        partNumber: String,
        swNumber: String,
        engineId: String,
    ): Pair<Int, File>
}

class DefaultRamSnifferGateway(
    private val engine: RamSnifferEngine = RamSnifferEngine(),
) : RamSnifferGateway {
    override val state: StateFlow<SnifferState> get() = engine.state

    override suspend fun buildFromDamos(ref: File, bin: File, platform: EcuPlatform): SignatureDatabase =
        engine.buildFromDamos(ref, bin, platform)

    override suspend fun buildFromEcu(ref: File, bin: File, platform: EcuPlatform): SignatureDatabase =
        engine.buildFromEcu(ref, bin, platform)

    override suspend fun buildFromA2l(ref: File, bin: File, platform: EcuPlatform): SignatureDatabase =
        engine.buildFromA2l(ref, bin, platform)

    override suspend fun sniff(targetBin: File, db: SignatureDatabase): List<SniffResult> =
        engine.sniff(targetBin, db)

    override fun exportToEcuAndCfg(
        results: List<SniffResult>,
        db: SignatureDatabase,
        ecuFile: File,
        partNumber: String,
        swNumber: String,
        engineId: String,
    ): Pair<Int, File> {
        val ecuEntries = engine.exportToEcuEntries(results, db)
        EcuWriter.writeEcuFile(
            ecuEntries,
            ecuFile,
            partNumber = partNumber,
            swNumber = swNumber,
            engineId = engineId,
        )
        val cfgBasic = File(ecuFile.parentFile, "${ecuFile.nameWithoutExtension}_basic.cfg")
        EcuWriter.writeCfgFile(
            cfgBasic,
            ecuFile.name,
            EcuWriter.BASIC_VARIABLES,
            description = "Sniffed basic log config",
        )
        return ecuEntries.size to cfgBasic
    }
}
