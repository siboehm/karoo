package dev.karooride

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * A new route reaches the Karoo within a minute while it is awake: when it looks for a new manifest ([FetchCadence]),
 * when the ROM is told that a ride is on ([Departure]), what may use the network while the bike moves
 * ([FetchCadence.allowed]), and how a route that arrives is offered ([RouteOffers]). One call a second, as in
 * RideService; times are milliseconds on an invented clock.
 */
class FastFetchTest {
    init { useTestSetup() }

    private val yes = { true }
    private val no = { false }
    /** The seconds from [from] until [until] at which a look was asked for. */
    private fun FetchCadence.looks(from: Int, until: Int, moving: Boolean = false, rideState: Boolean = false, online: () -> Boolean = yes, fetchedAt: Long = 0L) =
        (from until until).filter { tick(it * 1000L, moving, rideState, fetchedAt, busy = false, online = online) != null }

    @Test fun awakeAndGettingReadyItLooksEveryMinuteForTwentyMinutesAndThenLeavesItToTheTenMinuteSync() {
        val c = FetchCadence()
        c.active(0)
        val looks = c.looks(0, 3600)
        assertEquals((0 until 20).map { it * 60 }, looks)
        assertEquals("twenty looks, then none", 20, looks.size)
        assertEquals(FetchCadence.Mode.IDLE, c.mode)
    }

    @Test fun aButtonPressOrTheScreenComingOnOpensAnotherTwentyMinutes() {
        val c = FetchCadence()
        c.active(0)
        c.looks(0, 1500)
        assertEquals(FetchCadence.Mode.IDLE, c.mode)
        c.active(1500_000)
        assertEquals(listOf(1500, 1560, 1620), c.looks(1500, 1680))
        assertEquals(FetchCadence.Mode.READY, c.mode)
        // And without anything done to it since it was started: nothing. (RideService says "active" at start and on waking.)
        assertTrue(FetchCadence().looks(0, 600).isEmpty())
    }

    @Test fun ridingWithTheRideStateOnNothingLooks() {
        val c = FetchCadence()
        c.active(0)
        assertTrue(c.looks(0, 1200, moving = true, rideState = true).isEmpty())
        assertEquals(FetchCadence.Mode.RIDING, c.mode)
        // ... however recently a button was pressed.
        c.active(1200_000)
        assertTrue(c.looks(1200, 1300, moving = true, rideState = true).isEmpty())
    }

    @Test fun rollingBeforeTheRomIsToldItLooksEveryHalfMinute() {
        val c = FetchCadence()
        assertEquals(listOf(0, 30, 60, 90, 120, 150), c.looks(0, 180, moving = true, rideState = false))
        assertEquals(FetchCadence.Mode.ROLLING, c.mode)
    }

    @Test fun withoutANetworkNothingLooksAndTheFirstSecondWithOneDoes() {
        val c = FetchCadence()
        c.active(0)
        assertTrue(c.looks(0, 200, online = no).isEmpty())
        assertTrue(c.offline)
        assertEquals(listOf(200, 260), c.looks(200, 300))
        assertFalse(c.offline)
        // Idle or riding it does not even ask whether there is one.
        var asked = 0
        val idle = FetchCadence()
        for (s in 0 until 100) idle.tick(s * 1000L, moving = false, rideState = false, fetchedAt = 0, busy = false) { asked++; true }
        for (s in 100 until 200) idle.tick(s * 1000L, moving = true, rideState = true, fetchedAt = 0, busy = false) { asked++; true }
        assertEquals(0, asked)
    }

    @Test fun aSyncAtWorkOrOneThatHasJustReadTheManifestIsALookToo() {
        val c = FetchCadence()
        c.active(0)
        assertNull(c.tick(0, moving = false, rideState = false, fetchedAt = 0, busy = true, online = yes))
        assertEquals(FetchCadence.Mode.READY, c.tick(1000, moving = false, rideState = false, fetchedAt = 0, busy = false, online = yes))
        // The ten-minute sync read the manifest at 0:45: the next look is a minute after that, not at 1:01.
        assertEquals(listOf(105), c.looks(2, 160, fetchedAt = 45_000))
    }

