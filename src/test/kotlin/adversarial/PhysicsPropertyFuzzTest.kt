package adversarial

import data.contract.Med17LogFileContract
import domain.math.AxisRescaler
import domain.math.EdgeMode
import domain.math.Index
import domain.math.LinearInterpolation
import domain.math.Precision
import domain.math.map.Map3d
import domain.math.map.snappedTo
import domain.model.fueltrim.FuelTrimAnalyzer
import domain.model.fueltrim.FuelTrimBulkApply
import domain.model.injector.InjectorScalingSolver
import domain.model.injector.InjectorSpec
import domain.model.kfmiop.Kfmiop
import domain.model.kfmirl.KfmirlInverse
import domain.model.kfvpdksd.Kfvpdksd
import domain.model.krkte.KrkteCalculator
import domain.model.optimizer.OptimizerCalculator
import domain.model.plsol.Plsol
import domain.model.rlsol.Rlsol
import domain.model.simulator.EnvironmentalCorrector
import domain.model.simulator.PidSimulator
import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Property-based & metamorphic physics fuzzer exercising thousands of randomized physical regimes
 * and hostile boundary inputs across MxT's core math and Funktionsrahmen domain calculators.
 */
class PhysicsPropertyFuzzTest {

    // ── 1. PLSOL <-> RLSOL Exact Algebraic Inverse & Monotonicity ────────

    @Test
    fun `PLSOL and RLSOL are exact algebraic inverses and strictly monotonic across 1000 random physical regimes`() {
        val rng = Random(20261211)
        repeat(1000) { iter ->
            val pu = rng.nextDouble(700.0, 1100.0)
            val tans = rng.nextDouble(-30.0, 90.0)
            val tmot = rng.nextDouble(40.0, 115.0)
            val kfurl = rng.nextDouble(0.05, 0.20)
            val kfprg = rng.nextDouble(0.0, 200.0)
            val fpbrkds = rng.nextDouble(0.85, 1.20)
            val p1 = rng.nextDouble(300.0, 4000.0)
            val p2 = p1 + rng.nextDouble(1.0, 2500.0)

            val rl1 = Rlsol.rlsol(pu, p1, tans, tmot, kfurl, p1, kfprg, fpbrkds)
            val rl2 = Rlsol.rlsol(pu, p2, tans, tmot, kfurl, p2, kfprg, fpbrkds)
            assertTrue(rl1.isFinite() && rl2.isFinite(), "iter $iter: non-finite rlsol")
            assertTrue(rl2 > rl1, "iter $iter: rlsol must strictly increase with pressure ($rl1 vs $rl2)")

            val roundTrip1 = Plsol.plsol(pu, pu, tans, tmot, kfurl, rl1, kfprg, fpbrkds)
            assertEquals(p1, roundTrip1, 1e-8, "iter $iter: PLSOL(RLSOL(p)) != p")
        }

        // Hostile boundary cases: empty pressure list & absolute zero -273 C
        val emptyRlsol = Rlsol(1013.0, 20.0, 0.106, emptyList())
        assertEquals(0, emptyRlsol.points.size)
        val absZero = Rlsol.rlsol(1013.0, 2000.0, -273.0, -273.0, 0.106, 2000.0)
        assertTrue(absZero.isNaN(), "Absolute zero temperature must return NaN cleanly instead of dividing by zero")
    }

    // ── 2. KRKTE & InjectorScalingSolver Monotonicity & Group Identities ─

