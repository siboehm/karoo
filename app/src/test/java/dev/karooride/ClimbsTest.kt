package dev.karooride

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/** Made-up profiles for the climb tests and shots; the positions are a line due north. */
object Profiles {
    /** Two climbs: a short one, and a long one whose last third is the steep part. */
    private val long = arrayOf(2000 to 0.5f, 4000 to 6f, 4500 to -5f, 9000 to 0.4f, 5000 to 7f, 600 to 2f, 4000 to 5f, 800 to 2.5f, 3000 to 8.7f, 1400 to 5f, 1500 to 9.2f, 4000 to -6f)
    /** One climb with a wall near its end. */
    private val wall = arrayOf(1200 to -1f, 2800 to 7f, 900 to 5f, 700 to 18f, 1200 to 7f, 1500 to -6f)
    /** Nine climbs with descents between them; only the eighth hides a wall. */
    private val nine = (1..9).flatMap { k -> if (k == 8) listOf(1000 to 0f, 3500 to 5.5f, 500 to 14f, 700 to 6f, 3000 to -7f) else listOf(1000 to 0f, (900 + 250 * k) to (5f + k % 3), 1500 to -6f) }.toTypedArray()
    private val made = HashMap<String, Route>()
    /** "long", "wall" or "nine", with the small ups and downs a real road has. */
    fun route(name: String): Route = made.getOrPut(name) {
        val r = of(*when (name) { "long" -> long; "wall" -> wall; else -> nine })
        for (i in r.ele.indices) r.ele[i] += (0.5 * Math.sin(i * 0.55) + 0.3 * Math.sin(i * 1.31)).toFloat()
        r
    }
    fun route(ele: FloatArray, step: Float, cues: List<Route.Cue> = emptyList()) =
        Route("", DoubleArray(ele.size) { 45.0 + it * step / 111_000.0 }, DoubleArray(ele.size) { 6.0 }, ele, FloatArray(ele.size) { it * step }, cues)
    /** Stretches of (metres, percent). */
    fun of(vararg parts: Pair<Int, Float>): Route { val e = ArrayList<Float>(); e.add(100f); for ((m, p) in parts) repeat(m / 25) { e.add(e.last() + 25 * p / 100) }; return route(e.toFloatArray(), 25f) }
}

class ClimbsTest {
    init { useTestSetup() }

    private fun near(expected: Double, actual: Float, within: Double, what: String) = assertTrue("$what: $actual, not $expected", abs(actual - expected) <= within)

    @Test fun aLongClimbStartsAtItsFootNotInTheValley() {
        val c = Profiles.route("long").climbs.list
        assertEquals(2, c.size)
        near(1051.0, c[1].gainM, 8.0, "gain"); near(16_300.0, c[1].lengthM, 150.0, "length"); near(19_500.0, c[1].footM, 150.0, "foot")
    }
    @Test fun aClimbWithAWallIsOne() { val c = Profiles.route("wall").climbs.list; assertEquals(1, c.size); near(451.0, c[0].gainM, 8.0, "gain"); near(5_600.0, c[0].lengthM, 150.0, "length") }
    @Test fun nineClimbsAreCounted() {
        val c = Profiles.route("nine").climbs.list
        assertEquals(9, c.size)
        assertEquals((1..9).toList(), c.map { it.number }); assertTrue(c.all { it.count == 9 })
        for ((a, b) in c.zipWithNext()) assertTrue(a.topM <= b.footM)
    }

    /** Riding the whole route: the climb shown only ever moves on to the next, and never in the middle of one. */
    @Test fun theClimbStaysTheSameWhileRidingIt() {
        for (name in listOf("long", "wall", "nine")) {
            val climbs = Profiles.route(name).climbs
            var last: Climb? = null; var m = 0f
            while (m < (climbs.ele.size - 1) * Climbs.STEP) {
                val now = climbs.at(m)
                if (now !== last) { if (last != null) { assertTrue(m >= last.topM); assertTrue(now == null || now.number == last.number + 1) }; last = now }
                if (now != null && m >= now.footM) assertTrue(m < now.topM)
                m += 7f
            }
            assertNull(last?.takeIf { it.number != it.count })
        }
    }