    @Test fun whileTheBikeMovesOnlyAFetchAndOnlyUntilTheRideStateIsOn() {
        assertTrue(FetchCadence.allowed(moving = false, rideState = false, fetchOnly = false))
        assertTrue(FetchCadence.allowed(moving = false, rideState = true, fetchOnly = false))      // standing in the five minutes after a ride
        assertTrue(FetchCadence.allowed(moving = true, rideState = false, fetchOnly = true))       // the first minutes
        assertFalse("no log goes up while moving", FetchCadence.allowed(moving = true, rideState = false, fetchOnly = false))
        assertFalse("nothing once the ride is on", FetchCadence.allowed(moving = true, rideState = true, fetchOnly = true))
        assertFalse(FetchCadence.allowed(moving = true, rideState = true, fetchOnly = false))
    }

    // --- RIDE_START, which is what makes the ROM switch Wi-Fi off ---

    @Test fun theRomIsToldAfterThreeMinutesOfRidingNotAfterTenSeconds() {
        val d = Departure()
        for (s in 1..179) assertFalse("second $s", d.tick(riding = true, stoodLong = false, fetching = false))
        assertTrue(d.tick(riding = true, stoodLong = false, fetching = false))
        assertEquals(180, d.rolledS)
        // And it stays told for as long as the ride goes on.
        for (s in 1..3600) assertTrue(d.tick(riding = true, stoodLong = false, fetching = false))
    }

    @Test fun aTrafficLightDoesNotStartTheCountAgainButFiveMinutesStandingDo() {
        val d = Departure()
        repeat(100) { d.tick(riding = true, stoodLong = false, fetching = false) }
        repeat(90) { assertFalse(d.tick(riding = false, stoodLong = false, fetching = false)) }       // a light, and the ten seconds until movement counts as riding again
        assertEquals(100, d.rolledS)
        for (s in 1..79) assertFalse(d.tick(riding = true, stoodLong = false, fetching = false))
        assertTrue(d.tick(riding = true, stoodLong = false, fetching = false))
        // Rolling a few metres, then a stop for the tyres: five minutes later the count is gone and the real start has its three minutes.
        val g = Departure()
        repeat(20) { g.tick(riding = true, stoodLong = false, fetching = false) }
        repeat(299) { g.tick(riding = false, stoodLong = false, fetching = false) }
        assertEquals(20, g.rolledS)
        g.tick(riding = false, stoodLong = true, fetching = false)
        assertEquals(0, g.rolledS)
        for (s in 1..179) assertFalse(g.tick(riding = true, stoodLong = false, fetching = false))
        assertTrue(g.tick(riding = true, stoodLong = false, fetching = false))
    }

    @Test fun movementShortOfRidingNeverCounts() {
        val d = Departure()
        repeat(10_000) { assertFalse(d.tick(riding = false, stoodLong = it % 2 == 0, fetching = false)) }
        assertEquals(0, d.rolledS)
    }

    @Test fun aFetchAtWorkWhenTheTimeIsUpGetsOneMoreMinuteAndNoMore() {
        val d = Departure()
        for (s in 1..239) assertFalse("second $s", d.tick(riding = true, stoodLong = false, fetching = true))
        assertTrue("with the fetch still running", d.tick(riding = true, stoodLong = false, fetching = true))
        val e = Departure()
        for (s in 1..200) assertFalse(e.tick(riding = true, stoodLong = false, fetching = true))
        assertTrue("the fetch is done: now", e.tick(riding = true, stoodLong = false, fetching = false))
    }

    @Test fun everyRideStopGivesTheNextRollOffItsMinutesAgain() {
        val d = Departure()
        repeat(400) { d.tick(riding = true, stoodLong = false, fetching = false) }
        d.reset()
        assertEquals(0, d.rolledS)
        assertFalse(d.tick(riding = true, stoodLong = false, fetching = false))
    }