    @Test
    fun `KrkteCalculator and InjectorScalingSolver satisfy monotonicity and exact group transitivity across 500 trials`() {
        val rng = Random(20261212)
        repeat(500) { iter ->
            val airDens = rng.nextDouble(1.1, 1.4)
            val cylDisp = rng.nextDouble(0.25, 0.85)
            val q1 = rng.nextDouble(200.0, 1000.0)
            val q2 = q1 + rng.nextDouble(10.0, 1500.0)
            val fuelDens = rng.nextDouble(0.68, 0.85)
            val stoichGas = rng.nextDouble(14.0, 15.0)
            val stoichE85 = rng.nextDouble(9.0, 10.5)

            val kSmall = KrkteCalculator.calculateKrkte(airDens, cylDisp, q1, fuelDens, stoichGas)
            val kBig = KrkteCalculator.calculateKrkte(airDens, cylDisp, q2, fuelDens, stoichGas)
            val kE85 = KrkteCalculator.calculateKrkte(airDens, cylDisp, q1, fuelDens, stoichE85)
            assertTrue(kBig < kSmall, "iter $iter: larger injector must yield smaller KRKTE")
            assertTrue(kE85 > kSmall, "iter $iter: lower stoich (E85) must yield larger KRKTE")

            // Group identities: scale(A->B) * scale(B->C) == scale(A->C), scale(A->B) * scale(B->A) == 1
            val a = InjectorSpec(rng.nextDouble(200.0, 1800.0), rng.nextDouble(2.5, 250.0), rng.nextDouble(0.0, 2.0))
            val b = InjectorSpec(rng.nextDouble(200.0, 1800.0), rng.nextDouble(2.5, 250.0), rng.nextDouble(0.0, 2.0))
            val c = InjectorSpec(rng.nextDouble(200.0, 1800.0), rng.nextDouble(2.5, 250.0), rng.nextDouble(0.0, 2.0))
            // Keep pressures sufficiently separated so the 0.01 bar deadband doesn't trigger
            if (abs(a.fuelPressureBar - b.fuelPressureBar) > 0.1 &&
                abs(b.fuelPressureBar - c.fuelPressureBar) > 0.1 &&
                abs(a.fuelPressureBar - c.fuelPressureBar) > 0.1
            ) {
                val ab = InjectorScalingSolver.computeKrkteScaling(a, b).scaleFactor
                val bc = InjectorScalingSolver.computeKrkteScaling(b, c).scaleFactor
                val ac = InjectorScalingSolver.computeKrkteScaling(a, c).scaleFactor
                val ba = InjectorScalingSolver.computeKrkteScaling(b, a).scaleFactor
                assertEquals(ac, ab * bc, 1e-10, "iter $iter: transitivity violated")
                assertEquals(1.0, ab * ba, 1e-10, "iter $iter: inverse symmetry violated")
            }
        }
    }

    // ── 3. KFMIOP <-> KFMIRL Multi-Step Random Walk Inverse Property ─────

    @Test
    fun `KFMIOP and KFMIRL maintain exact inverse across 100 randomized 5-step scale-up and scale-down walks`() {
        val rng = Random(20261213)
        repeat(100) { walk ->
            val rpms = Array(8) { i -> 1000.0 + i * 800.0 }
            val stockLoads = Array(10) { j -> 15.0 + j * 20.0 }
            val stockZ = Array(8) { r ->
                val rowScale = 0.85 + 0.15 * (r / 7.0)
                Array(10) { c -> (stockLoads[c] / stockLoads.last()) * 95.0 * rowScale }
            }
            var currentIop = Map3d(stockLoads, rpms, stockZ)
            val irlTorques = Array(10) { j -> j * 10.0 }
            val baseIrl = Map3d(irlTorques, rpms, Array(8) { Array(10) { 10.0 } })

            repeat(5) { step ->
                val targetBoost = rng.nextDouble(1800.0, 5200.0)
                val targetMap = targetBoost + rng.nextDouble(0.0, 800.0)
                val mapLoad = Rlsol.rlsol(Kfmiop.AMBIENT_PRESSURE_MBAR, targetMap, 0.0, 96.0, 0.106, targetMap)
                val boostLoad = Rlsol.rlsol(Kfmiop.AMBIENT_PRESSURE_MBAR, targetBoost, 0.0, 96.0, 0.106, targetBoost)

                val res = Kfmiop.calculateKfmiop(currentIop, mapLoad, boostLoad)!!
                val nextIop = res.outputKfmiop
                assertTrue(nextIop.zAxis.all { row -> row.all { it.isFinite() && it >= 0.0 } }, "walk $walk step $step: non-finite KFMIOP")

                val irl = KfmirlInverse.calculate(nextIop, baseIrl)
                assertTrue(irl.zAxis.all { row -> row.all { it.isFinite() && it >= 0.0 } }, "walk $walk step $step: non-finite KFMIRL")

                // Verify KFLMIOP(rpm, KFLMIRL(rpm, t)) == t for every reachable interior torque cell
                for (r in rpms.indices) {
                    val minT = nextIop.zAxis[r].first()
                    val maxT = nextIop.zAxis[r].last()
                    for (j in 1 until irlTorques.size) {
                        val t = irlTorques[j]
                        if (t > minT + 1e-6 && t < maxT - 1e-6) {
                            val load = irl.zAxis[r][j]
                            val recoveredT = nextIop.lookup(load, rpms[r])
                            assertEquals(t, recoveredT, 1e-3, "walk $walk step $step row $r col $j inverse mismatch")
                        }
                    }
                }
                currentIop = nextIop
            }
        }

        // Hostile KFMIOP cases: zero/negative sensor load, all-zero Z table
        val zeroMap = Map3d(arrayOf(10.0, 50.0), arrayOf(1000.0, 2000.0), arrayOf(arrayOf(0.0, 0.0), arrayOf(0.0, 0.0)))
        assertEquals(null, Kfmiop.calculateKfmiop(zeroMap, 0.0, 100.0))
        assertEquals(null, Kfmiop.calculateKfmiop(zeroMap, -10.0, 100.0))
        val zeroResult = Kfmiop.calculateKfmiop(zeroMap, 200.0, 200.0)
        assertTrue(zeroResult != null && zeroResult.maxMapSensorPressure.isNaN())
    }

