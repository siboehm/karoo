package dev.karooride

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * "Sync now" from the ride menu ([SyncFlow]): what a press does standing, moving, without Wi-Fi, without
 * an answer, and what the cell shows when something new arrives. Times are milliseconds on an invented clock; the
 * wall clock passed beside it is only ever stored.
 */
class SyncFlowTest {
    init { useTestSetup() }

    private val shown = ArrayList<SyncView>()
    private fun flow(ready: Boolean = true) = SyncFlow(netWaitMs = 30_000, shownMs = 8_000) { shown.add(it) }.apply { restore(ready, fetchedAt = 1_000) }
    private val wall = 1_705_053_840_000L

    /** Stopped two minutes ago: the ROM still holds its ride state and Wi-Fi is off. */
    @Test fun standingInTheTailOfARideEndsTheRideStateWaitsForWifiAndFetches() {
        val f = flow()
        assertEquals(SyncFlow.Press.START_AFTER_RIDE_STOP, f.press(0, moving = false, rideState = true))
        assertEquals(SyncPhase.CONNECTING, f.view.phase)
        assertTrue(f.asked())
        // Wi-Fi is not there yet: the wait is shown as it grows.
        assertEquals(SyncFlow.Wait.WAIT, f.waiting(250, online = false, moving = false))
        assertEquals(SyncFlow.Wait.WAIT, f.waiting(5_750, online = false, moving = false))
        assertEquals(5_750, f.view.waitedMs); assertEquals(30_000, f.view.waitMs)
        // It is (about six seconds after the ride-stop, as measured).
        assertEquals(SyncFlow.Wait.GO, f.waiting(6_000, online = true, moving = false))
        f.fetching(0, 0)
        assertEquals(SyncPhase.FETCHING, f.view.phase); assertFalse(f.asked())
        f.fetching(0, 3); f.fetching(1, 3); f.fetching(3, 3)
        assertEquals(3, f.view.done); assertEquals(3, f.view.total)
        f.fetched(9_000, wall, setOf("route/3721.json"))
        assertEquals(SyncPhase.DONE, f.view.phase); assertEquals(1, f.view.added); assertEquals(wall, f.view.fetchedAt)
        assertTrue(f.view.isFresh("route/3721.json", wall + 60_000)); assertFalse(f.view.isFresh("route/1.json", wall + 60_000))
        // What came stands for eight seconds, then the cell rests; the route stays marked as new for a quarter of an hour.
        f.tick(16_999); assertEquals(SyncPhase.DONE, f.view.phase)
        f.tick(17_000); assertEquals(SyncPhase.IDLE, f.view.phase); assertEquals(0, f.view.added)
        assertTrue(f.view.isFresh("route/3721.json", wall + 14 * 60_000)); assertFalse(f.view.isFresh("route/3721.json", wall + 15 * 60_000))
    }

    @Test fun standingWithNoRideOnAndWifiThereGoesAtOnce() {
        val f = flow()
        assertEquals(SyncFlow.Press.START, f.press(0, moving = false, rideState = false))
        assertEquals(SyncFlow.Wait.GO, f.waiting(10, online = true, moving = false))
        f.fetching(0, 0); f.fetched(900, wall, emptySet())
        // Nothing new: still shown as done, because it was asked for; the time has moved.
        assertEquals(SyncPhase.DONE, f.view.phase); assertEquals(0, f.view.added); assertEquals(wall, f.view.fetchedAt)
    }

    @Test fun movingIsRefusedAndSaysSo() {
        val f = flow()
        assertEquals(SyncFlow.Press.REFUSED, f.press(0, moving = true, rideState = true))
        assertEquals(SyncPhase.CANNOT, f.view.phase); assertEquals(SyncBlock.MOVING, f.view.block)
        assertFalse("nothing is waiting to be served", f.asked())
        f.tick(8_000); assertEquals(SyncPhase.IDLE, f.view.phase); assertEquals(SyncBlock.NONE, f.view.block)
        assertEquals("the last fetch is what it was", 1_000L, f.view.fetchedAt)
    }

