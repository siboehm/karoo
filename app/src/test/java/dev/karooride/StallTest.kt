package dev.karooride

import android.os.Looper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A gap in the log after END RIDE can have two causes that look the same: the main thread held up inside the ANT radio
 * service while it opens channels (1.3 s for the scan, 2.1 s for the trainer, then the Di2's), and the wall clock set
 * forward by about 30 s when Wi-Fi comes back. Both are written down, and the radio is kept off the main thread.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StallTest {
    init { useTestSetup() }

    @Test fun aLateTickIsWrittenDown() {
        assertNull("the first tick has no time it was due", Stall.line(0, 123_456, 0))
        assertNull(Stall.line(10_000, 10_004, 3))
        assertNull("two seconds is the bound, not past it", Stall.line(10_000, 12_000, 3))
        assertEquals("ui stall ms=2001 last=3", Stall.line(10_000, 12_001, 3))
        assertEquals("ui stall ms=3400 last=12", Stall.line(1_000_000, 1_003_400, 12))
    }

    @Test fun aClockThatIsSetIsAStepAndDriftIsNot() {
        val c = ClockWatch()
        assertEquals("the first reading has nothing to be held against", 0L, c.step(1_706_173_559_000, 5_000_000))
        assertEquals(0L, c.step(1_706_173_560_000, 5_001_000))
        assertEquals(0L, c.step(1_706_173_561_040, 5_002_000))                       // 40 ms of drift
        // Network time arriving with the Wi-Fi: 30.5 s forward within one second.
        assertEquals(30_500L, c.step(1_706_173_592_540, 5_003_000))
        assertEquals("said once", 0L, c.step(1_706_173_593_540, 5_004_000))
        // And 6.2 s back. A sleep is no step: both clocks run through it.
        assertEquals(-6_200L, c.step(1_706_173_588_340, 5_005_000))
        assertEquals(0L, c.step(1_706_173_588_340 + 3_600_000, 5_005_000 + 3_600_000))
    }

    /** What ending a ride asks of the radio (the bike forgotten, the outdoor channels back) is not done on the thread that asks. */
    @Test fun theRadioIsNeverWorkedFromTheMainThread() {
        val seen = java.util.concurrent.ConcurrentHashMap<String, Looper>()
        val both = CountDownLatch(2)
        AntDebug.probe = { what -> Looper.myLooper()?.let { if (seen.put(what, it) == null) both.countDown() } }
        try {
            AntDebug.setOutdoor(true)          // RideService.radarLink: the ride is under way ...
            AntDebug.setOutdoor(false)         // ... and ended: the scan's and the trainer's channels are opened again
            AntDebug.setBike(null, false)      // Sensors.forgetBike, from endRide
            assertTrue("the radio's thread took the work", both.await(5, TimeUnit.SECONDS))
            assertNotNull(seen["outdoor"]); assertNotNull(seen["bike"])
            seen.values.forEach { assertNotSame(Looper.getMainLooper(), it) }
        } finally { AntDebug.probe = null }
    }
}
