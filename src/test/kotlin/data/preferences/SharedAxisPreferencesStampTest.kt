package data.preferences

import data.adapter.FileBinWriteGateway
import data.model.EcuPlatform
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.repository.CarSharedAxisWorkspace
import di.FakeCalibrationRepository
import domain.math.map.Map3d
import domain.port.CalibrationMapSlot
import domain.port.CalibrationState
import domain.port.SharedWorkspaceValue
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Bug #13: [CarSharedAxisWorkspace] must let MxT's own committed writes advance
 * the freshness stamp (rebase) instead of dropping the workspace, while still
 * dropping values when the BIN changes outside MxT or the KFMIOP map changes.
 */
class SharedAxisPreferencesStampTest {

    private lateinit var bin: File
    private lateinit var calibration: FakeCalibrationRepository
    private lateinit var workspace: CarSharedAxisWorkspace
    private var currentPlatform: EcuPlatform = EcuPlatform.ME7
    private val tmpFiles = mutableListOf<File>()

    private fun table(name: String): TableDefinition {
        val z = AxisDefinition(name, 0, 0x100, 4, 16, 2, 2, "%", "X", "X", emptyList())
        return TableDefinition(name, "test table", null, null, z)
    }

    private fun map(): Map3d = Map3d(
        arrayOf(1.0, 2.0), arrayOf(10.0, 20.0),
        arrayOf(arrayOf(1.5, 2.5), arrayOf(3.5, 4.5))
    )

    private fun commitOf(
        file: File,
        preLen: Long,
        preMod: Long,
        postLen: Long = file.length(),
        postMod: Long = file.lastModified(),
    ): FileBinWriteGateway.WriteCommitStamp =
        FileBinWriteGateway.WriteCommitStamp(file, preLen, preMod, postLen, postMod)

    private fun calculated(): SharedWorkspaceValue<Map3d> =
        runBlocking { workspace.kfmiopCalculatedMap.first() }

    private fun yAxis(): Array<Double>? =
        runBlocking { workspace.kfmiopEditedYAxis.first() }

    /** Changes the BIN on disk the way an external editor would. */
    private fun modifyExternally(file: File) {
        file.writeBytes(ByteArray(file.length().toInt()) { 7 })
        // Guard against same-millisecond timestamps.
        file.setLastModified(file.lastModified() + 5_000)
    }

    @BeforeTest
    fun setUp() {
        currentPlatform = EcuPlatform.ME7
        bin = File.createTempFile("stamp_test_", ".bin").also { tmpFiles.add(it) }
        bin.writeBytes(ByteArray(0x200))
        val kfmiop = table("KFMIOP")
        val other = table("OTHER")
        calibration = FakeCalibrationRepository(
            initialState = CalibrationState(
                tables = listOf(kfmiop to map(), other to map()),
                tableDefinitions = listOf(kfmiop, other),
                binFile = bin,
                mapSource = bin,
            ),
        ).also { it.assignSlot(CalibrationMapSlot.KFMIOP, kfmiop to map()) }
        workspace = CarSharedAxisWorkspace(
            calibration = calibration,
            platformProvider = { currentPlatform },
        )
    }

    @AfterTest
    fun tearDown() {
        workspace.close()
        tmpFiles.forEach { it.delete() }
    }

    @Test
    fun `value survives an MxT-committed write via rebase`() {
        workspace.setKfmiopCalculatedMap(map())
        workspace.setKfmiopEditedYAxis(arrayOf(1000.0, 2000.0))
        val preLen = bin.length()
        val preMod = bin.lastModified()
        modifyExternally(bin)                     // stands in for the committed write
        workspace.onBinWriteCommitted(commitOf(bin, preLen, preMod))

        val result = calculated()
        assertIs<SharedWorkspaceValue.Available<Map3d>>(result, "calculated map must survive MxT's own write")
        assertEquals(1.5, result.value.zAxis[0][0])
        assertEquals(listOf(1000.0, 2000.0), yAxis()?.toList(), "edited axis must survive too")
    }

    @Test
    fun `rebase chains across two consecutive commits`() {
        workspace.setKfmiopCalculatedMap(map())
        repeat(2) {
            val preLen = bin.length()
            val preMod = bin.lastModified()
            modifyExternally(bin)
            workspace.onBinWriteCommitted(commitOf(bin, preLen, preMod))
        }
        assertIs<SharedWorkspaceValue.Available<Map3d>>(calculated(), "value must survive chained commits")
    }

    @Test
    fun `rebase is refused when the pre-stamp does not match`() {
        workspace.setKfmiopCalculatedMap(map())
        modifyExternally(bin)                     // external edit BEFORE the write
        val stalePreLen = bin.length()            // != stored stamp
        val stalePreMod = bin.lastModified()
        modifyExternally(bin)
        workspace.onBinWriteCommitted(commitOf(bin, stalePreLen, stalePreMod))

        val result = calculated()
        assertIs<SharedWorkspaceValue.Dropped>(result)
        assertEquals("the BIN was modified outside MxT", result.reason)
    }