    @Test fun ridingOffWhileItWaitsGivesUp() {
        val f = flow()
        f.press(0, moving = false, rideState = true)
        assertEquals(SyncFlow.Wait.WAIT, f.waiting(2_000, online = false, moving = false))
        assertEquals(SyncFlow.Wait.GIVE_UP, f.waiting(2_250, online = false, moving = true))
        assertEquals(SyncBlock.MOVING, f.view.block)
        // And under a fetch: the same.
        val g = flow()
        g.press(0, moving = false, rideState = false); g.waiting(10, online = true, moving = false); g.fetching(4, 51)
        g.failed(20_000, SyncBlock.MOVING)
        assertEquals(SyncPhase.CANNOT, g.view.phase); assertEquals(SyncBlock.MOVING, g.view.block)
    }

    @Test fun noWifiWithinTheBoundIsAFailureThatSaysNoWifi() {
        val f = flow()
        f.press(0, moving = false, rideState = false)
        var t = 0L
        while (t < 30_000) { assertEquals("at $t", SyncFlow.Wait.WAIT, f.waiting(t, online = false, moving = false)); t += 250 }
        assertEquals(29_750, f.view.waitedMs)
        assertEquals(SyncFlow.Wait.GIVE_UP, f.waiting(30_000, online = false, moving = false))
        assertEquals(SyncPhase.CANNOT, f.view.phase); assertEquals(SyncBlock.NO_WIFI, f.view.block)
        assertEquals(1_000L, f.view.fetchedAt)
        f.tick(38_000); assertEquals(SyncPhase.IDLE, f.view.phase)
        // The next press starts a new wait from zero.
        assertEquals(SyncFlow.Press.START, f.press(40_000, moving = false, rideState = false))
        assertEquals(0, f.view.waitedMs)
        assertEquals(SyncFlow.Wait.WAIT, f.waiting(69_000, online = false, moving = false))
    }

    @Test fun wifiButNoAnswerSaysNoAnswer() {
        val f = flow()
        f.press(0, moving = false, rideState = false); f.waiting(10, online = true, moving = false); f.fetching(0, 0)
        f.failed(42_000, SyncBlock.NO_ANSWER)
        assertEquals(SyncPhase.CANNOT, f.view.phase); assertEquals(SyncBlock.NO_ANSWER, f.view.block)
        f.tick(50_000); assertEquals(SyncPhase.IDLE, f.view.phase)
    }

    /** The timer's sync, the one on waking, the one a picker starts: shown at work, never as a failure nobody asked about. */
    @Test fun aSyncNobodyAskedForShowsItsWorkAndWhatIsNewButNotItsFailure() {
        val f = flow()
        f.fetching(0, 0); assertEquals(SyncPhase.FETCHING, f.view.phase)
        f.failed(100, SyncBlock.NO_ANSWER); assertEquals(SyncPhase.IDLE, f.view.phase)
        f.fetching(0, 0); f.fetched(200, wall, emptySet())
        assertEquals("nothing new, nothing asked: only the time moves", SyncPhase.IDLE, f.view.phase); assertEquals(wall, f.view.fetchedAt)
        f.fetching(0, 0); f.fetching(2, 2); f.fetched(300, wall + 600_000, setOf("route/7.json", "workout/tr-88.json"))
        assertEquals(SyncPhase.DONE, f.view.phase); assertEquals(2, f.view.added); assertEquals(setOf("route/7.json", "workout/tr-88.json"), f.view.fresh)
        // A later fetch with nothing new leaves the marks of the last one that had.
        f.tick(9_000); f.fetching(0, 0); f.fetched(9_100, wall + 700_000, emptySet())
        assertTrue(f.view.isFresh("route/7.json", wall + 700_000))
    }

    @Test fun aPressDuringASyncAlreadyAtWorkAdoptsIt() {
        val f = flow()
        f.fetching(0, 0); f.fetching(3, 51)
        assertEquals(SyncFlow.Press.ALREADY, f.press(500, moving = false, rideState = false))
        assertEquals(SyncPhase.FETCHING, f.view.phase); assertEquals(3, f.view.done)
        // Its end is not the press's end: the sync at work may be a look that sends no log
        // ([aPressDuringALookStillEndsInAFullSync]); the full sync queued behind it is what the cell waits for.
        f.fetched(60_000, wall, emptySet())
        assertEquals(SyncPhase.CONNECTING, f.view.phase); assertTrue(f.asked())
        assertEquals(SyncFlow.Wait.GO, f.waiting(60_100, online = true, moving = false))
        f.fetching(0, 0); f.fetched(61_000, wall, emptySet(), more = true)
        assertEquals(SyncPhase.FETCHING, f.view.phase); assertTrue(f.view.sending)
        f.up(SyncUp.SENT, 0, wall, 63_000)
        assertEquals("shown now, new or not", SyncPhase.DONE, f.view.phase)
        // Pressing again while connecting does not start the wait again.
        val g = flow()
        g.press(0, moving = false, rideState = false)
        assertEquals(SyncFlow.Press.ALREADY, g.press(20_000, moving = false, rideState = false))
        assertEquals(SyncFlow.Wait.GIVE_UP, g.waiting(30_000, online = false, moving = false))
    }

