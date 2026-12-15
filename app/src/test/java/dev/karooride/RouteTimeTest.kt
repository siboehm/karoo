package dev.karooride

import org.junit.Assert.assertEquals
import org.junit.Test

/** Time to go on a chosen route: the route file's per-kilometre estimate, interpolated, and scaled by how the ride is going. */
class RouteTimeTest {
    init { useTestSetup() }

    /** A straight 10.5 km route with a point every 100 m; estimated 200 s for every kilometre but the 4th, which takes 600 s. */
    private val marks = intArrayOf(0, 200, 400, 600, 1200, 1400, 1600, 1800, 2000, 2200, 2400)
    private val n = 106
    private fun route(timeS: Int = 2500, kmS: IntArray? = marks) =
        Route("t", DoubleArray(n) { 48.0 + it * 0.0009 }, DoubleArray(n) { 11.0 }, FloatArray(n), FloatArray(n) { it * 100f }, emptyList(), timeS, kmS)

    @Test fun estimateIsInterpolatedBetweenKilometreMarksAndToTheEnd() {
        val r = route()
        assertEquals(0f, r.estimateAt(0f), 0.01f)
        assertEquals(100f, r.estimateAt(500f), 0.01f)
        assertEquals(900f, r.estimateAt(3500f), 0.01f)         // half-way up the slow kilometre
        assertEquals(2400f, r.estimateAt(10000f), 0.01f)
        assertEquals(2450f, r.estimateAt(10250f), 0.01f)       // the last half kilometre runs to the route's total
        assertEquals(2500f, r.estimateAt(10500f), 0.01f)
        assertEquals(2500f, r.estimateAt(99999f), 0.01f)
    }

    @Test fun timeToGoIsTheRestOfTheEstimate() {
        val r = route()
        assertEquals(2500, r.timeToGoS(0, 0))
        assertEquals(2500 - 900, r.timeToGoS(35, 0))
        assertEquals(0, r.timeToGoS(105, 2500))
    }

    @Test fun paceCountsOnlyAfterFiveKilometresAndWithinBounds() {
        val r = route()
        // 4 km in: estimate to here 1200 s. However the ride has gone, the plain estimate stands.
        assertEquals(1300, r.timeToGoS(40, 600))
        // 6 km in: estimate to here 1600 s, 900 s left. 10 % slower so far: 990. 10 % faster: 810.
        assertEquals(990, r.timeToGoS(60, 1760))
        assertEquals(810, r.timeToGoS(60, 1440))
        // Far off the estimate (a long stop counted, or joined the route half-way): held at 1.25 and 0.8.
        assertEquals(1125, r.timeToGoS(60, 5000))
        assertEquals(720, r.timeToGoS(60, 300))
        assertEquals(900, r.timeToGoS(60, 0))                  // no moving time known: unscaled
    }

    @Test fun noEstimateOrOffRouteGivesMinusOne() {
        assertEquals(-1, route(kmS = null).timeToGoS(10, 100))
        assertEquals(-1, route(timeS = 0).timeToGoS(10, 100))
        assertEquals(-1, route().timeToGoS(-1, 100))
        assertEquals(-1, Route.EMPTY.timeToGoS(0, 0))
        assertEquals(0f, Route.EMPTY.estimateAt(100f), 0f)
    }

    @Test fun pickerTextIsPreciseOnlyWhenTheEstimateIs() {
        fun info(t: Int?, rough: Boolean) = RouteInfo("1", "x", false, "", "ride", 0, 0, null, null, t, null, null, rough)
        assertEquals("~3:33", info(12831, false).timeText)
        assertEquals("~0:45", info(2700, false).timeText)
        assertEquals("~6 h", info(21000, true).timeText)
        assertEquals("~1 h", info(900, true).timeText)
        assertEquals(null, info(null, false).timeText)
        assertEquals("3:10", Route.hm(11400 + 59))
    }
}
