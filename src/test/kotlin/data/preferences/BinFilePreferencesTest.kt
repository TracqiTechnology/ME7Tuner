package data.preferences

import data.model.EcuPlatform
import data.project.ProjectStore
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import support.TestCarFixture
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.prefs.Preferences

private fun isolatedPrefsNode(prefix: String): Preferences =
    Preferences.userRoot().node("com/tracqi/mxt/test_${prefix}_${UUID.randomUUID().toString().replace("-", "")}")

private fun removeNodeQuietly(node: Preferences) {
    runCatching { node.removeNode() }
}

class BinFilePreferencesTest {
    private lateinit var root: File
    private lateinit var fixture: TestCarFixture
    private lateinit var tempFiles: MutableList<File>

    @BeforeEach
    fun setUp() {
        root = Files.createTempDirectory("bin_workspace_test_").toFile()
        tempFiles = mutableListOf()
        fixture = TestCarFixture.unconfined(root = root, deleteRootOnClose = false)
        fixture.openCar(family = EcuPlatform.ME7, carName = "BIN Test Car")
    }

    @AfterEach
    fun tearDown() {
        fixture.close()
        tempFiles.forEach { it.delete() }
        root.walkBottomUp().forEach { it.setWritable(true); it.delete() }
    }

    private fun tempBin(prefix: String): File =
        File.createTempFile(prefix, ".bin").also {
            it.writeBytes(ByteArray(64) { i -> i.toByte() })
            tempFiles += it
        }

    @Test
    fun `selectBinFile persists workingBin to ProjectStore across restart`() {
        val testFile = tempBin("pref_test_")
        fixture.workspace.selectBinFile(testFile)

        // Fresh store read from disk
        val reloaded = ProjectStore(root)
        assertEquals(testFile.absolutePath, reloaded.cars.value.single().workingBin)

        // Simulate app restart over the same store root
        fixture.store.markMigratedFromPreferences()
        fixture.close()
        val emptyLegacy = isolatedPrefsNode("bin_restart")
        val restarted = TestCarFixture.unconfined(root = root, deleteRootOnClose = false)
        try {
            restarted.controller.startup(legacyPrefsRoot = emptyLegacy)
            assertEquals(testFile.absolutePath, restarted.workspace.state.value.binFile.absolutePath)
            assertEquals(testFile.absolutePath, restarted.openCar?.workingBin)
        } finally {
            restarted.close()
            removeNodeQuietly(emptyLegacy)
        }
    }

    @Test
    fun `selectBinFile updates StateFlow and lastBinDirectory`() {
        val testFile = tempBin("pref_test_")
        fixture.workspace.selectBinFile(testFile)

        assertEquals(testFile.absolutePath, fixture.workspace.state.value.binFile.absolutePath)
        assertEquals(testFile.parent, fixture.workspace.lastBinDirectory())
        assertEquals(testFile.parent, fixture.uiPrefs.lastDirectory(PickerIds.BIN))
    }

    @Test
    fun `switching BIN updates StateFlow and persisted workingBin`() {
        val firstBin = tempBin("bin_first_")
        val secondBin = tempBin("bin_second_")

        fixture.workspace.selectBinFile(firstBin)
        assertEquals(firstBin.absolutePath, fixture.workspace.state.value.binFile.absolutePath)

        fixture.workspace.selectBinFile(secondBin)
        assertEquals(secondBin.absolutePath, fixture.workspace.state.value.binFile.absolutePath)
        assertEquals(secondBin.absolutePath, ProjectStore(root).cars.value.single().workingBin)
    }

    @Test
    fun `resetActiveWorkspace clears StateFlow and persisted workingBin`() {
        val testFile = tempBin("pref_test_")
        fixture.workspace.selectBinFile(testFile)
        fixture.controller.resetActiveWorkspace()

        assertEquals("", fixture.workspace.state.value.binFile.path)
        assertNull(ProjectStore(root).cars.value.single().workingBin)
    }
}

class XdfFilePreferencesTest {
    private lateinit var root: File
    private lateinit var fixture: TestCarFixture
    private lateinit var tempFiles: MutableList<File>

    @BeforeEach
    fun setUp() {
        root = Files.createTempDirectory("xdf_workspace_test_").toFile()
        tempFiles = mutableListOf()
        fixture = TestCarFixture.unconfined(root = root, deleteRootOnClose = false)
        fixture.openCar(family = EcuPlatform.ME7, carName = "XDF Test Car")
    }