    // ── 4. LinearInterpolation, Map3d, Index, PastedMapSnapping, Precision ──

    @Test
    fun `LinearInterpolation handles decreasing curves, duplicate x, negative x, and -0_0 cleanly across 500 trials`() {
        val rng = Random(20261214)

        // Decreasing curve test (previously corrupted by minOf(interpolated, y.last()))
        val decX = arrayOf(0.0, 10.0, 20.0, 30.0)
        val decY = arrayOf(100.0, 70.0, 40.0, 10.0)
        val decOut = LinearInterpolation.interpolate(decX, decY, arrayOf(-0.0, 5.0, 15.0, 25.0, 40.0))
        assertEquals(100.0, decOut[0], 1e-9, "-0.0 must not crash and must return y[0]")
        assertEquals(85.0, decOut[1], 1e-9, "decreasing curve must not clamp to y.last()")
        assertEquals(55.0, decOut[2], 1e-9)
        assertEquals(25.0, decOut[3], 1e-9)
        assertEquals(10.0, decOut[4], 1e-9)

        // Duplicate adjacent X values (including negative X) must never divide by 0 or produce NaN/Inf
        val dupX = arrayOf(-10.0, -10.0, 0.0, 5.0, 5.0, 20.0)
        val dupY = arrayOf(50.0, 40.0, 30.0, 20.0, 10.0, 0.0)
        val dupOut = LinearInterpolation.interpolate(dupX, dupY, arrayOf(-15.0, -10.0, -5.0, -0.0, 5.0, 12.5, 25.0))
        assertTrue(dupOut.all { it.isFinite() }, "Duplicate X must produce all finite outputs: ${dupOut.toList()}")

        // 500 random monotonic X with arbitrary non-monotonic Y
        repeat(500) {
            val n = rng.nextInt(2, 12)
            val xs = DoubleArray(n) { rng.nextDouble(-100.0, 100.0) }.sorted().toTypedArray()
            val ys = Array(n) { rng.nextDouble(-500.0, 500.0) }
            val qs = Array(20) { rng.nextDouble(-150.0, 150.0) }
            val out = LinearInterpolation.interpolate(xs, ys, qs)
            assertTrue(out.all { it.isFinite() }, "All interpolated values must be finite")
        }
    }

