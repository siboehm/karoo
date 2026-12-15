package dev.karooride

import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.util.Random
import kotlin.math.abs

/** Rides a route point by point, with GPS noise, and checks that [Route.locate] stays with the rider. */
@RunWith(RobolectricTestRunner::class)
class RouteMatchTest {
    init { useTestSetup() }

    /** Up a road with switchbacks; and out and back on the same road, where every place is passed twice. */
    private val climb = Route.parse(File("src/test/route.json").readText())
    private val outAndBack = run {
        val n = climb.size; val half = 800; val idx = (0..half).toList() + (half - 1 downTo 0)
        val d = FloatArray(idx.size); for (i in 1 until d.size) d[i] = d[i - 1] + Math.abs(climb.dist[idx[i]] - climb.dist[idx[i - 1]])
        check(n > half); Route("out and back", DoubleArray(d.size) { climb.lat[idx[it]] }, DoubleArray(d.size) { climb.lon[idx[it]] }, FloatArray(d.size) { climb.ele[idx[it]] }, d)
    }

    private fun ride(r: Route, noiseM: Double, seed: Long): Pair<Int, Int> {
        val rnd = Random(seed)
        var worst = 0; var bad = 0
        for (i in 0 until r.size) {
            val la = r.lat[i] + rnd.nextGaussian() * noiseM / 110_540.0
            val lo = r.lon[i] + rnd.nextGaussian() * noiseM / 88_000.0
            val (index, _) = r.locate(la, lo, r.dist[i].toDouble())
            val err = if (index < 0) 999 else abs(index - i)
            // The start may be both ends of the route; before 300 m are ridden it deliberately means the start.
            if (r.dist[i] > 300 && err > 12) bad++
            if (r.dist[i] > 300) worst = maxOf(worst, err)
        }
        return bad to worst
    }

    @Test fun staysWithTheRider() {
        for (r in listOf(climb, outAndBack)) for ((noise, seed) in listOf(0.0 to 1L, 4.0 to 2L, 8.0 to 3L)) {
            val name = r.name; val (bad, worst) = ride(r, noise, seed)
            println("MATCH $name noise=$noise m: points more than 12 off = $bad, worst = $worst")
            assertTrue("$name noise=$noise: $bad points mismatched (worst $worst)", bad <= 15)
        }
    }
}
