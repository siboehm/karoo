package dev.karooride

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * Where the rider is on a route and when a turn is announced must follow from riding along the route, not from being
 * near it. Otherwise a way home on a road 57 m beside the way out, ridden the other way, is taken for the way out: the
 * place jumps back 30 km and a turn taken an hour before is announced again.
 * (Robolectric only for org.json.)
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RouteProgressTest {
    init { useTestSetup() }

    /** A route through [corners] (metres north, metres east of a fixed point), a point every 10 m, with [cues] at (metres along, kind, name). */
    private fun route(vararg corners: Pair<Int, Int>, cues: List<Triple<Int, String, String>> = emptyList()): Route {
        val north = ArrayList<Double>(); val east = ArrayList<Double>()
        for (k in 0 until corners.size - 1) {
            val (n0, e0) = corners[k]; val (n1, e1) = corners[k + 1]
            val steps = (Math.hypot((n1 - n0).toDouble(), (e1 - e0).toDouble()) / 10).toInt()
            for (s in 0 until steps) { north.add(n0 + (n1 - n0) * s / steps.toDouble()); east.add(e0 + (e1 - e0) * s / steps.toDouble()) }
        }
        north.add(corners.last().first.toDouble()); east.add(corners.last().second.toDouble())
        val n = north.size
        return Route("t", DoubleArray(n) { lat(north[it]) }, DoubleArray(n) { lon(east[it]) }, FloatArray(n), FloatArray(n) { it * 10f },
            cues.map { Route.Cue(it.first / 10, it.second, it.third) })
    }
    private fun lat(northM: Double) = 33.3 + northM / 110_540.0
    private fun lon(eastM: Double) = -116.9 + eastM / (111_320.0 * Math.cos(Math.toRadians(33.3)))

    /** One rider: rides straight lines at 5 m/s, asking the route for the place on it once a second, as RideService does. */
    private inner class Rider(val r: Route, var north: Double = 0.0, var east: Double = 0.0) {
        var ridden = 0.0
        var index = -1
        val sounds = ArrayList<String>()
        val places = ArrayList<Int>()
        fun to(n: Int, e: Int): Rider {
            val len = Math.hypot(n - north, e - east); val steps = Math.max(1, (len / 5).toInt())
            val n0 = north; val e0 = east
            for (s in 1..steps) { north = n0 + (n - n0) * s / steps; east = e0 + (e - e0) * s / steps; ridden += len / steps; look() }
            return this
        }
        fun look() {
            index = r.locate(lat(north), lon(east), ridden).first
            places.add(index)
            r.cueToSound(index, 120)?.let { sounds.add(it.name) }
        }
    }

    /** Out along one road, home along a road 55 m beside it and outside the route, past the turn already taken. */
    @Test fun besideTheWayOutIsNotOnIt() {
        val r = route(0 to 0, 3000 to 0, 3000 to 400, 0 to 400, cues = listOf(Triple(2000, "SL", "Low Road"), Triple(3000, "R", "Top Road")))
        val rider = Rider(r).to(2800, 0)
        assertEquals(listOf("Low Road"), rider.sounds)
        assertEquals(280, rider.index)
        rider.to(2800, -200).to(2300, -55)                  // leaves the route to the west, comes back beside it
        val from = rider.places.size
        rider.to(1500, -55)                                 // 800 m southwards, 55 m beside the way out
        val beside = rider.places.drop(from)
        assertTrue("beside the way out, riding the other way, the rider is off the route: $beside", beside.all { it == -1 })
        assertEquals("the turn already taken is not announced again", listOf("Low Road"), rider.sounds)
    }

    @Test fun ridingTheRouteBackwardsAnnouncesNothing() {
        val r = route(0 to 0, 2000 to 0, cues = listOf(Triple(500, "L", "First"), Triple(1000, "R", "Second"), Triple(1500, "L", "Third")))
        val rider = Rider(r).to(1200, 0)
        assertEquals(listOf("First", "Second"), rider.sounds)
        rider.to(100, 0)                                    // turned round, back the same way
        assertEquals("turns passed the wrong way are not announced", listOf("First", "Second"), rider.sounds)
        rider.to(700, 0)                                    // and round again: now it is ahead once more
        assertEquals(listOf("First", "Second", "First"), rider.sounds)
    }

    /** Routes often turn within the first 100 m. */
    @Test fun aTurnInTheFirstMetresIsCountedDown() {
        val r = route(0 to 0, 60 to 0, 60 to 2000, cues = listOf(Triple(60, "R", "Upper Meadow Road")))
        val rider = Rider(r)
        rider.look()
        assertEquals(0, rider.index)
        rider.to(30, 0)
        assertEquals("30 m ridden along the route is 30 m along it", 3, rider.index)
        assertEquals(listOf("Upper Meadow Road"), rider.sounds)
        rider.to(60, 0).to(60, 200)
        assertEquals(26, rider.index)
    }

    /** A loop ends where it starts: before anything is ridden that place is the start, however long the route. */
    @Test fun homeIsTheStartOfALoop() {
        val r = route(0 to 0, 1000 to 0, 1000 to 1000, 0 to 1000, 0 to 0)
        val rider = Rider(r)
        rider.look(); rider.look()
        assertEquals(0, rider.index)
        rider.to(100, 0)
        assertEquals(10, rider.index)
    }

    /** Out and home along the same road, with a loop between that the rider cuts short: rejoining the shared road homewards is the leg home. */
    @Test fun afterAShortCutTheSharedRoadIsTheWayHome() {
        val r = route(0 to 0, 2000 to 0, 2000 to 2000, 4000 to 2000, 4000 to 0, 2000 to 0, 0 to 0)       // 2 km stem, 8 km loop, the stem again
        val rider = Rider(r).to(2000, 0).to(2000, 400)      // up the stem and 400 m into the loop
        assertEquals(240, rider.index)
        rider.to(1700, 400).to(1700, 100).to(1500, 0)       // leaves it, cuts back to the stem
        rider.to(1000, 0)                                   // and rides it homewards
        assertEquals("on the stem, riding home, the place is on the last leg", 1100, rider.index)
    }

    /**
     * Yesterday's ride was never ended by hand; today a route is chosen before rolling off, and then yesterday's ride
     * is ended by the app: that must take yesterday's route with it, not the one just chosen.
     */
    @Test fun aRouteChosenForTheRideBeginningOutlivesTheEndOfTheLastOne() {
        val lastMoved = 1_000_000L
        assertTrue(Routes.endsWithRide("button", chosenAt = lastMoved + 500, lastMovingAt = lastMoved))
        assertTrue(Routes.endsWithRide("after 436 min standing", chosenAt = lastMoved - 3_600_000, lastMovingAt = lastMoved))
        assertTrue(Routes.endsWithRide("after 436 min standing", chosenAt = 0, lastMovingAt = lastMoved))
        org.junit.Assert.assertFalse(Routes.endsWithRide("after 436 min standing", chosenAt = lastMoved + 26_000_000, lastMovingAt = lastMoved))
    }

}
