package dev.karooride

/**
 * The Varia's tail light and the sounds for the road behind. Pure Kotlin: the decisions are made here and tested on
 * the JVM; [Sensors] does the Bluetooth write and [RideService] the beeps.
 */

/** The light modes the RearVue 820 has, with the type byte of the `06 09 01 TT` command (docs/varia-rearvue-820.md, "Lamp"). */
enum class LightMode(val code: Int) {
    /** Steady, 25 lm; Garmin: up to 10 h. */
    SOLID(0x11),
    /** Steady, 8 lm; up to 15 h. */
    PELOTON(0x12),
    /** On and off, 100 lm; up to 24 h. */
    DAY_FLASH(0x13),
    /** Alternates low and high, never dark, 40 lm; up to 11 h. */
    NIGHT_FLASH(0x14),
    /** Light off, radar on; up to 30 h. */
    OFF(0x1f);
    val command get() = byteArrayOf(0x06, 0x09, 0x01, code.toByte())
}

/**
 * Which mode the tail light should be in, and when to tell it. The app owns the light while the radar is connected.
 *
 * Garmin's manual (Varia RearVue 820, "Light Modes", p. 8): "When the tail light is on and the radar detects a
 * vehicle approaching behind you, the flashing pattern changes automatically". So by default the app only picks
 * the base mode for day or night and leaves the reaction to vehicles to the unit: no writes per car, and it keeps
 * working if the Karoo dies. With [appDrivesThreat] the app switches modes itself instead (a calmer base mode and
 * the flash mode while something is behind); that is the fallback should the unit turn out not to react while its
 * mode is set by command.
 */
class LightPolicy(val appDrivesThreat: Boolean = false) {
    companion object {
        /** Writes are at least this far apart ... */
        const val MIN_GAP_MS = 5_000L
        /** ... except the one that answers a vehicle, which may follow sooner. */
        const val THREAT_GAP_MS = 1_000L
        /** The aggressive mode stays this long after the last vehicle was seen. */
        const val THREAT_HOLD_MS = 5_000L
        /** Day or night must have held this long before the light follows (dusk, tunnels, a hand over the sensor). */
        const val NIGHT_SETTLE_MS = 60_000L
    }

    private var night: Boolean? = null          // the debounced flag
    private var nightCandidateSince = 0L
    private var threatUntil = 0L
    private var asserted: LightMode? = null
    private var assertedSession = 0
    private var lastWriteAt = Long.MIN_VALUE / 2
    private var everAsserted = false
    private var buttonPressed = false

    fun mode(night: Boolean, threat: Boolean): LightMode = when {
        !appDrivesThreat -> if (night) LightMode.NIGHT_FLASH else LightMode.DAY_FLASH
        night -> if (threat) LightMode.NIGHT_FLASH else LightMode.PELOTON
        else -> if (threat) LightMode.DAY_FLASH else LightMode.NIGHT_FLASH
    }

    /**
     * Call once a second. [session] counts the radar's connections that are ready for a write (0 = not connected);
     * [threat] is whether the radar reports a vehicle right now. Returns the mode to write and why, or null.
     * After the write was handed to Bluetooth call [written]; if it could not be, call [failed].
     */
    fun tick(now: Long, session: Int, nightNow: Boolean, threat: Boolean, moving: Boolean = true): Pair<LightMode, String>? {
        if (night == null) { night = nightNow; nightCandidateSince = 0 }
        else if (nightNow == night) nightCandidateSince = 0
        else { if (nightCandidateSince == 0L) nightCandidateSince = now; if (now - nightCandidateSince >= NIGHT_SETTLE_MS) { night = nightNow; nightCandidateSince = 0 } }
        if (threat) threatUntil = now + THREAT_HOLD_MS
        if (session == 0) return null
        // The light is only ever commanded on a ride that is moving: never on a parked bike.
        if (!moving) return null
        val threatActive = now < threatUntil
        val want = mode(night == true, threatActive)
        val why = when {
            session != assertedSession -> if (everAsserted) "reconnect" else "connect"
            buttonPressed -> "button"
            want == asserted -> return null
            assertedNight != (night == true) -> if (night == true) "night" else "day"
            else -> if (threatActive) "vehicle" else "clear"
        }
        // Answering a vehicle must not wait behind the ordinary spacing; everything else can.
        val escalation = appDrivesThreat && threatActive && !assertedThreat && session == assertedSession && !buttonPressed
        if (now - lastWriteAt < (if (escalation) THREAT_GAP_MS else MIN_GAP_MS)) return null
        proposedNight = night == true; proposedThreat = threatActive
        return want to why
    }
    private var assertedNight = false
    private var assertedThreat = false
    private var proposedNight = false
    private var proposedThreat = false

    fun written(now: Long, session: Int, mode: LightMode) {
        asserted = mode; assertedSession = session; lastWriteAt = now; everAsserted = true; buttonPressed = false
        assertedNight = proposedNight; assertedThreat = proposedThreat
    }
    fun failed(now: Long) { lastWriteAt = now }

    /** The unit's own button changed the mode (its mode-state record names another slot): put ours back. */
    fun unitChanged() { buttonPressed = true }
}

/**
 * The sounds for the road behind: an alert when a vehicle arrives on a lonely road, silence in traffic, and an
 * all-clear. The all-clear belongs to the alert and is played once after it, when the radar has shown an empty road
 * for [settleMs] AND every car since the alert was seen going past.
 *
 * An empty list alone does not mean an empty road. The radar sees what closes in: a car that settles behind at the
 * bike's speed is gone from its list. On nine rides the list went empty 151 times, 78 of them with the last car never
 * past. Such a road is not known to be empty, and nothing is said.
 */