    @AfterEach
    fun tearDown() {
        fixture.close()
        tempFiles.forEach { it.delete() }
        root.walkBottomUp().forEach { it.setWritable(true); it.delete() }
    }

    private fun tempXdf(): File =
        File.createTempFile("pref_test_", ".xdf").also {
            it.writeText("<XDFFORMAT version=\"1.60\"></XDFFORMAT>")
            tempFiles += it
        }

    @Test
    fun `selectXdfFile persists path to ProjectStore across restart`() {
        val testFile = tempXdf()
        fixture.workspace.selectXdfFile(testFile)

        assertEquals(testFile.absolutePath, ProjectStore(root).cars.value.single().definitions.xdf)

        fixture.store.markMigratedFromPreferences()
        fixture.close()
        val emptyLegacy = isolatedPrefsNode("xdf_restart")
        val restarted = TestCarFixture.unconfined(root = root, deleteRootOnClose = false)
        try {
            restarted.controller.startup(legacyPrefsRoot = emptyLegacy)
            assertEquals(testFile.absolutePath, restarted.workspace.state.value.xdfFile.absolutePath)
        } finally {
            restarted.close()
            removeNodeQuietly(emptyLegacy)
        }
    }

    @Test
    fun `selectXdfFile updates StateFlow and lastXdfDirectory`() {
        val testFile = tempXdf()
        fixture.workspace.selectXdfFile(testFile)

        assertEquals(testFile.absolutePath, fixture.workspace.state.value.xdfFile.absolutePath)
        assertEquals(testFile.parent, fixture.workspace.lastXdfDirectory())
        assertEquals(testFile.parent, fixture.uiPrefs.lastDirectory(PickerIds.XDF))
    }

    @Test
    fun `resetActiveWorkspace clears StateFlow and persisted XDF`() {
        val testFile = tempXdf()
        fixture.workspace.selectXdfFile(testFile)
        fixture.controller.resetActiveWorkspace()

        assertEquals("", fixture.workspace.state.value.xdfFile.path)
        assertNull(ProjectStore(root).cars.value.single().definitions.xdf)
    }

    @Test
    fun `persisted XDF path is readable directly from backing ProjectStore`() {
        val testFile = tempXdf()
        fixture.workspace.selectXdfFile(testFile)
        val stored = ProjectStore(root).cars.value.single().definitions.xdf
        assertEquals(testFile.absolutePath, stored)
    }
}

class KpFilePreferencesTest {
    private lateinit var root: File
    private lateinit var fixture: TestCarFixture
    private lateinit var tempFiles: MutableList<File>

    @BeforeEach
    fun setUp() {
        root = Files.createTempDirectory("kp_workspace_test_").toFile()
        tempFiles = mutableListOf()
        fixture = TestCarFixture.unconfined(root = root, deleteRootOnClose = false)
        fixture.openCar(family = EcuPlatform.ME7, carName = "KP Test Car")
    }

    @AfterEach
    fun tearDown() {
        fixture.close()
        tempFiles.forEach { it.delete() }
        root.walkBottomUp().forEach { it.setWritable(true); it.delete() }
    }

    private fun tempKp(): File =
        File.createTempFile("pref_test_", ".kp").also {
            it.writeBytes(ByteArray(16))
            tempFiles += it
        }

    @Test
    fun `selectKpFile persists path to ProjectStore across restart`() {
        val testFile = tempKp()
        fixture.workspace.selectKpFile(testFile)

        assertEquals(testFile.absolutePath, ProjectStore(root).cars.value.single().definitions.kp)

        fixture.store.markMigratedFromPreferences()
        fixture.close()
        val emptyLegacy = isolatedPrefsNode("kp_restart")
        val restarted = TestCarFixture.unconfined(root = root, deleteRootOnClose = false)
        try {
            restarted.controller.startup(legacyPrefsRoot = emptyLegacy)
            assertEquals(testFile.absolutePath, restarted.workspace.state.value.kpFile.absolutePath)
        } finally {
            restarted.close()
            removeNodeQuietly(emptyLegacy)
        }
    }

