package support

import domain.port.CalibrationMapSlot
import ecu.api.CalibrationStrategy
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.text.DecimalFormatSymbols
import java.util.Locale
import kotlin.system.exitProcess
import org.junit.platform.engine.discovery.DiscoverySelectors.selectMethod
import org.junit.platform.engine.support.descriptor.MethodSource
import org.junit.platform.launcher.TestExecutionListener
import org.junit.platform.launcher.TestIdentifier
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder
import org.junit.platform.launcher.core.LauncherFactory
import org.junit.platform.launcher.listeners.SummaryGeneratingListener
import replay.TunerSession404e.sha256

/**
 * Invoked only by the acceptance harness in the packaged JVM, before MainKt.
 * The normal launcher smoke runs separately. ProjectReplayTest drives the real
 * Compose shell with temporary stores and scripted file choices.
 */
object PackagedReplay {
    // Only a packaged run keeps the two projects alive between processes. The
    // parent owns this temporary directory and deletes it even on failure.
    private var work: Path? = null

    fun storeFor(profile: String) = work?.resolve(profile)?.toFile()

    fun checkpoint(profile: String, stock: ByteArray, finished: ByteArray) {
        val dir = work ?: return
        Files.write(dir.resolve("$profile.sha256"), listOf(sha256(stock), sha256(finished)), StandardOpenOption.CREATE_NEW)
    }

    private fun reopen(dir: Path) {
        for (profile in listOf("DAZA", "DNWA")) {
            val hashes = Files.readAllLines(dir.resolve("$profile.sha256"))
            TestCarFixture(root = dir.resolve(profile).toFile(), deleteRootOnClose = false).use { fixture ->
                fixture.controller.startup()
                val car = checkNotNull(fixture.openCar)
                check(car.setup.calibrationStrategy == CalibrationStrategy.DS1 && profile in car.profileName.orEmpty())
                val r0 = fixture.store.revisionBin(car.id, 0)
                val r1 = fixture.store.revisionBin(car.id, 1)
                fixture.awaitCalibrationState { state ->
                    state.mapSource?.canonicalFile == r1.canonicalFile && state.tables.isNotEmpty()
                }
                check(fixture.findMap(CalibrationMapSlot.KFZW) != null)
                val r2 = fixture.openDraft()
                check(r2.number == 2 && sha256(r2.binFile.readBytes()) == hashes[1])
                check(listOf(sha256(r0.readBytes()), sha256(r1.readBytes())) == hashes)
            }
        }
        Files.createFile(dir.resolve("reopened"))
    }

    @JvmStatic
    fun premain(options: String?) {
        try {
            runCases(Path.of(requireNotNull(options)))
            exitProcess(0)
        } catch (failure: Throwable) {
            failure.printStackTrace()
            exitProcess(1)
        }
    }

    private fun runCases(dir: Path) {
        val app = Path.of(System.getenv("MXT_PACKAGE_ROOT")).toRealPath()
        check(Path.of(System.getProperty("java.home")).toRealPath().startsWith(app.resolve("runtime")))
        for (name in listOf("MainKt", "data.project.ProjectStore", "domain.math.map.Map3d", "ecu.med17.Med17Module")) {
            val source = Class.forName(name, false, javaClass.classLoader).protectionDomain.codeSource
            check(Path.of(source.location.toURI()).toRealPath().parent == app.resolve("app")) {
                "$name did not load from the package"
            }
        }
        val locale = Locale.getDefault(Locale.Category.FORMAT).toLanguageTag()
        check(locale == System.getenv("MXT_EXPECTED_LOCALE")) { "Unexpected format locale $locale" }
        check(DecimalFormatSymbols.getInstance().decimalSeparator == if (locale == "sv-SE") ',' else '.')
        check(PrivateTestData.required && PrivateTestData.installed)
        check(System.getProperty("mxt.sweep.scope") == "full" && System.getenv("MXT_REPLAY_STRICT") == "true")
        check(System.getProperty("java.util.prefs.PreferencesFactory") == InMemoryPreferencesFactory::class.java.name)

        if (System.getenv("MXT_REOPEN") == "true") return reopen(dir)
        work = dir
        val cases = Files.readAllLines(dir.resolve("cases.tsv"))
        val request = LauncherDiscoveryRequestBuilder.request().selectors(cases.map { line ->
            selectMethod(line.substringBefore('\t'), line.substringAfter('\t'))
        }).build()
        val summary = SummaryGeneratingListener()
        val started = mutableListOf<String>()
        val recorder = object : TestExecutionListener {
            override fun executionStarted(testIdentifier: TestIdentifier) {
                if (testIdentifier.isTest) {
                    val source = testIdentifier.source.orElseThrow() as MethodSource
                    println("Running ${source.className}.${source.methodName}")
                    started += "${source.className}\t${source.methodName}"
                }
            }
        }
        LauncherFactory.create().execute(request, summary, recorder)
        with(summary.summary) {
            failures.forEach { it.exception.printStackTrace() }
            check(totalFailureCount == 0L && testsSkippedCount == 0L && testsAbortedCount == 0L &&
                testsSucceededCount == cases.size.toLong() && started.sorted() == cases.sorted()) {
                "$testsSucceededCount of ${cases.size} required workflows passed"
            }
        }
        Files.write(dir.resolve("passed.tsv"), started, StandardOpenOption.CREATE_NEW)
    }
}
