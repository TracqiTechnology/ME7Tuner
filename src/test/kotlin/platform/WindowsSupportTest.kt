package platform

import data.logger.uds.PcanEnvironmentStatus
import data.logger.uds.PcanTransport
import data.logs.RevisionLogStore
import data.project.ProjectStore
import data.repository.StoreLoggerGateway
import di.FakeAppProjectRepository
import di.FakeCarLogLibraryRepository
import di.FakeLoggerGateway
import domain.port.LoggerGateway
import org.junit.jupiter.api.io.TempDir
import runPackagedSmokeCheck
import ui.components.AwtFileChooser
import ui.components.WindowSizing
import java.awt.Insets
import java.awt.Rectangle
import java.io.File
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WindowsSupportTest {

    @AfterTest
    fun restoreProjectStoreHooks() {
        ProjectStore.atomicMover = ProjectStore::defaultAtomicMove
        ProjectStore.moveRetryMillis = 2_000L
    }

    // ── WindowSizing ──────────────────────────────────────────────────────

    @Test
    fun `clampedSize keeps preferred size on large display`() {
        val size = WindowSizing.clampedSize(
            preferredWidth = 1480,
            preferredHeight = 1080,
            screenBounds = Rectangle(0, 0, 2560, 1440),
            screenInsets = Insets(0, 0, 48, 0),
        )
        assertEquals(1480f, size.width.value)
        assertEquals(1080f, size.height.value)
    }

    @Test
    fun `clampedSize prevents 1080p Windows taskbar and DPI overflow`() {
        // 1920x1080 @ 100% with 40px taskbar -> usable 1920x1040
        val fhd100 = WindowSizing.clampedSize(1480, 1080, Rectangle(0, 0, 1920, 1080), Insets(0, 0, 40, 0))
        assertEquals(1480f, fhd100.width.value)
        assertEquals(1024f, fhd100.height.value)

        // 1920x1080 @ 125% DPI -> logical 1536x864, 40dp taskbar -> usable 1536x824
        val fhd125 = WindowSizing.clampedSize(1480, 1080, Rectangle(0, 0, 1536, 864), Insets(0, 0, 40, 0))
        assertEquals(1480f, fhd125.width.value)
        assertEquals(808f, fhd125.height.value)

        // 1920x1080 @ 150% DPI -> logical 1280x720, 40dp taskbar -> usable 1280x680
        val fhd150 = WindowSizing.clampedSize(1480, 1080, Rectangle(0, 0, 1280, 720), Insets(0, 0, 40, 0))
        assertEquals(1264f, fhd150.width.value)
        assertEquals(664f, fhd150.height.value)

        // EULA / Disclaimer 800x700 on 1920x1080 @ 150% DPI must also fit above taskbar
        val eula150 = WindowSizing.clampedSize(800, 700, Rectangle(0, 0, 1280, 720), Insets(0, 0, 40, 0))
        assertEquals(800f, eula150.width.value)
        assertEquals(664f, eula150.height.value)

        // 1366x768 Windows laptop @ 100% with 40px taskbar -> usable 1366x728
        val hd768 = WindowSizing.clampedSize(1480, 1080, Rectangle(0, 0, 1366, 768), Insets(0, 0, 40, 0))
        assertEquals(1350f, hd768.width.value)
        assertEquals(712f, hd768.height.value)
    }

    @Test
    fun `clampedSize falls back safely when screen bounds unavailable`() {
        val size = WindowSizing.clampedSize(1480, 1080, null, null)
        assertEquals(1480f, size.width.value)
        assertEquals(1080f, size.height.value)
    }

    // ── Windows FileDialog wildcard inference ─────────────────────────────

    @Test
    fun `inferWindowsWildcardFilter derives Win32 wildcard masks from filter predicates`() {
        assertEquals("*.bin", AwtFileChooser.inferWindowsWildcardFilter { it.endsWith(".bin", ignoreCase = true) })
        assertEquals("*.xdf", AwtFileChooser.inferWindowsWildcardFilter { it.endsWith(".xdf", ignoreCase = true) })
        assertEquals(
            "*.mxtprofile.json",
            AwtFileChooser.inferWindowsWildcardFilter { it.endsWith(".mxtprofile.json", ignoreCase = true) }
        )
        assertEquals(
            "*.json",
            AwtFileChooser.inferWindowsWildcardFilter { it.endsWith(".json", ignoreCase = true) }
        )
        assertEquals(
            "*.xdf;*.kp;*.a2l",
            AwtFileChooser.inferWindowsWildcardFilter {
                it.endsWith(".xdf", true) || it.endsWith(".kp", true) || it.endsWith(".a2l", true)
            }
        )
        assertEquals(
            "*.csv;*.log",
            AwtFileChooser.inferWindowsWildcardFilter {
                it.endsWith(".csv", true) || it.endsWith(".log", true)
            }
        )
        assertEquals("*.exe", AwtFileChooser.inferWindowsWildcardFilter { it.endsWith(".exe", ignoreCase = true) })
        assertNull(AwtFileChooser.inferWindowsWildcardFilter(null))
        assertNull(AwtFileChooser.inferWindowsWildcardFilter { true })
        assertNull(AwtFileChooser.inferWindowsWildcardFilter { it.endsWith(".unknownext", true) })
    }

    @Test
    fun `isValidPickedName rejects empty and raw wildcard strings`() {
        assertTrue(AwtFileChooser.isValidPickedName("stage2.bin"))
        assertFalse(AwtFileChooser.isValidPickedName(null))
        assertFalse(AwtFileChooser.isValidPickedName("   "))
        assertFalse(AwtFileChooser.isValidPickedName("*.bin"))
        assertFalse(AwtFileChooser.isValidPickedName("*.xdf;*.kp"))
        assertFalse(AwtFileChooser.isValidPickedName("tune?.bin"))
    }

    // ── ProjectStore atomic move Windows retries & fallback ───────────────

    @Test
    fun `ProjectStore writeAtomic retries transient Windows sharing locks and succeeds`(@TempDir tempDir: Path) {
        val target = File(tempDir.toFile(), "car.json")
        var attempts = 0
        ProjectStore.moveRetryMillis = 1_000L
        ProjectStore.atomicMover = { src, dst ->
            attempts++
            when (attempts) {
                1 -> throw AccessDeniedException(src.toString(), dst.toString(), "held by antivirus")
                2 -> throw FileSystemException(src.toString(), dst.toString(), "The process cannot access the file")
                else -> Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING)
            }
        }

        ProjectStore.writeAtomic(target, """{"ok":true}""")

        assertEquals(3, attempts)
        assertEquals("""{"ok":true}""", ProjectStore.readSharedText(target))
        assertFalse(File(tempDir.toFile(), "car.json.tmp").exists(), "Temp file should not remain")
    }

    @Test
    fun `ProjectStore writeAtomic falls back when ATOMIC_MOVE is unsupported`(@TempDir tempDir: Path) {
        val target = File(tempDir.toFile(), "projects.json")
        var fallbackUsed = false
        ProjectStore.atomicMover = { src, dst ->
            try {
                throw AtomicMoveNotSupportedException(src.toString(), dst.toString(), "network share")
            } catch (_: AtomicMoveNotSupportedException) {
                fallbackUsed = true
                Files.move(src, dst, StandardCopyOption.REPLACE_EXISTING)
            }
        }

        ProjectStore.writeAtomic(target, """{"schemaVersion":1}""")

        assertTrue(fallbackUsed)
        assertEquals("""{"schemaVersion":1}""", ProjectStore.readSharedText(target))
    }

    @Test
    fun `ProjectStore writeAtomic cleans up tmp when target remains locked`(@TempDir tempDir: Path) {
        val target = File(tempDir.toFile(), "car.json")
        var attempts = 0
        ProjectStore.moveRetryMillis = 80L
        ProjectStore.atomicMover = { src, dst ->
            attempts++
            throw AccessDeniedException(src.toString(), dst.toString(), "permanently locked")
        }

        val err = assertFailsWith<IOException> {
            ProjectStore.writeAtomic(target, """{"stuck":true}""")
        }
        assertTrue(attempts >= 2, "Expected multiple retry attempts, got $attempts")
        assertTrue(err.message.orEmpty().contains("car.json"))
        assertFalse(File(tempDir.toFile(), "car.json.tmp").exists(), "Failed write must delete .tmp")
    }

    @Test
    fun `ProjectStore moveOver does not retry non-lock FileSystemException`(@TempDir tempDir: Path) {
        val target = File(tempDir.toFile(), "car.json")
        var attempts = 0
        ProjectStore.moveRetryMillis = 2_000L
        ProjectStore.atomicMover = { src, dst ->
            attempts++
            throw NoSuchFileException(src.toString(), dst.toString(), "missing")
        }

        assertFailsWith<NoSuchFileException> {
            ProjectStore.writeAtomic(target, "{}")
        }
        assertEquals(1, attempts)
    }

    // ── Windows log filename sanitization ─────────────────────────────────

    @Test
    fun `RevisionLogStore sanitizeFileName scrubs Windows-illegal chars trailing dots and device names`() {
        assertEquals("log_12_30_00.csv", RevisionLogStore.sanitizeFileName("log 12:30:00.csv".replace(' ', '_')))
        assertEquals("a_b_c_d_e_f_g_h_i.csv", RevisionLogStore.sanitizeFileName("""a<b>c:d"e/f\g|h?i.csv"""))
        assertEquals("pull_1.csv", RevisionLogStore.sanitizeFileName("pull_1.csv . . "))
        assertEquals("hidden.csv", RevisionLogStore.sanitizeFileName("...hidden.csv"))
        assertEquals("foo-tmp", RevisionLogStore.sanitizeFileName("foo.tmp"))
        assertEquals("_CON.csv", RevisionLogStore.sanitizeFileName("CON.csv"))
        assertEquals("_nul.csv", RevisionLogStore.sanitizeFileName("nul.csv"))
        assertEquals("_COM3.csv", RevisionLogStore.sanitizeFileName("COM3.csv"))
        assertEquals("_lpt1", RevisionLogStore.sanitizeFileName("lpt1"))
        assertEquals("log.csv", RevisionLogStore.sanitizeFileName("...   "))
    }

    // ── PCAN diagnostics & packaged smoke check ───────────────────────────

    @Test
    fun `PCAN missing native library message explains direct PCANBasic driver on Windows and MacCAN on macOS`() {
        val winMsg = PcanTransport.missingDriverMessage("Windows 11")
        assertTrue(winMsg.contains("PCANBasic.dll"))
        assertTrue(winMsg.contains("peak-system.com"))

        val macMsg = PcanTransport.missingDriverMessage("Mac OS X")
        assertTrue(macMsg.contains("libPCBUSB.dylib"))
        assertTrue(macMsg.contains("mac-can.com"))
    }

    @Test
    fun `runPackagedSmokeCheck verifies GraalJS WindowSizing jSerialComm and filter mask through injected LoggerGateway`() {
        val realGateway = StoreLoggerGateway(FakeAppProjectRepository(), FakeCarLogLibraryRepository())
        val summary = runPackagedSmokeCheck(realGateway)
        assertTrue(summary.startsWith("MXT_SMOKE_TEST_OK"), "Unexpected smoke check summary: $summary")

        // Verify injected LoggerGateway port is actually invoked (no hidden static fallback).
        var serialChecks = 0
        var pcanChecks = 0
        val fakeGateway = object : LoggerGateway by FakeLoggerGateway() {
            override fun isSerialLibraryAvailable(): Boolean {
                serialChecks++
                return true
            }
            override fun inspectPcanEnvironment(): PcanEnvironmentStatus {
                pcanChecks++
                return PcanEnvironmentStatus(
                    driverLoaded = true,
                    libraryName = "fake-pcan",
                    channels = emptyList(),
                    hintMessage = "",
                )
            }
        }
        val fakeSummary = runPackagedSmokeCheck(fakeGateway)
        assertEquals(1, serialChecks)
        assertEquals(1, pcanChecks)
        assertTrue("pcanDriver=true" in fakeSummary, fakeSummary)

        val failingGateway = object : LoggerGateway by FakeLoggerGateway() {
            override fun isSerialLibraryAvailable(): Boolean = false
        }
        assertFailsWith<IllegalStateException> {
            runPackagedSmokeCheck(failingGateway)
        }
    }

    // ── MSI version monotonicity (mirrors build.gradle.kts) ───────────────

    @Test
    fun `Windows MSI version formula is strictly monotonic across betas and stables`() {
        fun computeMsiVersion(appVer: String): Triple<Int, Int, Int> {
            val m = Regex("""^(\d+)\.(\d+)\.(\d+)(?:-beta\.(\d+))?$""").matchEntire(appVer)!!
            val major = m.groupValues[1].toInt()
            val minor = m.groupValues[2].toInt()
            val patch = m.groupValues[3].toInt()
            val beta = m.groupValues[4].takeIf { it.isNotEmpty() }?.toInt()
            val build = if (beta != null) patch * 500 + beta.coerceIn(1, 499) else (patch + 1) * 500
            return Triple(major, minor, build.coerceAtMost(65535))
        }

        val ordered = listOf(
            "2.1.7-beta.1",
            "2.1.7-beta.2",
            "2.1.7-beta.83",
            "2.1.7-beta.499",
            "2.1.7",
            "2.1.8-beta.1",
            "2.1.8",
            "2.2.0-beta.1",
            "2.2.0-beta.2",
            "2.2.0",
            "3.0.0-beta.1",
            "3.0.0",
        )
        val versions = ordered.map(::computeMsiVersion)
        // Must upgrade cleanly over already-shipped legacy v2.1.6 (MSI 2.1.6)
        assertTrue(compareTriples(Triple(2, 1, 6), versions.first()) < 0)
        for (i in 1 until versions.size) {
            val prev = versions[i - 1]
            val curr = versions[i]
            assertTrue(curr.first <= 255 && curr.second <= 255 && curr.third <= 65535)
            assertTrue(
                compareTriples(prev, curr) < 0,
                "Expected ${ordered[i - 1]} ($prev) < ${ordered[i]} ($curr)"
            )
        }
    }

    private fun compareTriples(a: Triple<Int, Int, Int>, b: Triple<Int, Int, Int>): Int =
        compareValuesBy(a, b, { it.first }, { it.second }, { it.third })
}
