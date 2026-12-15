package dev.karooride

/**
 * A route drawn minutes before a ride should reach the Karoo in time, even in the first minutes of riding. These three
 * small machines are the Karoo's half of that: when to look for a new manifest ([FetchCadence]), how long a ride that
 * begins keeps its network ([Departure]), and how a route that arrives is put in front of the rider without a menu
 * ([RouteOffers]). All three are pure; RideService feeds them once a second and does what they say.
 */
/**
 * When to look at the server's manifest, beyond the full syncs (start, waking, screen, every ten minutes awake, ride
 * end, sleep). A look fetches the manifest and, only if its sequence number has moved, what is new in it; no log goes
 * up with it.
 *
 * READY: awake and standing, and something was done to the Karoo in the last [readyForMs] (it was started or woken,
 * the screen came on, a button was pressed): the rider is plausibly getting ready. A look every [readyEveryMs].
 * ROLLING: moving, and the ROM has not yet been told that a ride is on ([Departure]), so the network is still
 * there: the first minutes out of the door. A look every [rollingEveryMs].
 * Otherwise nothing: standing with nobody near (the ten-minute sync goes on), or riding with the ride state on.
 */
class FetchCadence(private val readyForMs: Long = READY_FOR_MS, private val readyEveryMs: Long = READY_EVERY_MS, private val rollingEveryMs: Long = ROLLING_EVERY_MS) {
    enum class Mode { IDLE, READY, ROLLING, RIDING }

    /** What it is doing, for the log: one `drop poll mode=` line whenever this changes. */
    var mode = Mode.IDLE; private set
    /** A look was due and there was no network. For the log, once per stretch without one. */
    var offline = false; private set
    private var activeAt = Long.MIN_VALUE / 2
    private var lookedAt = Long.MIN_VALUE / 2

    /** Something was done to the Karoo: started, woken, the screen came on, a button. */
    fun active(now: Long) { activeAt = now }

    /**
     * One second, awake. [rideState]: the ROM has been told a ride is on. [fetchedAt]: when anything last read the
     * manifest, on the same clock as [now], 0 for not yet (a full sync a moment ago is a look too). [busy]: a sync is at work.
     * [online] is asked only when a look is due. Returns the mode to look in now, or null.
     */
    fun tick(now: Long, moving: Boolean, rideState: Boolean, fetchedAt: Long, busy: Boolean, online: () -> Boolean): Mode? {
        mode = when {
            moving && rideState -> Mode.RIDING
            moving -> Mode.ROLLING
            now - activeAt < readyForMs -> Mode.READY
            else -> Mode.IDLE
        }
        val every = when (mode) { Mode.READY -> readyEveryMs; Mode.ROLLING -> rollingEveryMs; else -> { offline = false; return null } }
        if (busy || now - maxOf(lookedAt, if (fetchedAt > 0) fetchedAt else lookedAt) < every) return null
        if (!online()) { offline = true; return null }       // not counted as a look: the first second with a network looks
        offline = false
        lookedAt = now
        return mode
    }

    companion object {
        const val READY_FOR_MS = 20 * 60_000L
        const val READY_EVERY_MS = 60_000L
        const val ROLLING_EVERY_MS = 30_000L

        /**
         * Whether the sync may use the network now. Standing: always. Moving: only to fetch, never to send logs, and
         * only while the ROM's ride state is off: once a ride is on, nothing.
         */
        fun allowed(moving: Boolean, rideState: Boolean, fetchOnly: Boolean): Boolean = !moving || (fetchOnly && !rideState)
    }
}

