package dev.karooride

import java.util.Locale

/**
 * How bright the screen is, from the light sensor. At the system's usual 15 of 255 the colours are hard to see in the
 * midday sun, but the backlight is also the largest thing the app can switch: measured 41 mA for the screen at that
 * level, 105 mA at half and 168 mA at full, in a ride of about 125 mA. So: bright only while the light asks for it,
 * and nothing the rider has to set or remember.
 *
 * Pure: [lux] takes the sensor's readings, [tick] says what the window should have now. RideService owns the sensor
 * (registered while the screen is on), MainActivity the window and the ticking. All on the main thread.
 *
 * **Lux here is what the Karoo's sensor says, not what a lux meter would.** The sensor (`ltrx130a`, under the bezel)
 * reads 10–20 at an indoor desk and 1,000–14,000 outdoors at noon with the sun 30° up, where a lux meter would say
 * 100–500 and 10,000–100,000: roughly a fifth to a tenth. The bands below are in the sensor's numbers.
 *
 *  - Bands, not a curve: six levels ([LEVEL]), each entered at its [UP_LUX] and left only under [DOWN_FACTOR] of it.
 *    Light that wanders around a threshold changes nothing, and the log gets few distinct levels.
 *  - Up fast: the light has to hold above a threshold for [BRIGHTEN_MS] (a glint does nothing), then the level rises
 *    at [UP_PER_S] (the whole range in about a second).
 *  - Down slowly: only when there was no reading above the leaving threshold for [DIM_MS] (the shade of trees along a
 *    road never gets there), then at [DOWN_PER_S].
 *  - Covered: all but dark (under [COVERED_LUX]) while moving by day is a hand, a sleeve or a tunnel; the level is
 *    held for [COVERED_MS] before it gives way.
 *  - The floor is the system's own setting: never below it, and at the floor the window has no override at all. At
 *    night ([Live.night]) the answer is the floor whatever the sensor says; MainActivity's night cap is applied after.
 *  - No reading since the screen came on (a dead sensor): the floor.
 */
class Backlight {
    companion object {
        // --- Everything to tune after a ride is here. ---
        /** The sensor's lux from which each band is entered. Band 0 is the floor (the system's setting). */
        val UP_LUX = floatArrayOf(0f, 150f, 600f, 2_000f, 5_000f, 10_000f)
        /** The window's brightness in each band, of the panel's full brightness. */
        val LEVEL = floatArrayOf(0f, 0.12f, 0.24f, 0.40f, 0.60f, 0.80f)
        /** A band is left only when the light is under this share of its entry threshold. */
        const val DOWN_FACTOR = 0.4f
        /** The light must have been over a threshold for this long before the level follows it up. */
        const val BRIGHTEN_MS = 800L
        /** No reading over the leaving threshold for this long before the level follows the light down. */
        const val DIM_MS = 15_000L
        /** Under this, by day and moving, the sensor is taken to be covered ... */
        const val COVERED_LUX = 30f
        /** ... and the level is held this long instead of [DIM_MS]. */
        const val COVERED_MS = 60_000L
        /** Ramps, in window brightness per second: floor to full in 1.2 s, full to floor in 12 s. */
        const val UP_PER_S = 0.8f
        const val DOWN_PER_S = 0.08f
        /** MainActivity ticks this often while a ramp is under way, and [IDLE_MS] otherwise. */
        const val STEP_MS = 100L
        const val IDLE_MS = 500L
        /** A lux value forced from adb ([force]) gives way to the sensor again after this. */
        const val FORCE_MS = 600_000L
        private const val MAX_SAMPLES = 600

        /** The band light of [lux] may raise the level to. */
        fun bandUp(lux: Float): Int = UP_LUX.indexOfLast { lux >= it }.coerceAtLeast(0)
        /** The band the level may stay in while light of [lux] was seen. */
        fun bandStay(lux: Float): Int = UP_LUX.indexOfLast { lux >= it * DOWN_FACTOR }.coerceAtLeast(0)
    }

    private class Sample(val t: Long, val lux: Float)
    private val samples = ArrayDeque<Sample>()
    private var band = 0
    /** No band has been chosen from a reading yet (since the start or [reset]): the first reading chooses at once. */
    private var fresh = true
    private var applied = Float.NaN
    private var lastTick = 0L
    private var loggedTarget = Float.NaN
    private var wasNight = false
    private var forced: Float? = null
    private var forcedUntil = 0L
    private var lastReal = Float.NaN
    private var pendingLog: String? = null

