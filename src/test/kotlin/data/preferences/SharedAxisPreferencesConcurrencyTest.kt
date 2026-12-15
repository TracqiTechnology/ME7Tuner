package data.preferences

import data.adapter.FileBinWriteGateway
import data.model.EcuPlatform
import data.repository.CarSharedAxisWorkspace
import di.FakeCalibrationRepository
import domain.port.CalibrationState
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Bug #13 guard: [CarSharedAxisWorkspace.onBinWriteCommitted] (run on whatever thread
 * wrote) reads each stored value and re-emits it with an advanced stamp. If a screen
 * publishes a newer value between that read and that emit, the rebase must never
 * resurrect the older value over it. Same race class as bug #7.
 *
 * 8 threads: one publishes 1..[VALUES] through `set…` while seven run the
 * commit/rebase back to back. After every trial the newest value must be the
 * one served.
 */
class SharedAxisPreferencesConcurrencyTest {

    private companion object {
        const val TRIALS = 300
        const val VALUES = 400
        const val REBASE_THREADS = 7
    }

    private lateinit var bin: File
    private lateinit var workspace: CarSharedAxisWorkspace

    @BeforeTest
    fun setUp() {
        bin = File.createTempFile("shared_axis_race_", ".bin")
        bin.writeBytes(ByteArray(0x200))
        val calibration = FakeCalibrationRepository(
            initialState = CalibrationState(binFile = bin, mapSource = bin),
        )
        workspace = CarSharedAxisWorkspace(
            calibration = calibration,
            platform = EcuPlatform.ME7,
        )
        workspace.reset()
    }

    @AfterTest
    fun tearDown() {
        workspace.close()
        bin.delete()
    }

    @Test
    fun concurrentCommitNeverResurrectsAnOlderValueOverTheNewest() {
        // A commit whose pre- and post-stamp are both the current stamp: every
        // rebase is a pure read-modify-write of the stored value.
        val stamp = FileBinWriteGateway.WriteCommitStamp(
            file = bin,
            preLength = bin.length(),
            preModified = bin.lastModified(),
            postLength = bin.length(),
            postModified = bin.lastModified(),
        )
        val lost = mutableListOf<String>()

        repeat(TRIALS) { trial ->
            workspace.reset()
            val done = AtomicBoolean(false)
            val start = CountDownLatch(1)
            val rebasers = List(REBASE_THREADS) {
                thread(name = "rebase-$it") {
                    start.await()
                    while (!done.get()) workspace.onBinWriteCommitted(stamp)
                }
            }
            val setter = thread(name = "set") {
                start.await()
                for (v in 1..VALUES) workspace.setKfmiopEditedYAxis(arrayOf(v.toDouble()))
                done.set(true)
            }
            start.countDown()
            setter.join()
            rebasers.forEach { it.join() }

            val served = runBlocking { workspace.kfmiopEditedYAxis.first() }?.single()
            if (served != VALUES.toDouble()) lost += "trial $trial served $served"
        }

        assertEquals(
            emptyList(), lost,
            "a concurrent commit re-emitted an older value over the newest ($VALUES) in ${lost.size}/$TRIALS trials"
        )
    }
}