    @Test
    fun `rebase ignores a write to a different file`() {
        workspace.setKfmiopCalculatedMap(map())
        val other = File.createTempFile("stamp_other_", ".bin").also { tmpFiles.add(it) }
        other.writeBytes(ByteArray(0x200))
        val otherPreLen = other.length()
        val otherPreMod = other.lastModified()
        modifyExternally(bin)                     // our BIN changed without a matching commit
        workspace.onBinWriteCommitted(commitOf(other, otherPreLen, otherPreMod))

        val result = calculated()
        assertIs<SharedWorkspaceValue.Dropped>(result)
        assertEquals("the BIN was modified outside MxT", result.reason)
    }

    @Test
    fun `external modification drops the value with a reason`() {
        workspace.setKfmiopCalculatedMap(map())
        modifyExternally(bin)
        val result = calculated()
        assertIs<SharedWorkspaceValue.Dropped>(result)
        assertEquals("the BIN was modified outside MxT", result.reason)
    }

    @Test
    fun `selecting a different KFMIOP map drops the value with a reason`() {
        workspace.setKfmiopCalculatedMap(map())
        calibration.selectMap(CalibrationMapSlot.KFMIOP, table("OTHER"))
        val result = calculated()
        assertIs<SharedWorkspaceValue.Dropped>(result)
        assertEquals("a different KFMIOP map is selected", result.reason)
    }

    // Bug #13 (expected behaviour 2): clear() / BIN switch leaves a Dropped
    // tombstone carrying the capture identity so the reason stays visible.
    @Test
    fun `loading a different BIN leaves a Dropped tombstone with the reason`() {
        workspace.setKfmiopCalculatedMap(map())
        val other = File.createTempFile("stamp_other_bin_", ".bin").also { tmpFiles.add(it) }
        other.writeBytes(ByteArray(0x200))
        calibration.updateState { it.copy(binFile = other, mapSource = other) }

        val result = calculated()
        assertIs<SharedWorkspaceValue.Dropped>(result)
        assertEquals("a different BIN file is loaded", result.reason)
        assertNull(yAxis(), "axis flows must not serve a tombstoned value")

        // A new emission against the new BIN replaces the tombstone.
        workspace.setKfmiopCalculatedMap(map())
        assertIs<SharedWorkspaceValue.Available<Map3d>>(calculated())
    }

    @Test
    fun `changing the ECU platform leaves a Dropped tombstone with the reason`() {
        workspace.setKfmiopCalculatedMap(map())
        currentPlatform = EcuPlatform.MED17
        workspace.clear()

        val result = calculated()
        assertIs<SharedWorkspaceValue.Dropped>(result)
        assertEquals("a different ECU platform is selected", result.reason)
    }

    @Test
    fun `a tombstone is never rebased by a committed write`() {
        workspace.setKfmiopCalculatedMap(map())
        workspace.clear()
        val preLen = bin.length()
        val preMod = bin.lastModified()
        modifyExternally(bin)
        workspace.onBinWriteCommitted(commitOf(bin, preLen, preMod))
        assertIs<SharedWorkspaceValue.Dropped>(calculated())
    }

    @Test
    fun `reset results in Empty`() {
        workspace.setKfmiopCalculatedMap(map())
        workspace.clear()                         // tombstone first…
        workspace.reset()                         // …explicit reset discards it
        assertEquals(SharedWorkspaceValue.Empty, calculated())
    }

    @Test
    fun `axis flows return null in every non-Available state`() {
        workspace.setKfmiopEditedYAxis(arrayOf(1000.0))
        modifyExternally(bin)                     // stamp mismatch
        assertNull(yAxis(), "axis flow must be null when the stored stamp is stale")

        workspace.clear()
        assertNull(yAxis(), "axis flow must be null after clear")
    }

    @Test
    fun `new emission replaces a Dropped tombstone`() {
        workspace.setKfmiopCalculatedMap(map())
        modifyExternally(bin)
        assertIs<SharedWorkspaceValue.Dropped>(calculated())
        workspace.setKfmiopCalculatedMap(map())   // recalculated against new bytes
        assertIs<SharedWorkspaceValue.Available<Map3d>>(calculated())
    }

    @Test
    fun `rebase with an empty workspace is a no-op`() {
        workspace.reset()
        val preLen = bin.length()
        val preMod = bin.lastModified()
        modifyExternally(bin)
        workspace.onBinWriteCommitted(commitOf(bin, preLen, preMod))
        assertEquals(SharedWorkspaceValue.Empty, calculated())
        assertTrue(yAxis() == null)
    }
}