class RoadWatch(private val lonelyMs: Long = 30_000, private val settleMs: Long = 4_000) {
    companion object {
        /** An all-clear that could only be given this long after the last vehicle is not given at all (the radar was away). */
        const val STALE_MS = 60_000L
        /** The unit drops a car a few metres before or after it is level: this near, or there within a second, it went past. */
        const val PASSED_M = 12
        private const val REACH_M = 3.0
        /** Not in the list for this long: lost. A new number within [SAME_M] of it soon after is the same car again. */
        const val LOST_MS = 1_000L
        const val SAME_MS = 10_000L
        const val SAME_M = 25
        const val UNSURE_MS = 20_000L
    }
    private class Seen(var at: Long, var distanceM: Int, var closingKmh: Int) {
        fun passed() = distanceM <= PASSED_M || distanceM - closingKmh / 3.6 <= REACH_M
    }
    private var present = false
    private var lastVehicleAt = Long.MIN_VALUE / 2
    private var armed = false
    private val seen = HashMap<Int, Seen>()
    /** Cars of this alert that went out of sight without going past. */
    private val lurking = HashMap<Int, Seen>()

    /** Call with the vehicles of every radar frame. Returns "radar" (alert), "clear" or null. */
    fun frame(now: Long, vehicles: List<Vehicle>): String? {
        if (vehicles.isNotEmpty()) {
            val alert = !present && now - lastVehicleAt > lonelyMs
            present = true; lastVehicleAt = now
            if (alert) { seen.clear(); lurking.clear() }
            lose(now, vehicles.mapTo(HashSet()) { it.id })
            for (v in vehicles) {
                if (v.id !in seen) (if (v.id in lurking) v.id else lurking.entries.firstOrNull { now - it.value.at < SAME_MS && kotlin.math.abs(it.value.distanceM - v.distanceM) < SAME_M }?.key)?.let { lurking.remove(it) }
                seen[v.id] = Seen(now, v.distanceM, v.closingKmh)
            }
            if (alert) { armed = true; return "radar" }
            return null
        }
        present = false
        lose(now, emptySet())
        if (armed && now - lastVehicleAt >= settleMs) {
            armed = false
            if (now - lastVehicleAt <= STALE_MS && lurking.isEmpty()) return "clear"
        }
        return null
    }

    /** A car went out of sight behind in the last [UNSURE_MS] without going past: the lane does not say "clear" either. */
    fun unsure(now: Long) = lurking.values.any { now - it.at < UNSURE_MS }

    private fun lose(now: Long, here: Set<Int>) {
        val gone = seen.filter { it.key !in here && now - it.value.at > LOST_MS }
        for ((id, s) in gone) { seen.remove(id); if (!s.passed()) lurking[id] = s }
    }

    /** No frame for a while (the link dropped or the radar's list timed out): the road counts as empty for the next alert. */
    fun silent() { present = false }
}

/**
 * Whether the app holds a link to the radar at all. A Karoo that is awake near a parked bike must not connect: every
 * connection wakes the unit and sets its light flashing, and it stays awake after the Karoo lets go (it lost 3 % of
 * its battery in 22 minutes that way).
 *
 * So the link belongs to an outdoor ride that is under way, and to nothing else:
 *  - connect only after real movement: [START_STREAK_S] seconds of it, the same evidence that starts a ride. The
 *    Karoo being awake and the radar advertising is not a reason. Indoors (trainer, a workout by the clock) never.
 *  - standing still, the link is kept for [graceMs] (a traffic light, a photo, a puncture), then given up: the
 *    light is switched off first and the link closed, so nothing of ours is left flashing on a parked bike.
 *    Movement brings it back after [RESUME_STREAK_S] seconds.
 *  - the ride ending, or the Karoo going to sleep: the same, at once.
 * Garmin's manual gives no times: only that the unit "automatically goes into standby mode after you turn off your
 * connected bike computer" (Status LED, p. 17). Five minutes of grace is this app's choice.
 */
class RadarLinkPolicy(private val graceMs: Long = GRACE_MS) {
    companion object {
        const val START_STREAK_S = 10
        const val RESUME_STREAK_S = 5
        const val GRACE_MS = 300_000L
    }
    /** The link should exist now. */
    var wanted = false; private set
    private var underWay = false         // this ride has had the link before (it was given up for standing, not for ending)
    private var streak = 0
    private var lastMovingAt = 0L

    /**
     * Call once a second. [moving]: GPS movement in this second; [indoor]: on the trainer. Returns "connect",
     * "release <why>" or null.
     */
    fun tick(now: Long, moving: Boolean, indoor: Boolean = false): String? {
        streak = if (moving && !indoor) streak + 1 else 0
        if (indoor) return if (wanted) { wanted = false; underWay = false; "release indoor" } else null
        if (!wanted) {
            if (streak < (if (underWay) RESUME_STREAK_S else START_STREAK_S)) return null
            wanted = true; underWay = true; lastMovingAt = now
            return "connect"
        }
        if (moving) { lastMovingAt = now; return null }
        if (now - lastMovingAt < graceMs) return null
        wanted = false
        return "release standing ${(now - lastMovingAt) / 60_000} min"
    }

    /** The ride ended, or the Karoo goes to sleep: give the link up now. Returns "release <why>" or null if there is none. */
    fun end(why: String): String? { underWay = false; streak = 0; if (!wanted) return null; wanted = false; return "release $why" }
}
