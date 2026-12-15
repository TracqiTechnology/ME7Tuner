package domain.model.optimizer

import data.contract.Me7LogFileContract
import data.model.EcuPlatform
import data.parser.me7log.Me7LogParser
import java.io.File
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The VE card names the load column the simulator read. A 551M log with both rl and rl_w is read
 * from rl (OptimizerCalculator.actualLoad); the chart's logged series and the finding say so.
 *
 * Raw log, read with awk, never through MxT: the first WOT row (wdkba >= 80) of
 * log_typical_20180722_131032.csv has rpm 1880, rl 60, rl_w 60.1875.
 */
class SignalChainVeSignalTest {

    private val log = File("example/me7/logs/me7/log_typical_20180722_131032.csv")

    @BeforeTest
    fun setUp() {
        assertTrue(log.exists(), "Log fixture not found at ${log.absolutePath}")
    }

    @Test
    fun `VE chart and finding name rl when the log has rl, with the value the simulator read`() {
        val data: Map<Me7LogFileContract.Header, List<Double>> =
            Me7LogParser().parseLogFile(Me7LogParser.LogType.OPTIMIZER, log)
        val result = OptimizerCalculator.analyze(values = data, kfldrlMap = null, kfldimxMap = null, kfpbrkMap = null)
        val first = result.wotEntries.first()
        assertEquals(1880.0, first.rpm, 1e-9)
        assertEquals(60.0, first.actualLoad, 1e-9)
        assertEquals(60.1875, first.engineLoadRlW, 1e-9)

        val outcome = SignalChain.build(result, EcuPlatform.ME7)
        assertIs<SignalChain.Outcome.Ready>(outcome)
        val ve = outcome.chain.links.single { it.id == SignalChain.LinkId.VE }
        val logged = ve.series.single { it.name.endsWith("(logged)") }
        assertEquals("rl (logged)", logged.name)
        assertEquals(1880.0, logged.points.first().first, 1e-9)
        assertEquals(60.0, logged.points.first().second, 1e-9)
        assertTrue("logged rl more than 3 %" in ve.finding || ve.finding.startsWith("No WOT row has a VE"), ve.finding)
        assertTrue("rl_w" !in ve.finding, ve.finding)
    }
}