    @Test fun aShallowEndKeepsItsTop() {
        // 2 km at 8 %, then 2 km at 2 % (40 m more): the top is the real one, 4 km on, though the last stretch is no climb by itself.
        val c = Profiles.of(1000 to -2f, 2000 to 8f, 2000 to 2f, 1500 to -5f).climbs.list.single()
        near(5000.0, c.topM, 50.0, "top"); near(1000.0, c.footM, 75.0, "foot"); near(200.0, c.gainM, 5.0, "gain")
    }
    @Test fun aLongShallowEndDoesNotUncountIt() {
        // 1 km at 10 %, then 6 km at 1 %: 2.3 % in all, but the first kilometre is a climb.
        val c = Profiles.of(1000 to -2f, 1000 to 10f, 6000 to 1f, 1500 to -5f).climbs.list.single()
        near(8000.0, c.topM, 50.0, "top"); near(1000.0, c.footM, 75.0, "foot"); assertTrue(c.avgPct < 3f)
    }
    @Test fun aShallowStartIsNotTheClimb() { val c = Profiles.of(6000 to 1f, 2000 to 8f, 1000 to -5f).climbs.list.single(); near(6000.0, c.footM, 75.0, "foot") }
    @Test fun aDipUnder20mIsPartOfTheClimb() = assertEquals(1, Profiles.of(1000 to 8f, 500 to -3f, 1000 to 8f, 1000 to -5f).climbs.list.size)
    @Test fun aDipOver20mEndsIt() = assertEquals(2, Profiles.of(1000 to 8f, 500 to -6f, 1000 to 8f, 1000 to -5f).climbs.list.size)
    @Test fun smallOrFlatIsNone() {
        assertEquals(0, Profiles.of(500 to 8f, 1000 to -5f).climbs.list.size)
        assertEquals(0, Profiles.of(8000 to 2f, 1000 to -5f).climbs.list.size)
        assertEquals(0, Route.EMPTY.climbs.list.size); assertNull(Route.EMPTY.climbs.at(0f))
    }

    @Test fun segmentsCoverTheClimbAndEndAtTheTop() {
        for (name in listOf("long", "wall", "nine")) for (c in Profiles.route(name).climbs.list) {
            val s = c.segments
            assertEquals(c.footM, s.first().fromM, 0f); assertEquals(c.topM, s.last().toM, 0f)
            for ((a, b) in s.zipWithNext()) assertEquals(a.toM, b.fromM, 0f)
            val piece = if (c.lengthM > 2400f) 500f else 250f
            for (p in s.drop(1)) assertEquals(piece, p.toM - p.fromM, 0f)
            assertTrue(s[0].toM - s[0].fromM in piece * 0.6f..piece * 1.6f)
            assertEquals(c.gainM, s.map { it.pct / 100 * (it.toM - it.fromM) }.sum(), 0.5f)
            // Never without a bar, never more than four, always up to the next ones in order.
            var m = c.footM
            while (m < c.topM) { val a = c.ahead(m); assertTrue(a.size in 1..4); if (a.size < 4) assertSame(s.last(), a.last()); assertTrue(a.last().toM > m); m += 13f }
        }
    }

