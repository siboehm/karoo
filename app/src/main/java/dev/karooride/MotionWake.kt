package dev.karooride

/**
 * Waking by itself when the bike moves again. After fifteen idle minutes the Karoo sleeps (GPS, sensors and screen
 * off); without this, a rider who sets off again without touching it records nothing until a button is pressed.
 *
 * What moves: Android's significant-motion sensor (`sns_smd Wakeup` on the Karoo 3, a one-shot wake-up sensor that
 * runs in the sensor hub with the processor asleep, and that Android's own doze already keeps running). It fires on
 * motion that goes on for some seconds, not on a knock. This class decides what a firing means; RideService asks for
 * the sensor and does what is said here. Pure.
 *
 *  - Asked for only while a ride is open: it has moved since it was last ended, and its last movement is less than
 *    [openMs] old (after that the app ends the ride itself). A Karoo on the shelf, in a bag or in the car between
 *    rides has no open ride and is never woken. Not on the charger either: there it is at a desk or in the car.
 *  - A firing wakes the Karoo as a button would, except that the screen stays off and the fifteen idle minutes are not
 *    begun again until riding is seen (GPS movement, cadence or power): then it is [Act.CONFIRMED]. Without any for
 *    [proveMs] it was a bike rolled two metres or knocked over: [Act.SLEEP_AGAIN], and the sensor is asked for again.
 *  - [maxFalse] such wakes in a row and it is not asked for any more until a button is pressed: at most
 *    [maxFalse] × [proveMs] awake for nothing in one stop.
 */
class MotionWake(private val openMs: Long = 2 * 3600_000L, private val proveMs: Long = PROVE_MS, private val maxFalse: Int = MAX_FALSE) {
    enum class Act { NONE, WAKE, CONFIRMED, SLEEP_AGAIN }
    companion object { const val PROVE_MS = 60_000L; const val MAX_FALSE = 5 }

    /** The sensor is asked for: a firing may wake. */
    var armed = false; private set
    /** Woken by motion, and riding has not been seen yet. */
    var proving = false; private set
    var falseWakes = 0; private set
    private var lastMovingAt = 0L
    private var wokeAt = 0L

    private fun why(now: Long, charging: Boolean): String? = when {
        lastMovingAt == 0L -> "no-ride"
        now - lastMovingAt >= openMs -> "ride-stood-${(now - lastMovingAt) / 60_000}min"
        charging -> "charger"
        falseWakes >= maxFalse -> "false-wakes=$falseWakes"
        else -> null
    }

    /**
     * The Karoo goes to sleep. [lastMovingAt]: when the open ride last moved, 0 for none. Returns what to log after
     * `motion `; [armed] says whether to ask for the sensor.
     */
    fun sleep(now: Long, lastMovingAt: Long, charging: Boolean): String {
        this.lastMovingAt = lastMovingAt; proving = false
        val no = why(now, charging)
        armed = no == null
        return if (armed) "armed stood=${(now - lastMovingAt) / 60_000}min false=$falseWakes" else "off $no"
    }

    /** The sensor fired (it is one-shot: [armed] says whether to ask for it again). The text is for the log. */
    fun motion(now: Long, charging: Boolean): Pair<Act, String> {
        if (!armed) return Act.NONE to "ignored not-armed"
        val no = why(now, charging)
        // On the charger it may come off it again within the ride's two hours: asked for again. The rest is final.
        if (no != null) { armed = charging && no == "charger"; return Act.NONE to "ignored $no" }
        armed = false; proving = true; wokeAt = now
        return Act.WAKE to "stood=${(now - lastMovingAt) / 60_000}min"
    }

    /** One second awake after a wake by motion. [riding]: GPS movement, cadence or power in this second. */
    fun tick(now: Long, riding: Boolean): Act {
        if (!proving) return Act.NONE
        if (riding) { proving = false; falseWakes = 0; return Act.CONFIRMED }
        if (now - wokeAt >= proveMs) { proving = false; falseWakes++; return Act.SLEEP_AGAIN }
        return Act.NONE
    }
    /** Seconds from the wake to now, for the log. */
    fun provingS(now: Long) = (now - wokeAt) / 1000

    /** A button, the screen or the cable woke it (or a button was pressed while it was proving): the rider is there. */
    fun touched() { armed = false; proving = false; falseWakes = 0 }
}

/**
 * Keeping the ROM from powering the Karoo off under a ride that is only resting. The ROM switches the Karoo off ten
 * minutes after "no ride, screen off, not on the cable" (RideService.hxRide), and going to sleep says "no ride". A
 * Karoo that is off cannot be woken by anything ([MotionWake] included). So for as long as a sleep is armed to be
 * woken by movement, the ROM is told that a ride is on.
 *
 * The order matters, because in its ride state the ROM also keeps Wi-Fi off: going to sleep says stop (as always),
 * the sync of the sleep runs and ends, and only then is start said, as the last thing before the processor is let go
 * ([synced]). It is taken back ([Do.RELEASE]) when the arming ends: any wake (a button, the cable, movement: the awake
 * Karoo says for itself when a ride is on), or the alarm at the ride's two hours ([until]), after which the ROM may
 * power off as usual. Pure: RideService sends the broadcasts and sets the alarm.
 */
class SleepHold {
    enum class Do { NONE, HOLD, RELEASE }
    /** The ROM has been told "ride" for the sleep's sake. */
    var held = false; private set
    private var waiting = false
    /** Wall-clock time at which the hold ends by itself: the alarm's time. */
    var until = 0L; private set

    /** Asleep now. [armed]: [MotionWake] has asked to be woken by movement. [until]: when the ride's two hours are over. */
    fun sleep(armed: Boolean, until: Long) { waiting = armed; this.until = until }
    /** The sync of the sleep is through (or there is none), and the Karoo is still asleep. HOLD: say start, set the alarm for [until], then let the processor go. */
    fun synced(now: Long): Do { if (!waiting) return Do.NONE; waiting = false; if (now >= until) return Do.NONE; held = true; return Do.HOLD }
    /** Awake again, whatever woke it. */
    fun wake(): Do { waiting = false; return release() }
    /** The alarm: the two hours are over (or it fired for a hold that is gone: nothing). */
    fun alarm(now: Long): Do = if (held && now >= until - 1000) release() else Do.NONE
    private fun release(): Do { if (!held) return Do.NONE; held = false; return Do.RELEASE }
}
