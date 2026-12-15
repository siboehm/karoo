package dev.karooride

/**
 * The main thread stood still. Everything the rider sees and everything that is recorded passes through it (the pages,
 * the buttons, GPS, the barometer, what the sensors send), and nothing else in the log says when it did not run. A gap
 * in the log alone is ambiguous: it can also be the wall clock being set forward ([ClockWatch]).
 *
 * The once-a-second tick of [RideService] is scheduled on the clock, so how late it runs is how long the thread was
 * held. More than [AFTER_MS] late is logged: `ui stall ms=<how late> last=<what the tick before it took>`.
 * The clock used stops while the processor sleeps, so a sleeping Karoo is not a stall.
 */
object Stall {
    const val AFTER_MS = 2_000L

    /**
     * The line for a tick that was due at [dueAt] and runs at [now] (both uptime milliseconds; [dueAt] 0: the first
     * tick), or null. [lastTickMs]: how long the tick before it ran.
     */
    fun line(dueAt: Long, now: Long, lastTickMs: Long): String? = if (dueAt != 0L && now - dueAt > AFTER_MS) "ui stall ms=${now - dueAt} last=$lastTickMs" else null
}

/**
 * The wall clock was set. Network time arriving with Wi-Fi moves it by many seconds (between -6 and +30 s measured).
 * Every line of the log is stamped with it, so a step looks like a gap or like lines out of order, and every duration
 * measured with it is wrong by the step: a step of +30 s makes two healthy sensor links look quiet for more than the
 * 15 s limit and closes them. So once a second the wall clock's advance is compared with the clock that cannot be set.
 * A difference above [AFTER_MS] is a step: `clock step ms=<signed>`.
 */
class ClockWatch {
    private var offset = Long.MIN_VALUE
    /** [wall] and [elapsed] (the clock that also runs asleep) read together. Returns the step in ms (signed), 0 for none. */
    fun step(wall: Long, elapsed: Long): Long {
        val now = wall - elapsed
        val by = if (offset == Long.MIN_VALUE) 0L else now - offset
        offset = now
        return if (Math.abs(by) > AFTER_MS) by else 0L
    }
    companion object { const val AFTER_MS = 2_000L }
}