    /** The wall ahead at every metre: one of the page's own stretches, beyond the bars, steeper than all of them, and it changes only when the bars do. */
    private fun walls(c: Climb): List<Pair<Float, Climb.Segment>> {
        val out = ArrayList<Pair<Float, Climb.Segment>>(); var m = c.footM; var before: Pair<List<Climb.Segment>, Climb.Segment?>? = null
        while (m < c.topM) {
            val bars = c.ahead(m); val wall = c.wall(m)
            before?.let { (b, w) -> if (b == bars) assertSame(w, wall) }; before = bars to wall
            if (wall != null) {
                assertTrue(c.segments.any { it === wall }); assertTrue(wall.fromM >= bars.last().toM)
                assertTrue(wall.percent >= 8); for (b in bars) assertTrue(wall.percent >= b.percent + 3)
                val further = c.segments.filter { it.fromM >= bars.last().toM }
                assertTrue(further.all { it.percent <= wall.percent + 1 }); assertTrue(further.none { it.toM <= wall.fromM && it.percent >= wall.percent })
                out.add(m to wall)
            }
            m += 1f
        }
        return out
    }
    @Test fun theWallAhead() {
        val wall = Profiles.route("wall").climbs.list.single(); val seen = walls(wall)
        assertTrue("from the foot on", seen.first().first == wall.footM); assertTrue(seen.first().second.percent >= 15)
        assertEquals(1, seen.map { it.second }.distinct().size)
        // The long climb's last third; of the nine only the eighth hides one.
        assertEquals(setOf(8), walls(Profiles.route("long").climbs.list[1]).map { it.second.percent }.toSet())
        assertEquals(listOf(8), Profiles.route("nine").climbs.list.filter { walls(it).isNotEmpty() }.map { it.number })
        // An even climb has none; of two walls alike the nearer is named, though the further is a point steeper.
        assertTrue(walls(Profiles.of(1000 to 0f, 6000 to 7f, 1000 to -6f).climbs.list.single()).isEmpty())
        val two = Profiles.of(1000 to 0f, 3000 to 5f, 500 to 12f, 1000 to 5f, 500 to 13f, 1000 to -6f).climbs.list.single()
        assertTrue(two.wall(two.footM)!!.toM < two.topM - 600f)
    }

    @Test fun thePictureExaggeratesButNeverLies() {
        for (name in listOf("long", "wall", "nine")) {
            val climbs = Profiles.route(name).climbs
            for (c in climbs.list) {
                val real = (c.foot until c.top).map { climbs.ele[it + 1] - climbs.ele[it] }; val drawn = c.drawn.toList().zipWithNext { a, b -> b - a }
                for (k in real.indices) if (real[k] > 0.01f) assertTrue("a rise drawn as a fall", drawn[k] > 0f) else if (real[k] < -0.01f) assertTrue(drawn[k] < 0f)
                // Steeper stays steeper: sorted by the real slope, the drawn slopes are in order too.
                for ((a, b) in real.zip(drawn).sortedBy { it.first }.zipWithNext()) assertTrue("$a $b", b.second >= a.second - 0.002f)
            }
        }
        // 4 % and 12 % on one climb: three times as steep in truth, far more in the picture.
        val e = Climb.exaggerate(FloatArray(41) { if (it <= 20) it * 1f else 20f + (it - 20) * 3f })
        assertTrue((e[40] - e[20]) / e[20] > 6f)
    }

    @Test fun barHeights() {
        assertEquals(60f, Climb.barHeight(-4f), 0f); assertEquals(60f, Climb.barHeight(3f), 0f); assertEquals(80f, Climb.barHeight(4f), 0.01f)
        assertEquals(160f, Climb.barHeight(8f), 0.01f); assertEquals(240f, Climb.barHeight(12f), 0f); assertEquals(240f, Climb.barHeight(21f), 0f)
    }
    @Test fun everyNumberFitsItsBar() {
        fun check(lengths: List<Float>, needs: List<Float>) { val w = Climb.widths(lengths, needs, 436f); assertEquals(436f, w.sum(), 0.1f); if (needs.sum() < 436f) w.zip(needs).forEach { (a, n) -> assertTrue(a >= n - 0.01f) } }
        check(listOf(110f, 500f, 500f, 500f), listOf(87f, 87f, 112f, 112f)); check(listOf(5f), listOf(80f)); check(listOf(500f, 500f, 500f, 500f), List(4) { 120f }); check(listOf(101f, 250f), listOf(87f, 112f))
        assertEquals(listOf(109f, 109f, 109f, 109f), Climb.widths(List(4) { 500f }, List(4) { 80f }, 436f))
    }
}