    /**
     * Out of the door, second by second, with the three rules together as RideService joins them: two minutes at the
     * bars, then riding for half an hour. Looks every minute standing, every half minute for the first three minutes
     * of riding, RIDE_START at three minutes, and after it nothing: no look is asked for and none would be allowed.
     */
    @Test fun leavingHome() {
        val cadence = FetchCadence(); val departure = Departure()
        cadence.active(0)
        var rideState = false; var startedAt = -1; var streak = 0
        val standing = ArrayList<Int>(); val rolling = ArrayList<Int>(); val refused = ArrayList<Int>()
        for (s in 0 until 2100) {
            val moving = s >= 120
            when (cadence.tick(s * 1000L, moving, rideState, fetchedAt = 0, busy = false, online = yes)) {
                FetchCadence.Mode.READY -> standing.add(s)
                FetchCadence.Mode.ROLLING -> if (FetchCadence.allowed(moving, rideState, fetchOnly = true)) rolling.add(s) else refused.add(s)
                else -> {}
            }
            streak = if (moving) streak + 1 else 0
            if (departure.tick(riding = streak >= 10, stoodLong = false, fetching = false) && !rideState) { rideState = true; startedAt = s }
            if (moving) assertFalse("no log goes up while moving, second $s", FetchCadence.allowed(moving, rideState, fetchOnly = false))
            if (rideState) assertFalse("nothing at all once the ride is on, second $s", FetchCadence.allowed(moving, rideState, fetchOnly = true))
        }
        assertEquals(listOf(0, 60), standing)
        assertEquals("RIDE_START after ten seconds until movement is riding, and 180 of riding", 120 + 9 + 179, startedAt)
        assertEquals(listOf(120, 150, 180, 210, 240, 270, 300), rolling)
        assertTrue(refused.isEmpty())
        assertEquals(FetchCadence.Mode.RIDING, cadence.mode)
    }

    // --- a route that arrives is offered, never chosen ---

    private val drawn = RouteOffer("7", "High Ridge and back", 71300, 1340)

    @Test fun oneNewRouteIsOfferedSeveralAtOnceAreAListForThePicker() {
        val o = RouteOffers()
        o.arrived(0, listOf(drawn))
        assertEquals(drawn, o.at(0, moving = false))
        val many = RouteOffers()
        many.arrived(0, listOf(drawn, drawn.copy(id = "8")))
        assertNull(many.at(0, moving = false))
        many.arrived(0, emptyList())
        assertNull(many.at(0, moving = false))
    }

    @Test fun standingItStaysRidingItHasHalfAMinuteOfMovement() {
        val o = RouteOffers()
        o.arrived(0, listOf(drawn))
        for (s in 1..600) assertEquals("standing, second $s", 1f, o.at(s * 1000L, moving = false)!!.left)
        // Rolling off ten minutes later: thirty seconds of it are left, and the line runs out with them.
        assertEquals(0.5f, (601..615).map { o.at(it * 1000L, moving = true)!!.left }.last(), 0.001f)
        assertTrue(o.at(620_000, moving = false) != null)
        for (s in 621..634) assertTrue("second $s", o.at(s * 1000L, moving = true) != null)
        assertNull(o.at(635_000, moving = true))
        assertNull(o.take(636_000))
        // Unanswered at the bars it is gone after a quarter of an hour.
        val p = RouteOffers()
        p.arrived(0, listOf(drawn))
        assertTrue(p.at(899_000, moving = false) != null)
        assertNull(p.at(900_000, moving = false))
    }

    @Test fun aPressTakesItOnceAndNotInItsFirstMoment() {
        val o = RouteOffers()
        o.arrived(10_000, listOf(drawn))
        assertNull("a press already on its way was meant for the page", o.take(11_000))
        assertEquals("7", o.at(11_000, moving = true)!!.id)
        assertEquals("7", o.take(11_500))
        assertNull(o.at(12_000, moving = true))
        assertNull(o.take(12_000))
    }

    @Test fun choosingARouteSomeOtherWayEndsTheOffer() {
        val o = RouteOffers()
        o.arrived(0, listOf(drawn))
        o.clear()
        assertNull(o.at(1_000, moving = false)); assertNull(o.take(5_000))
    }

    @Test fun theOfferGivesWayToATurnThatIsNearAndIsNotOnTheTrainer() {
        val s = RideState(offer = drawn, cueDistM = -1)
        assertTrue(s.offerShown())
        assertTrue(s.copy(cueDistM = 900).offerShown())
        assertFalse(s.copy(cueDistM = 350).offerShown())
        assertFalse(s.copy(indoor = true).offerShown())
        assertFalse(RideState(cueDistM = -1).offerShown())
    }
}