    /**
     * The app looks at the manifest about once a minute before a ride (FetchCadence), so the sync at work when the cell
     * is pressed is often only a look, and a look sends no log. Ending the press with it would say done with the ride's
     * log still on the Karoo. So a press always ends in a full sync, and the cell is at work until its logs have gone.
     */
    @Test fun aPressDuringALookStillEndsInAFullSync() {
        val f = flow()
        f.fetching(0, 0)                                                            // a look, nobody asked
        assertEquals(SyncFlow.Press.ALREADY, f.press(1_000, moving = false, rideState = false))
        f.fetched(1_800, wall, setOf("route/9.json"))                               // the look is through, and brought a new route
        assertTrue("still at work: the logs have not gone", f.view.busy); assertFalse(f.view.phase == SyncPhase.DONE)
        // The full sync behind it: there is a network, the manifest is the same, then the logs.
        assertEquals(SyncFlow.Wait.GO, f.waiting(1_900, online = true, moving = false))
        f.fetching(0, 0); f.fetched(2_600, wall + 800, emptySet(), more = true)
        assertTrue(f.view.busy); assertTrue(f.view.sending)
        f.tick(9_000); assertTrue("not done while the logs go up", f.view.busy)
        f.up(SyncUp.SENT, 0, wall + 9_000, 9_500)
        assertEquals(SyncPhase.DONE, f.view.phase); assertFalse(f.view.sending); assertEquals("what the look brought is said at the end", 1, f.view.added)
        f.tick(17_500); assertEquals(SyncPhase.IDLE, f.view.phase)
        // The look fails under the press: the full sync still follows, and it is the one whose end is shown.
        val g = flow()
        g.fetching(0, 0); g.press(0, moving = false, rideState = false); g.failed(500, SyncBlock.NO_ANSWER)
        assertEquals(SyncPhase.CONNECTING, g.view.phase)
        assertEquals(SyncFlow.Wait.WAIT, g.waiting(20_000, online = false, moving = false))
        assertEquals(SyncFlow.Wait.GIVE_UP, g.waiting(30_500, online = false, moving = false)); assertEquals(SyncBlock.NO_WIFI, g.view.block)
        // Every press by hand is like that: fetched is not done until the logs have gone, or cannot go (the rider rides off).
        val h = flow()
        h.press(0, moving = false, rideState = false); h.waiting(10, online = true, moving = false); h.fetching(0, 0); h.fetched(900, wall, emptySet(), more = true)
        assertTrue(h.view.busy)
        h.up(SyncUp.WAITING, 1, 0, 4_000, SyncBlock.MOVING)                         // `drop fail moving`: one log still here
        assertEquals("not a tick: the ride is still on the Karoo", SyncPhase.CANNOT, h.view.phase); assertEquals(SyncBlock.MOVING, h.view.block)
        assertEquals(SyncUp.WAITING, h.view.up); assertEquals(1, h.view.logs)
        // And never for good: a sync that does not report back is given up on after ten minutes.
        val k = flow()
        k.press(0, moving = false, rideState = false); k.waiting(10, online = true, moving = false); k.fetching(0, 0); k.fetched(900, wall, emptySet(), more = true)
        k.tick(600_000); assertTrue(k.view.busy); k.tick(601_000); assertEquals(SyncPhase.DONE, k.view.phase)
        // While the bike moves a press is refused, also with a look at work (logs never go while moving).
        val m = flow()
        m.fetching(0, 0)
        assertEquals(SyncFlow.Press.REFUSED, m.press(0, moving = true, rideState = false)); assertEquals(SyncBlock.MOVING, m.view.block)
    }