/**
 * The first minutes of a ride keep their network. The ROM switches Wi-Fi off the moment it is told a ride is on
 * (RIDE_START, see RideService.hxRide). Told at the first movement, it would leave a route published just then no way
 * in. So it is told only once the ride has moved for [delayS] seconds; until then the home Wi-Fi at the door, or a
 * phone's hotspot, can still bring a manifest ([FetchCadence] ROLLING). A fetch that is at work when the time is up is
 * given [holdS] more to finish.
 *
 * Seconds of riding are counted (ten seconds or more of movement on end), not time since the first of them: rolling a
 * few metres and then standing for some minutes leaves the window open for the real start. Standing for the
 * five minutes after which the ride state would end anyway closes the count, as does every RIDE_STOP ([reset]).
 */
class Departure(private val delayS: Int = DELAY_S, private val holdS: Int = HOLD_S) {
    /** Seconds this ride has moved since the ROM's ride state was last off. */
    var rolledS = 0; private set

    /** One second. [riding]: ten or more seconds of movement on end. [stoodLong]: no movement for five minutes (or no ride at all). True: the ROM is to be told now. */
    fun tick(riding: Boolean, stoodLong: Boolean, fetching: Boolean): Boolean {
        if (!riding) { if (stoodLong) rolledS = 0; return false }
        if (rolledS < delayS + holdS) rolledS++
        return rolledS >= delayS + holdS || (rolledS >= delayS && !fetching)
    }

    fun reset() { rolledS = 0 }

    companion object { const val DELAY_S = 180; const val HOLD_S = 60 }
}

/** A route that has just arrived, offered on the ride pages. [left]: how much of its time is left, 1 to 0. */
data class RouteOffer(val id: String, val name: String, val distanceM: Int, val climbM: Int, val left: Float = 1f)

/**
 * Whether the offer is on the page now, and so whether a press takes it: not while a turn is near (the strip is the
 * turn's), not while the same buttons would start an interval, and not on the trainer.
 */
fun RideState.offerShown(): Boolean = offer != null && cueDistM !in 0..dev.karooride.ui.CUE_NEAR_M && workout?.canGo != true && !indoor

/**
 * A route that arrives is offered where the rider is looking: a strip on the ride pages naming it, and for as long as it
 * stands the right hood button or bottom-right takes it. Nothing is ever chosen by itself: unanswered, the offer lapses
 * and the route is in the picker with its NEW chip like any other.
 *
 * Only a fetch that brings exactly one new route makes an offer; several at once (a first sync) are a list, and
 * the picker is the place for a list. Standing, the offer stays for [standingMs]: nothing is in its way then.
 * Riding, it has [movingMs] of movement and is gone, because for that long the hood button does not turn the page.
 * A press counts only once the offer has stood for [armMs]: a press already on its way when the strip appeared was
 * meant for the page.
 */
class RouteOffers(private val movingMs: Long = MOVING_MS, private val standingMs: Long = STANDING_MS, private val armMs: Long = ARM_MS) {
    private var offer: RouteOffer? = null
    private var since = 0L
    private var movedMs = 0L
    private var lastAt = 0L

    /** A fetch brought [routes] that were not on the Karoo before. */
    fun arrived(now: Long, routes: List<RouteOffer>) { if (routes.size == 1) { offer = routes[0]; since = now; movedMs = 0; lastAt = now } }

    /** The offer as it stands at [now], or null. Called once a second and whenever it is needed in between. */
    fun at(now: Long, moving: Boolean): RouteOffer? {
        val o = offer ?: return null
        if (moving) movedMs += (now - lastAt).coerceIn(0, 2_000)
        lastAt = now
        if (movedMs >= movingMs || now - since >= standingMs) { offer = null; return null }
        return o.copy(left = 1f - movedMs.toFloat() / movingMs)
    }

    /** A press of a button that takes the offer: the route's id, and the offer is over; null when there is none to take yet. */
    fun take(now: Long): String? {
        val o = offer ?: return null
        if (now - since < armMs) return null
        offer = null
        return o.id
    }

    /** A route was chosen some other way, or the ride ended: nothing is on offer. */
    fun clear() { offer = null }

    companion object { const val MOVING_MS = 30_000L; const val STANDING_MS = 15 * 60_000L; const val ARM_MS = 1_500L }
}