    @Test
    fun `selectKpFile updates StateFlow and lastKpDirectory`() {
        val testFile = tempKp()
        fixture.workspace.selectKpFile(testFile)

        assertEquals(testFile.absolutePath, fixture.workspace.state.value.kpFile.absolutePath)
        assertEquals(testFile.parent, fixture.workspace.lastKpDirectory())
        assertEquals(testFile.parent, fixture.uiPrefs.lastDirectory(PickerIds.KP))
    }

    @Test
    fun `clearKpFile resets StateFlow and backing store`() {
        val testFile = tempKp()
        fixture.workspace.selectKpFile(testFile)
        fixture.workspace.clearKpFile()

        assertEquals("", fixture.workspace.state.value.kpFile.path)
        assertNull(ProjectStore(root).cars.value.single().definitions.kp)
    }

    @Test
    fun `persisted KP path is readable directly from backing ProjectStore`() {
        val testFile = tempKp()
        fixture.workspace.selectKpFile(testFile)
        val stored = ProjectStore(root).cars.value.single().definitions.kp
        assertEquals(testFile.absolutePath, stored)
    }
}

class AppUiPreferencesLastDirectoryTest {

    @Test
    fun `lastDirectory persists BIN, XDF, and KP directories across AppUiPreferences instances`() {
        val uiNode = isolatedPrefsNode("ui_dirs")
        try {
            val prefs = AppUiPreferences(node = uiNode, legacyRoot = null)
            prefs.setLastDirectory(PickerIds.BIN, "/tmp/bins")
            prefs.setLastDirectory(PickerIds.XDF, "/tmp/xdfs")
            prefs.setLastDirectory(PickerIds.KP, "/tmp/kps")
            uiNode.flush()

            val reopened = AppUiPreferences(node = uiNode, legacyRoot = null)
            assertEquals("/tmp/bins", reopened.lastDirectory(PickerIds.BIN))
            assertEquals("/tmp/xdfs", reopened.lastDirectory(PickerIds.XDF))
            assertEquals("/tmp/kps", reopened.lastDirectory(PickerIds.KP))
        } finally {
            removeNodeQuietly(uiNode)
        }
    }

    @Test
    fun `clearLastDirectories resets all stored picker directories`() {
        val uiNode = isolatedPrefsNode("ui_clear")
        try {
            val prefs = AppUiPreferences(node = uiNode, legacyRoot = null)
            prefs.setLastDirectory(PickerIds.BIN, "/tmp/bins")
            prefs.setLastDirectory(PickerIds.XDF, "/tmp/xdfs")
            prefs.setLastDirectory(PickerIds.KP, "/tmp/kps")

            prefs.clearLastDirectories()

            assertEquals("", prefs.lastDirectory(PickerIds.BIN))
            assertEquals("", prefs.lastDirectory(PickerIds.XDF))
            assertEquals("", prefs.lastDirectory(PickerIds.KP))
        } finally {
            removeNodeQuietly(uiNode)
        }
    }

    @Test
    fun `lastDirectory falls back read-only to legacy preference nodes when new node is empty`() {
        val testRoot = isolatedPrefsNode("ui_legacy_tree")
        val uiNode = testRoot.node("com/tracqi/mxt/ui")
        val legacyRoot = testRoot.node("data/preferences")
        try {
            legacyRoot.node("filechooser").put("last_directory", "/legacy/bin_xdf")
            testRoot.node("data.preferences.kp.KpFileChooserPreferences").put("kp_last_dir", "/legacy/kp")
            testRoot.node("data.preferences.csv.WinOlsCsvFileChooserPreferences").put("winols_csv_last_dir", "/legacy/csv")
            testRoot.flush()

            val prefs = AppUiPreferences(node = uiNode, legacyRoot = legacyRoot)
            assertEquals("/legacy/bin_xdf", prefs.lastDirectory(PickerIds.BIN))
            assertEquals("/legacy/bin_xdf", prefs.lastDirectory(PickerIds.XDF))
            assertEquals("/legacy/kp", prefs.lastDirectory(PickerIds.KP))
            assertEquals("/legacy/csv", prefs.lastDirectory(PickerIds.WINOLS_CSV))

            prefs.setLastDirectory(PickerIds.BIN, "/new/bin")
            assertEquals("/new/bin", prefs.lastDirectory(PickerIds.BIN))
            assertEquals("/legacy/bin_xdf", legacyRoot.node("filechooser").get("last_directory", ""))
        } finally {
            removeNodeQuietly(testRoot)
        }
    }
}
