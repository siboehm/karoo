package dev.karooride

/**
 * What each sound is: notes as (frequency in Hz, or null for silence) to milliseconds, played by [Beeper].
 *
 * The beeper has no volume, but it is far quieter away from its resonance (about 3 kHz) and with short notes; notes of
 * 0.2–0.3 s around 2–3 kHz are too loud for everyday use. Gear and turn are low, short pips, quiet enough to hear
 * often; only the radar keeps a note meant to cut through. "front" (the next shift is a front shift) is two ticks at
 * the turn pip's level, a little higher. "clear" (the cars behind are gone) is one longer, lower note. "honk" is the
 * left hood button: a horn, deliberately loud, and the one sound that ignores mute.
 *
 * The workout's sounds are at the turn pip's level and each has a shape of its own ([shape] is what the ear can tell
 * apart; no two sounds may share one):
 *  - "wocount": one pip a second for the last three seconds of a step the clock will end: higher than the turn's.
 *  - "wostep": the long pip the countdown lands on when the next step is not work.
 *  - "wostart": work begins (or goes on after a hold): three notes rising, the last one long. The highest-gear sound
 *    also rises, but has two notes and stops where this one's second note is.
 *  - "woend": work is over: the same three falling. The lowest-gear sound falls too: two notes, an octave lower.
 *  - "woready": the recovery has run out and the interval waits for the rider: two slow, low, equal notes. "front" is
 *    also a double, but of ticks a third as long, three times as close together, and higher.
 * Nothing sounds while an interval is on hold.
 */
object Sounds {
    val PATTERNS: Map<String, Array<Pair<Int?, Int>>> = mapOf(
        "lowest" to arrayOf(520 to 60, null to 70, 420 to 90),
        "highest" to arrayOf(700 to 60, null to 70, 880 to 90),
        "turn" to arrayOf(620 to 50),
        "front" to arrayOf(760 to 30, null to 50, 760 to 30),
        "radar" to arrayOf(1400 to 140),
        "clear" to arrayOf(480 to 160),
        "honk" to arrayOf(3000 to 230, 2600 to 230, 3000 to 230, 2600 to 230),
        "wocount" to arrayOf(830 to 40),
        "wostep" to arrayOf(830 to 170),
        "wostart" to arrayOf(660 to 50, null to 40, 830 to 50, null to 40, 990 to 130),
        "woend" to arrayOf(990 to 50, null to 40, 830 to 50, null to 40, 660 to 130),
        "woready" to arrayOf(560 to 70, null to 160, 560 to 70),
    )
    /** The sounds that mute does not silence. */
    val IGNORES_MUTE = setOf("honk")

    /** The sound for what a workout just did, or null for silence. */
    fun forWorkout(kind: WorkoutEngine.Kind): String? = when (kind) {
        WorkoutEngine.Kind.COUNT -> "wocount"
        WorkoutEngine.Kind.STEP, WorkoutEngine.Kind.DONE -> "wostep"
        WorkoutEngine.Kind.WORK_START, WorkoutEngine.Kind.RESUME -> "wostart"
        WorkoutEngine.Kind.WORK_END -> "woend"
        WorkoutEngine.Kind.READY -> "woready"
        WorkoutEngine.Kind.HOLD, WorkoutEngine.Kind.NOTE -> null
    }

    /**
     * What tells a sound from the others by ear, without a reference pitch: how many notes, which way they go, how
     * long the notes are (tick under 45 ms, pip under 100, note under 200, horn), how fast they follow each other,
     * and the register of the first one (low under 600 Hz, mid under 1200, high).
     */
    fun shape(name: String): String {
        val notes = PATTERNS.getValue(name).filter { it.first != null }
        val gaps = PATTERNS.getValue(name).filter { it.first == null }.map { it.second }
        val first = notes.first().first!!; val last = notes.last().first!!
        val longest = notes.maxOf { it.second }
        return listOf("${notes.size} notes", if (last > first) "rising" else if (last < first) "falling" else "level",
            if (longest < 45) "ticks" else if (longest < 100) "pips" else if (longest < 200) "long" else "horn",
            if (gaps.isEmpty()) "" else if (gaps.max() < 100) "quick" else "slow",
            if (first < 600) "low" else if (first < 1200) "mid" else "high").filter { it.isNotEmpty() }.joinToString(" ")
    }
}