    /** Wi-Fi coming back starts a sync of its own ("net"), queued right behind the one that waited for it. */
    @Test fun theSyncThatFollowsOnItsHeelsDoesNotWipeWhatWasJustShown() {
        val f = flow()
        f.press(0, moving = false, rideState = true); f.waiting(6_000, online = true, moving = false)
        f.fetching(0, 0); f.fetched(7_000, wall, setOf("route/9.json"))
        f.fetching(0, 0)
        assertEquals(SyncPhase.DONE, f.view.phase); assertEquals(1, f.view.added)
        f.fetched(7_500, wall + 500, emptySet())
        assertEquals(SyncPhase.DONE, f.view.phase); assertEquals(1, f.view.added); assertEquals(wall + 500, f.view.fetchedAt)
        f.tick(15_000); assertEquals(SyncPhase.IDLE, f.view.phase)
        // The same for a failure that stands there; and a failure of the unseen sync changes nothing.
        f.press(20_000, moving = true, rideState = true)
        f.fetching(0, 0); f.failed(20_500, SyncBlock.NO_ANSWER)
        assertEquals(SyncPhase.CANNOT, f.view.phase); assertEquals(SyncBlock.MOVING, f.view.block)
        // But something new is news whenever it comes.
        f.fetching(0, 0); f.fetched(21_000, wall + 1_000, setOf("workout/w.json"))
        assertEquals(SyncPhase.DONE, f.view.phase); assertEquals(1, f.view.added)
    }

    /**
     * The upload after a ride can take over a minute, and a cell at rest during it looks as if nothing happened.
     * So the sync a ride's end starts is shown from its first second: the wait for Wi-Fi (about 5 s), the logs going up
     * first, the tick; what the server has is fetched behind the tick.
     */
    @Test fun endingARideShowsItsSyncFromTheFirstSecond() {
        val f = flow()
        f.up(SyncUp.SENT, 0, wall - 5_400_000); f.rode()
        assertEquals("ridden since the last upload: not delivered any more", SyncUp.WAITING, f.view.up); assertFalse(f.view.delivered)
        assertTrue(f.ended(0, waitMs = 45_000))
        assertEquals(SyncPhase.CONNECTING, f.view.phase); assertEquals(45_000, f.view.waitMs)
        assertEquals(SyncFlow.Wait.WAIT, f.waiting(4_750, online = false, moving = false))
        assertEquals("its own bound, not the press's 30 s", SyncFlow.Wait.WAIT, f.waiting(40_000, online = false, moving = false))
        assertEquals(SyncFlow.Wait.GO, f.waiting(40_250, online = true, moving = false))
        f.sending(40_300, 0, 2_259_849)
        assertTrue(f.view.busy); assertTrue(f.view.sending); assertFalse("the upload does not make way for itself", f.asked())
        f.sending(46_000, 1_048_576, 2_259_849); assertEquals(1_048_576, f.view.sent); assertEquals(2_259_849, f.view.toSend)
        f.up(SyncUp.SENT, 0, wall, 62_000)
        assertEquals(SyncPhase.DONE, f.view.phase); assertTrue(f.view.delivered); assertEquals(wall, f.view.syncedAt)
        // The manifest after it: unseen behind the tick, only the time moves; with a new route it says so.
        f.fetching(0, 0); assertEquals(SyncPhase.DONE, f.view.phase)
        f.fetching(3, 8); assertEquals(SyncPhase.DONE, f.view.phase)
        f.fetched(63_000, wall + 1_000, setOf("route/9.json"))
        assertEquals(SyncPhase.DONE, f.view.phase); assertEquals(1, f.view.added)
        f.tick(71_000); assertEquals(SyncPhase.IDLE, f.view.phase); assertTrue("and at rest it is still delivered", f.view.delivered)
        // No Wi-Fi within the bound: that is said, and the ride is still marked as waiting.
        val g = flow(); g.up(SyncUp.WAITING, 1, 0)
        g.ended(0, waitMs = 45_000)
        assertEquals(SyncFlow.Wait.GIVE_UP, g.waiting(45_000, online = false, moving = false))
        assertEquals(SyncPhase.CANNOT, g.view.phase); assertEquals(SyncBlock.NO_WIFI, g.view.block); assertEquals(SyncUp.WAITING, g.view.up)
        // The bucket stops answering under the upload: the cloud, not a tick.
        val h = flow(); h.ended(0, waitMs = 45_000); h.waiting(10, online = true, moving = false); h.sending(20, 0, 500)
        h.up(SyncUp.WAITING, 1, 0, 30_000, SyncBlock.NO_ANSWER)
        assertEquals(SyncPhase.CANNOT, h.view.phase); assertEquals(SyncBlock.NO_ANSWER, h.view.block)
        // A look at the manifest was at work when the ride was ended: the full sync comes behind it and is the one shown.
        val k = flow(); k.fetching(0, 0)
        assertTrue(k.ended(0, waitMs = 45_000)); k.fetched(900, wall, emptySet())
        assertEquals(SyncPhase.CONNECTING, k.view.phase); assertTrue(k.asked())
        // A Karoo that cannot fetch has no cell: nothing to show.
        assertFalse(flow(ready = false).ended(0, waitMs = 45_000))
    }

