package dev.karooride

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** When a newer build of the app is installed over the air, and when not ([OtaPolicy]). (Robolectric only because org.json is an Android class.) */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OtaTest {
    init { useTestSetup() }

    private val sha = "ab".repeat(32)
    private val offer = OtaOffer(200, "0123abc", sha, 1_500_000)
    /** Asleep after a ride that was ended: the moment an update is meant for. */
    private val quiet = OtaSituation(asleep = true, moving = false, rideOpen = false, workout = false, indoor = false, bench = false, batteryPct = 80, charging = false)
    private val min = 60_000L
    private val t0 = 1_705_800_000_000L

    @Test fun installedOnlyAsleepWithNoRideOpen() {
        assertNull(OtaPolicy.refusal(offer, 190, 0, quiet))
        // Switched on or touched in the last fifteen minutes: the rider is there, or about to leave.
        assertEquals("awake", OtaPolicy.refusal(offer, 190, 0, quiet.copy(asleep = false)))
        // A stop in a ride (asleep after fifteen minutes of standing) is a ride: never.
        assertEquals("ride", OtaPolicy.refusal(offer, 190, 0, quiet.copy(rideOpen = true)))
        assertEquals("moving", OtaPolicy.refusal(offer, 190, 0, quiet.copy(moving = true, rideOpen = true, asleep = false)))
        assertEquals("moving", OtaPolicy.refusal(offer, 190, 0, quiet.copy(moving = true)))
        assertEquals("workout", OtaPolicy.refusal(offer, 190, 0, quiet.copy(workout = true)))
        assertEquals("indoor", OtaPolicy.refusal(offer, 190, 0, quiet.copy(indoor = true)))
        assertEquals("bench", OtaPolicy.refusal(offer, 190, 0, quiet.copy(bench = true)))
    }

    @Test fun onlyAHigherVersionAndEachOnlyOnce() {
        assertEquals("not-newer", OtaPolicy.refusal(offer, 200, 0, quiet))
        assertEquals("not-newer", OtaPolicy.refusal(offer, 201, 0, quiet))            // never down
        assertEquals("tried", OtaPolicy.refusal(offer, 190, 200, quiet))              // tried and still on the old build: not again
        assertEquals("tried", OtaPolicy.refusal(offer, 190, 205, quiet))
        assertNull(OtaPolicy.refusal(offer.copy(versionCode = 201), 190, 200, quiet)) // the server's way to try again: a higher number
        assertEquals("none", OtaPolicy.refusal(null, 190, 0, quiet))
        assertTrue(OtaPolicy.pending(offer, 190, 0))
        assertFalse(OtaPolicy.pending(offer, 200, 0)); assertFalse(OtaPolicy.pending(offer, 190, 200)); assertFalse(OtaPolicy.pending(null, 190, 0))
    }

    @Test fun enoughBatteryOrTheCharger() {
        assertEquals("battery", OtaPolicy.refusal(offer, 190, 0, quiet.copy(batteryPct = 29)))
        assertNull(OtaPolicy.refusal(offer, 190, 0, quiet.copy(batteryPct = 30)))
        assertNull(OtaPolicy.refusal(offer, 190, 0, quiet.copy(batteryPct = 3, charging = true)))
        // The charger excuses the battery and nothing else.
        assertEquals("ride", OtaPolicy.refusal(offer, 190, 0, quiet.copy(charging = true, rideOpen = true)))
        assertEquals("awake", OtaPolicy.refusal(offer, 190, 0, quiet.copy(charging = true, asleep = false)))
    }

    @Test fun theOfferIsExactlyWhatTheServerWrites() {
        val text = """{"commit":"0123abc","file":"app.apk","sha256":"$sha","size":1500000,"version_code":200}"""
        assertEquals(offer, OtaPolicy.parse(text))
        assertNull(OtaPolicy.parse(null)); assertNull(OtaPolicy.parse("")); assertNull(OtaPolicy.parse("[]")); assertNull(OtaPolicy.parse("{}"))
        assertNull(OtaPolicy.parse(text.replace("200", "0"))); assertNull(OtaPolicy.parse(text.replace("200", "-5")))
        assertNull(OtaPolicy.parse(text.replace("200", "99999999999")))               // not an Android version code
        assertNull(OtaPolicy.parse(text.replace("0123abc", "0123abc; rm")))           // the commit goes into the log: hex only
        assertNull(OtaPolicy.parse(text.replace(sha, sha.dropLast(1))))
        assertNull(OtaPolicy.parse(text.replace("1500000", "0"))); assertNull(OtaPolicy.parse(text.replace("1500000", "90000000")))
        assertNull(OtaPolicy.parse(text.replace("\"version_code\":200", "\"version_code\":\"abc\"")))
    }

    @Test fun asleepItLooksAgainOnTheChargerAndOnceWhenAnOpenRideIsOver() {
        val open = 120 * min
        // On the charger: every half hour, whatever else.
        assertEquals(OtaPolicy.NAP_MS, OtaPolicy.napIn(t0, charging = true, pending = false, lastMovingAt = 0, openMs = open))
        assertEquals(OtaPolicy.NAP_MS, OtaPolicy.napIn(t0, charging = true, pending = true, lastMovingAt = t0 - 15 * min, openMs = open))
        // Off the charger with nothing waiting: no wake-ups at all.
        assertNull(OtaPolicy.napIn(t0, charging = false, pending = false, lastMovingAt = t0 - 15 * min, openMs = open))
        assertNull(OtaPolicy.napIn(t0, charging = false, pending = false, lastMovingAt = 0, openMs = open))
        // A build is waiting and the ride was not ended: one look a minute after its two hours.
        assertEquals(105 * min + OtaPolicy.AFTER_STALE_MS, OtaPolicy.napIn(t0, charging = false, pending = true, lastMovingAt = t0 - 15 * min, openMs = open))
        // ... and then the ride is over: no further look (the one just made was the chance).
        assertNull(OtaPolicy.napIn(t0 + 106 * min, charging = false, pending = true, lastMovingAt = t0 - 15 * min, openMs = open))
        // No ride open: the sync of the sleep was the chance.
        assertNull(OtaPolicy.napIn(t0, charging = false, pending = true, lastMovingAt = 0, openMs = open))
    }

    @Test fun androidsAnswerInAFixedWord() {
        assertEquals("success", OtaPolicy.statusWord(0)); assertEquals("needs-user", OtaPolicy.statusWord(-1))
        assertEquals("conflict", OtaPolicy.statusWord(5)); assertEquals("unknown", OtaPolicy.statusWord(42))
    }
}