    @Test
    fun `Map3d handles descending axes and duplicate breakpoints and Index, PastedMapSnapping, and Precision resist hostile inputs`() {
        // Descending X and Y axes (like ME7 KFLAMKRL)
        val desc = Map3d(
            arrayOf(200.0, 150.0, 100.0, 50.0),
            arrayOf(6000.0, 4000.0, 2000.0),
            arrayOf(
                arrayOf(10.0, 20.0, 30.0, 40.0),
                arrayOf(20.0, 30.0, 40.0, 50.0),
                arrayOf(30.0, 40.0, 50.0, 60.0),
            )
        )
        assertEquals(35.0, desc.lookup(125.0, 4000.0), 1e-9, "Descending X/Y lookup")
        assertEquals(10.0, desc.lookup(999.0, 9999.0), 1e-9, "Descending clamp high")
        assertEquals(60.0, desc.lookup(-10.0, 0.0), 1e-9, "Descending clamp low")

        // Duplicate adjacent breakpoints must never yield NaN
        val dup = Map3d(
            arrayOf(10.0, 100.0, 100.0, 200.0),
            arrayOf(1000.0, 2000.0, 2000.0),
            arrayOf(
                arrayOf(1.0, 2.0, 3.0, 4.0),
                arrayOf(5.0, 6.0, 7.0, 8.0),
                arrayOf(9.0, 10.0, 11.0, 12.0),
            )
        )
        assertTrue(dup.lookup(100.0, 2000.0).isFinite(), "Duplicate breakpoint lookup must not return NaN")
        assertEquals(0, Map3d.transpose(Map3d()).zAxis.size, "Empty transpose must not crash")

        // Index edge cases
        assertEquals(0.0, Index.proportion(42.0, 42.0, 42.0), 1e-12, "proportion(a == b) must be 0.0, not a")
        assertEquals(-1, Index.getInsertIndex(emptyList(), 10.0))
        assertTrue(Index.getInsertIndex(listOf(Double.NaN, 10.0, 20.0), 12.0) == 1)

        // 1D & scalar PastedMapSnapping must not crash
        val scalar = Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(0.04123)))
        val snappedScalar = Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(0.04))).snappedTo(scalar, 0.005)
        assertEquals(0.04123, snappedScalar.zAxis[0][0], 1e-9)
        val curve1d = Map3d(emptyArray(), arrayOf(1.0, 2.0), arrayOf(arrayOf(10.001), arrayOf(20.002)))
        val snapped1d = Map3d(emptyArray(), arrayOf(1.0, 2.0), arrayOf(arrayOf(10.0), arrayOf(20.0))).snappedTo(curve1d)
        assertEquals(10.001, snapped1d.zAxis[0][0], 1e-9)

        // Precision hostile inputs
        assertTrue(Precision.round(Double.NaN, 2).isNaN())
        assertTrue(Precision.round(Double.POSITIVE_INFINITY, 2).isInfinite())
        assertEquals(123.0, Precision.round(123.4, -2), 1e-9)
    }

    // ── 5. AxisRescaler Monotonicity & Extrapolation Property Fuzz ───────

    @Test
    fun `AxisRescaler preserves identity, finiteness, and distinct beyond-range extrapolation across 300 random maps`() {
        val rng = Random(20261215)
        repeat(300) { iter ->
            val rows = rng.nextInt(3, 10)
            val cols = rng.nextInt(3, 10)
            val xAxis = Array(cols) { c -> 10.0 + c * rng.nextDouble(15.0, 25.0) }.sortedArray()
            val yAxis = Array(rows) { r -> 800.0 + r * rng.nextDouble(400.0, 700.0) }.sortedArray()
            val zAxis = Array(rows) { r ->
                Array(cols) { c -> 5.0 + 0.08 * xAxis[c] + 0.001 * yAxis[r] }
            }
            val map = Map3d(xAxis, yAxis, zAxis)

            // Exact identity on identical axes
            val id = AxisRescaler.rescaleMap(map, newXAxis = xAxis, newYAxis = yAxis).rescaledMap
            for (r in 0 until rows) for (c in 0 until cols) {
                assertEquals(zAxis[r][c], id.zAxis[r][c], 1e-9, "iter $iter identity mismatch")
            }

            // Stretch X past top by 2 distinct breakpoints -> extrapolated columns must step monotonically, not flatten!
            val newX = xAxis.copyOf()
            newX[cols - 2] = xAxis.last() + 20.0
            newX[cols - 1] = xAxis.last() + 50.0
            val stretched = AxisRescaler.rescaleMap(map, newXAxis = newX, edgeMode = EdgeMode.LINEAR_UNBOUNDED).rescaledMap
            assertTrue(stretched.zAxis.all { row -> row.all { it.isFinite() } }, "iter $iter non-finite rescaled map")
            for (r in 0 until rows) {
                assertTrue(
                    stretched.zAxis[r][cols - 1] > stretched.zAxis[r][cols - 2],
                    "iter $iter row $r: stretched beyond-range columns must continue stepping up"
                )
            }
        }
    }

    // ── 6. FuelTrim, PidSimulator, EnvironmentalCorrector, Kfvpdksd Hostile Fuzz ──

    @Test
    fun `FuelTrimAnalyzer, FuelTrimBulkApply, PidSimulator, EnvironmentalCorrector, and Kfvpdksd survive NaN and empty inputs`() {
        // FuelTrimAnalyzer with NaN RPM/load rows & empty bin arrays
        val logWithNans = mapOf(
            Med17LogFileContract.Header.RPM_COLUMN_HEADER to listOf(Double.NaN, 3000.0, 3000.0, Double.POSITIVE_INFINITY),
            Med17LogFileContract.Header.ENGINE_LOAD_HEADER to listOf(80.0, Double.NaN, 80.0, 80.0),
            Med17LogFileContract.Header.STFT_COLUMN_HEADER to listOf(1.05, 1.05, 1.05, 1.05),
            Med17LogFileContract.Header.LTFT_COLUMN_HEADER to listOf(1.0, 1.0, 1.0, 1.0),
        )
        val ftRes = FuelTrimAnalyzer.analyzeMed17Trims(logWithNans, doubleArrayOf(2000.0, 3000.0), doubleArrayOf(50.0, 80.0))
        assertTrue(ftRes.corrections.all { row -> row.all { it.isFinite() } }, "NaN rows must never poison fuel trim corrections")

        val emptyFt = FuelTrimAnalyzer.analyzeMed17Trims(logWithNans, DoubleArray(0), doubleArrayOf(50.0))
        assertEquals(0, emptyFt.corrections.size)

        // FuelTrimBulkApply must ignore NaN corrections and empty bins
        val baseRkw = Map3d(arrayOf(50.0, 80.0), arrayOf(2000.0, 3000.0), arrayOf(arrayOf(1.0, 1.0), arrayOf(1.0, 1.0)))
        val appliedNan = FuelTrimBulkApply.applyCorrections(
            baseRkw, arrayOf(doubleArrayOf(Double.NaN, 5.0), doubleArrayOf(0.0, Double.POSITIVE_INFINITY)),
            doubleArrayOf(2000.0, 3000.0), doubleArrayOf(50.0, 80.0)
        )
        assertEquals(1.0, appliedNan.zAxis[0][0], 1e-12, "NaN correction must leave cell untouched")
        assertEquals(1.05, appliedNan.zAxis[0][1], 1e-12)
        assertEquals(1.0, appliedNan.zAxis[1][1], 1e-12, "Infinity correction must leave cell untouched")

        // PidSimulator with negative imaxLimit & already-converged pull (initialError <= 20)
        val negImax = Map3d(arrayOf(100.0, 1000.0), arrayOf(2000.0, 6000.0), arrayOf(arrayOf(-5.0, -5.0), arrayOf(-5.0, -5.0)))
        val convergedEntries = List(30) { i ->
            OptimizerCalculator.WotLogEntry(
                rpm = 3000.0 + i * 50.0, requestedLoad = 150.0, actualLoad = 150.0,
                requestedMap = 2000.0, actualMap = 2000.0, wgdc = 60.0, throttleAngle = 100.0, barometricPressure = 1013.0
            )
        }
        val pidRes = PidSimulator.simulate(
            convergedEntries,
            kfldrq0 = null, kfldrq1 = null, kfldrq2 = null,
            kfldimx = negImax, kfldrl = null
        )
        assertTrue(pidRes.states.all { it.lditv.isFinite() && it.lditv >= 0.0 }, "Negative KFLDIMX must not crash PidSimulator")
        assertEquals(0.0, pidRes.diagnosis.convergenceTimeMs, 1e-9, "Already-converged pull must report 0 ms convergence time")
        assertTrue(!pidRes.diagnosis.slowConvergence, "Already-converged pull must not flag slowConvergence")

        // EnvironmentalCorrector with extreme -273 C and negative baro
        val extremeEnv = listOf(
            OptimizerCalculator.WotLogEntry(
                rpm = 3000.0, requestedLoad = 150.0, actualLoad = 150.0,
                requestedMap = 2000.0, actualMap = 2000.0, wgdc = 60.0, throttleAngle = 100.0,
                barometricPressure = -50.0, intakeAirTemp = -273.0
            )
        )
        val envSummary = EnvironmentalCorrector.analyzeSummary(extremeEnv)
        assertTrue(envSummary.estimatedAltitudeM.isFinite(), "Negative baro must yield finite altitude")
        assertTrue(EnvironmentalCorrector.computeFtbr(-273.0, -273.0, 3000.0, 100.0).isFinite(), "-273 C ftbr must be finite")

        // Kfvpdksd empty ratioAxis guard
        assertTrue(Kfvpdksd.ratioAxisProblem(emptyArray(), emptyArray()) != null)
    }
}