    /** The timer's sync and the one on waking send logs too: seen at work, gone without a mark when through, never a failure. */
    @Test fun anUnaskedUploadIsSeenAtWorkAndLeavesTheRestingState() {
        val f = flow()
        f.fetching(0, 0); f.fetched(100, wall, emptySet()); assertEquals(SyncPhase.IDLE, f.view.phase)
        f.sending(200, 0, 10_815); assertTrue(f.view.busy); assertTrue(f.view.sending)
        f.up(SyncUp.SENT, 0, wall + 1_000, 1_200)
        assertEquals(SyncPhase.IDLE, f.view.phase); assertFalse(f.view.sending); assertTrue(f.view.delivered)
        f.sending(5_000, 0, 100); f.up(SyncUp.WAITING, 1, 0, 6_000)
        assertEquals("nobody asked: no failure shown", SyncPhase.IDLE, f.view.phase); assertEquals(SyncUp.WAITING, f.view.up)
        // The cell is pressed while such an upload runs: it runs out, and the full sync asked for follows.
        f.sending(7_000, 0, 100)
        assertEquals(SyncFlow.Press.ALREADY, f.press(7_100, moving = false, rideState = false))
        f.up(SyncUp.SENT, 0, wall + 2_000, 8_000)
        assertEquals(SyncPhase.CONNECTING, f.view.phase); assertTrue(f.asked())
    }

    @Test fun aKarooThatCannotFetchRefusesWithoutAWord() {
        val f = flow(ready = false)
        shown.clear()
        assertEquals(SyncFlow.Press.REFUSED, f.press(0, moving = false, rideState = true))
        assertEquals(SyncPhase.IDLE, f.view.phase); assertTrue(shown.isEmpty())
    }

    /** The sync thread is held up (a request to the bucket that hangs): the cell must not stand at "connecting" for good. */
    @Test fun aPressNobodyServesIsGivenUpOn() {
        val f = flow()
        f.press(0, moving = false, rideState = false)
        f.tick(49_999); assertEquals(SyncPhase.CONNECTING, f.view.phase)
        f.tick(50_000); assertEquals(SyncPhase.CANNOT, f.view.phase); assertEquals(SyncBlock.NO_ANSWER, f.view.block)
        // When the thread does come to it, it syncs as any unasked sync would: with a network, and silently without.
        assertEquals(SyncFlow.Wait.GO, f.waiting(55_000, online = true, moving = false))
        assertEquals(SyncFlow.Wait.GIVE_UP, f.waiting(55_000, online = false, moving = false))
        assertEquals(SyncFlow.Wait.GIVE_UP, f.waiting(55_000, online = true, moving = true))
        assertEquals(SyncBlock.NO_ANSWER, f.view.block)
    }

    @Test fun whatIsNewIsWhatWasNotThereBefore() {
        val before = setOf("route/101.json", "route/102.json", "workout/a.json")
        assertEquals(setOf("route/103.json", "workout/b.json"), SyncFlow.added(before, setOf("route/101.json", "route/103.json", "workout/a.json", "workout/b.json", "settings.json", "routes.json")))
        assertTrue("a route that went away, or changed, is not a new one", SyncFlow.added(before, setOf("route/101.json")).isEmpty())
    }

    @Test fun everyChangeIsPublishedOnceAndTheLogsHaveTheirOwnLine() {
        val f = flow()
        shown.clear()
        f.up(SyncUp.WAITING, 2, 0); f.up(SyncUp.WAITING, 2, 0)
        assertEquals(1, shown.size); assertEquals(2, shown[0].logs)
        f.press(0, moving = false, rideState = false)
        f.up(SyncUp.CONFIRMED, 0, wall)
        assertEquals("the logs' state does not disturb the sync's", SyncPhase.CONNECTING, f.view.phase); assertEquals(SyncUp.CONFIRMED, f.view.up)
        assertEquals(f.view, shown.last())
    }
}