    /** The level the window is on its way to (0..1), as of the last [tick]. */
    var target = 0f; private set
    /** The window is not at [target] yet: tick again in [STEP_MS]. */
    var ramping = false; private set
    /** The sensor's last reading (or the forced one), -1 for none: for the log. */
    val luxNow: Float get() = samples.lastOrNull()?.lux ?: -1f

    /** A reading of the light sensor. [now]: a clock that never goes back (elapsed time), ms. */
    fun lux(now: Long, lux: Float) {
        if (lux.isNaN() || lux < 0f) return
        lastReal = lux
        if (forced == null) add(now, lux)
    }

    /** From adb: take [lux] for the sensor's reading from now on; null gives the sensor its say back. */
    fun force(now: Long, lux: Float?) {
        if (lux == null) { if (forced != null) unforce(now); return }
        forced = lux; forcedUntil = now + FORCE_MS; add(now, lux)
    }

    private fun unforce(now: Long) {
        forced = null
        // The sensor only reports changes: its last reading still stands.
        if (!lastReal.isNaN()) add(now, lastReal)
    }

    /** The screen went off, or something else had the screen (the bench): begin again from the floor. */
    fun reset() {
        samples.clear(); band = 0; fresh = true; applied = Float.NaN; loggedTarget = Float.NaN; forced = null; lastReal = Float.NaN
        target = 0f; ramping = false; pendingLog = null
    }

    private fun add(now: Long, lux: Float) {
        samples.addLast(Sample(now, lux))
        while (samples.size > MAX_SAMPLES) samples.removeFirst()
    }

    /** The lowest or highest reading in force during the last [windowMs] (a reading stands until the next one). */
    private fun extreme(now: Long, windowMs: Long, highest: Boolean): Float {
        val start = now - windowMs
        var out = Float.NaN
        for (i in samples.indices) {
            val inForce = samples[i].t > start || i == samples.lastIndex || samples[i + 1].t > start
            if (!inForce) continue
            val v = samples[i].lux
            out = if (out.isNaN()) v else if (highest) maxOf(out, v) else minOf(out, v)
        }
        return out
    }

    /**
     * What the window's brightness should be now, 0..1. [floor]: the system's setting as a fraction (the answer is
     * never under it; equal to it means "no override"). Call every [STEP_MS] while [ramping], else every [IDLE_MS].
     */
    fun tick(now: Long, floor: Float, night: Boolean, moving: Boolean): Float {
        if (forced != null && now >= forcedUntil) unforce(now)
        // Readings older than the longest window are of no use, except the one still in force at its start.
        while (samples.size > 1 && samples[1].t <= now - COVERED_MS) samples.removeFirst()

        var why = ""
        var deciding = luxNow
        if (samples.isNotEmpty()) {
            val cur = samples.last().lux
            if (fresh) { fresh = false; band = bandUp(cur); why = "start" }
            else {
                val low = extreme(now, BRIGHTEN_MS, highest = false)
                val covered = moving && !night && cur < COVERED_LUX
                val high = extreme(now, if (covered) COVERED_MS else DIM_MS, highest = true)
                val up = bandUp(low); val stay = bandStay(high)
                if (up > band) { band = up; why = "up"; deciding = low }
                else if (stay < band) { band = stay; why = "down"; deciding = high }
            }
        }
        val want = if (night) floor else maxOf(floor, LEVEL[band])
        if (applied.isNaN()) applied = floor
        if (loggedTarget.isNaN()) loggedTarget = floor
        if (want != loggedTarget) {
            if (why == "") why = if (night != wasNight) (if (night) "night" else "day") else "floor"
            pendingLog = "to=%.2f from=%.2f lux=%.0f why=%s".format(Locale.US, want, loggedTarget, deciding, why)
            loggedTarget = want
        }
        wasNight = night
        target = want

        // Towards the target in small steps. A long gap between ticks counts as one step, never as a jump.
        val dt = (now - lastTick).coerceIn(0L, STEP_MS) / 1000f
        lastTick = now
        applied = when {
            applied < want -> minOf(want, applied + UP_PER_S * dt)
            applied > want -> maxOf(want, applied - DOWN_PER_S * dt)
            else -> applied
        }
        ramping = applied != want
        return applied
    }

    /** A line for the log when the target has changed since the last call (`backlight to= from= lux= why=`), else null. */
    fun takeLog(): String? = pendingLog.also { pendingLog = null }
}
