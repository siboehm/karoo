package dev.karooride

import kotlin.math.roundToInt

/**
 * One step of a workout (docs/workouts-format.md). Targets are fractions of FTP: [lo]..[hi], or for a ramp
 * ([ramp]) a single target that goes from [lo] at the start to [hi] at the end. [type] is warmup, work, recovery,
 * cooldown or steady.
 */
data class WorkoutStep(val type: String, val s: Int, val lo: Double, val hi: Double, val ramp: Boolean = false, val name: String = "") {
    val work get() = type == "work"
    /** Steps that cannot be under-done: riding easier than a recovery, a warm-up or a cool-down asks for is still doing it. */
    val floorless get() = type == "recovery" || type == "warmup" || type == "cooldown"
    /** The step's intensity as one number: for drawing it, and what a trainer in ERG mode would be told. */
    val mid get() = (lo + hi) / 2
    /** The lowest target the step ever asks for: what "on the power" is measured against. */
    val base get() = minOf(lo, hi)
    /** No target at all: TrainerRoad's free riding, written as 0 % of FTP. Any power is right, nothing is held, and a trainer is let go for it. */
    val free get() = !ramp && hi <= 0.0

    /**
     * The band that counts as on target [t] seconds into the step. TrainerRoad mostly gives one number ("2×20 at
     * 92 %"); nobody holds one number on the road, so a target narrower than [MIN_BAND] is widened to that, around
     * its middle. A ramp's moving target gets the same band.
     */
    fun target(t: Int): Pair<Double, Double> {
        if (free) return 0.0 to 0.0
        val (a, b) = if (!ramp) lo to hi else (lo + (hi - lo) * (t.toDouble() / s.coerceAtLeast(1)).coerceIn(0.0, 1.0)).let { it to it }
        return if (b - a >= MIN_BAND) a to b else ((a + b) / 2).let { (it - MIN_BAND / 2).coerceAtLeast(0.0) to it + MIN_BAND / 2 }       // a ramp may end at 0: no band under it
    }
    companion object { const val MIN_BAND = 0.06 }
}

/** What a step came to. [s]: seconds that counted; [inRange]: of those, seconds inside the target; [held]: seconds on hold, not counted. */
class StepResult(val index: Int, var s: Int = 0, var powerSum: Long = 0, var inRange: Int = 0, var held: Int = 0, var why: String = "", var hrSum: Long = 0, var hrN: Int = 0) {
    val avg get() = if (s == 0) 0 else (powerSum.toDouble() / s).roundToInt()
    /** Mean heart rate over the counted seconds that had one; 0 without. */
    val avgHr get() = if (hrN == 0) 0 else (hrSum.toDouble() / hrN).roundToInt()
}

/**
 * What drives a workout. The engine is the same for the road and the trainer; only this differs.
 *  - [clock]: which seconds count. MOVING: while the bike moves (GPS). PEDALLING: while the cranks turn; it stops
 *    after [WorkoutEngine.PEDAL_PAUSE_S] still seconds (TrainerRoad's own pause works the same way).
 *  - [effortStart]: a hard work step waits (READY) for the rider to get on the power instead of starting by the clock.
 *  - [holdOffPower]: a work step stops counting when the power is gone (junction, descent).
 */
class WorkoutPolicy(val clock: Clock, val effortStart: Boolean, val holdOffPower: Boolean) {
    enum class Clock { MOVING, PEDALLING }
    companion object {
        val OUTDOOR = WorkoutPolicy(Clock.MOVING, effortStart = true, holdOffPower = true)
        /** A trainer holds the power itself: every step starts and ends by the clock. */
        val TRAINER = WorkoutPolicy(Clock.PEDALLING, effortStart = false, holdOffPower = false)
    }
}

/**
 * Runs a workout. Pure Kotlin beside [RideEngine], with no clock of its own: each call of [tick] is one second,
 * with the power and whether the bike is moving and being pedalled. It says which step is on, what its target
 * is in watts, how long is left, and what just happened ([Ev]: for the sounds and the `wo` log lines).
 *
 * On the road ([WorkoutPolicy.OUTDOOR]) time alone does not drive it:
 *  - The step clock runs only while the bike is moving; in a work step also while the rider makes at least
 *    [HOLD_FRACTION] of its lower target, since GPS can lose a moving bike (a poor fix counts as standing).
 *  - A hard work step (lower target at or above [EFFORT_MIN] of FTP) that follows easier riding does not start by
 *    the clock. When the step before it has run out the engine is READY and waits, counting up, until [go] (a
 *    button) or until the rider is on the power. "On the power" is a stretch at or above [ON_FLOOR] of the lower
 *    target (dips of up to [ON_DIPS] seconds forgiven) that after [ON_S] seconds averages [ON_MEAN] of it and is
 *    still at [ON_STILL] in its last three. The step then begins **at the first second of that stretch**, not when
 *    it was recognised: its clock appears already running, and its duration and average cover the whole effort.
 *    Below [EFFORT_MIN] getting on the power cannot be told from riding along, so such steps start by the clock.
 *  - A start by effort is on probation: if after [PROBATION_S] seconds the last ten do not average [ON_STILL] of
 *    the lower target, or the step would go on hold within its first [PROBATION_END_S] seconds, it was a kick
 *    out of a corner or a rise in the road, not an interval, and is taken back (READY again, nothing kept).
 *  - In a work step, power under [HOLD_FRACTION] of the lower target for more than [HOLD_AFTER_S] seconds, or
 *    standing still, puts it on HOLD: those seconds are taken back, the clock stops, and it goes on after
 *    [RESUME_S] seconds back at [ON_STILL], or at a button.
 * The numbers come from replaying recorded outdoor rides.
 */
class WorkoutEngine(val steps: List<WorkoutStep>, val policy: WorkoutPolicy = WorkoutPolicy.OUTDOOR) {
    enum class Phase { RUN, READY, HOLD, DONE }
    enum class Kind { COUNT, STEP, WORK_START, WORK_END, READY, HOLD, RESUME, DONE, NOTE }
    /** Something that happened in a tick: [kind] picks the sound (NOTE, HOLD, RESUME: none), [log] is the rest of a `wo` log line ("" for none). */
    class Ev(val kind: Kind, val log: String)

    companion object {
        const val EFFORT_MIN = 0.85
        const val ON_FLOOR = 0.70
        const val ON_MEAN = 0.90
        const val ON_STILL = 0.85
        const val ON_S = 8
        const val ON_DIPS = 2
        const val PROBATION_S = 30
        const val PROBATION_END_S = 60
        const val HOLD_FRACTION = 0.5
        const val HOLD_AFTER_S = 10
        const val RESUME_S = 3
        /** A button starts the work early only in the last minute of the step before it: earlier it is more likely a slip of the thumb. */
        const val EARLY_S = 60
        const val PEDAL_PAUSE_S = 3
        /** The live number is the mean of this many seconds in and around work steps, where the target is narrow and effort changes fast ... */
        const val LIVE_WORK_S = 3
        /** ... and of this many elsewhere. */
        const val LIVE_S = 10
        /** Leaving the target band takes this much more than entering it, so the colour does not flicker at its edges. */
        const val EDGE = 0.02
    }

    var index = 0; private set
    var phase = Phase.RUN; private set
    /** Seconds counted in the current step. */
    var t = 0; private set
    /** READY: seconds waited for the work step to be started. */
    var waited = 0; private set
    /** READY: seconds of the stretch that may turn out to be the start of the step (0: none). Shown, so that the wait is not blind. */
    val arming get() = if (phase == Phase.READY) candidate.size else 0
    /** Targets are multiplied by this: the ± adjustment a trainer session needs. */
    var intensity = 1.0
    /** Stopped by hand (the trainer page's pause): no second counts until it is taken off again, whatever the clock's own rule says. */
    var paused = false
    val results = ArrayList<StepResult>()
    private var result = StepResult(0)
    private var lowRun = 0; private var lowSum = 0L; private var lowIn = 0
    private var lowHr = 0L; private var lowHrN = 0     // the heart rate counted in those low seconds
    private var highRun = 0
    private val candidate = ArrayList<Int>(); private var dips = 0
    private var probation = false
    private var still = 0
    private var hr = 0
    private val recent = ArrayDeque<Int>()          // the last LIVE_S seconds of power, newest last
    private var running = true
    private var ftp = Zones.DEFAULT_FTP
    private var side = 0                              // -1 below, 0 in, 1 above: the colour, with [EDGE] of stickiness

    init { phase = if (steps.isEmpty()) Phase.DONE else if (gated(0)) Phase.READY else Phase.RUN }

    private fun hard(i: Int) = policy.effortStart && steps[i].work && steps[i].base >= EFFORT_MIN
    /** Whether step [i] waits for the rider instead of starting by the clock. */
    fun gated(i: Int) = i < steps.size && hard(i) && (i == 0 || !steps[i - 1].work)
    private fun watts(fraction: Double) = (fraction * intensity * ftp).roundToInt()
    private fun mean(n: Int): Int = if (recent.isEmpty()) 0 else recent.toList().takeLast(n).average().roundToInt()
    private fun clear() { lowRun = 0; lowSum = 0; lowIn = 0; lowHr = 0; lowHrN = 0; highRun = 0; candidate.clear(); dips = 0 }
    val done get() = phase == Phase.DONE

    /**
     * The power shown, and where the gauge's marker stands: a short mean where a work step is on or about to be (to
     * steer by), the long one otherwise. The colour (under, in, over) and the seconds in range always go by the
     * long one: on replayed rides a 3 s mean strays 35 W from the 30 s mean and would change colour every 4 s,
     * a 10 s mean 21 W; and since a step started by effort is eight seconds old when it appears, the long mean is
     * already full of the effort by then.
     */
    val live: Int get() = mean(if (!done && steps[index].work) LIVE_WORK_S else LIVE_S)

    /** One second. [watts]: the power now; [moving]: the bike is (GPS); [pedalling]: the cranks are; [ftp] turns the targets into watts. */
    fun tick(watts: Int, moving: Boolean, ftp: Int, pedalling: Boolean = watts > 0, heartRate: Int = 0): List<Ev> {
        val out = ArrayList<Ev>()
        if (done) return out
        this.ftp = ftp; hr = heartRate
        val step = steps[index]
        val base = watts(step.base)
        running = !paused && when (policy.clock) {
            // On a work step, power is riding whatever GPS says: RideEngine takes a fix with poor accuracy (under trees)
            // for standing, for 12 s and 34 s at 22 km/h on one ride. Nobody makes half an interval's power standing.
            WorkoutPolicy.Clock.MOVING -> moving || (step.work && base > 0 && watts >= HOLD_FRACTION * base)
            WorkoutPolicy.Clock.PEDALLING -> { still = if (pedalling) 0 else still + 1; still < PEDAL_PAUSE_S }
        }
        recent.addLast(watts); if (recent.size > LIVE_S) recent.removeFirst()
        when (phase) {
            Phase.READY -> {
                if (running) waited++
                val w = if (running) watts else 0
                // The stretch that may be the start: begun by a second at ON_FLOOR, ended by more than ON_DIPS seconds under it.
                if (w >= ON_FLOOR * base) { candidate.add(w); dips = 0 }
                else if (candidate.isNotEmpty()) { if (++dips > ON_DIPS) { candidate.clear(); dips = 0 } else candidate.add(w) }
                if (candidate.size >= ON_S) {
                    // A slow rise: let go of its early seconds until what is left averages ON_MEAN.
                    while (candidate.size >= ON_S && candidate.average() < ON_MEAN * base) candidate.removeAt(0)
                    while (candidate.isNotEmpty() && candidate[0] < ON_FLOOR * base) candidate.removeAt(0)
                    if (candidate.size >= ON_S && candidate.takeLast(3).average() >= ON_STILL * base) start("effort", out)
                }
            }
            Phase.HOLD -> {
                result.held++
                highRun = if (running && watts >= ON_STILL * base) highRun + 1 else 0
                if (highRun >= RESUME_S) start("effort", out)
            }
            Phase.RUN -> if (!running) {
                if (step.work && policy.holdOffPower) hold("stop", out)        // other steps simply wait
            } else {
                count(watts, step)
                if (step.work && policy.holdOffPower) {
                    if (watts < HOLD_FRACTION * base) { lowRun++; lowSum += watts; if (hr > 0) { lowHr += hr; lowHrN++ } } else { lowRun = 0; lowSum = 0; lowIn = 0; lowHr = 0; lowHrN = 0 }
                    if (lowRun > HOLD_AFTER_S) { hold("power", out); return out }
                }
                if (probation && t == PROBATION_S && t < step.s) {       // a step that has run its length is done, not taken back
                    // Still on it? The last ten seconds, not the whole stretch: a kick's first seconds would carry a mean for a minute.
                    if (mean(LIVE_S) < ON_STILL * base) { takeBack(out); return out }
                }
                if (probation && t >= PROBATION_END_S) probation = false
                val left = step.s - t
                if (left <= 0) next("time", out)
                // Three pips into a change the clock makes (and into the end); not into READY, which need not be met on the second.
                else if (left <= 3 && !gated(index + 1)) out.add(Ev(Kind.COUNT, ""))
            }
            Phase.DONE -> {}
        }
        return out
    }

    private fun inRange(w: Int, step: WorkoutStep, at: Int): Boolean { if (step.free) return true; val (lo, hi) = step.target(at); return (step.floorless || w >= watts(lo)) && w <= watts(hi) }

    private fun count(watts: Int, step: WorkoutStep) {
        val inside = inRange(mean(LIVE_S), step, t)
        t++; result.s++; result.powerSum += watts
        if (inside) { result.inRange++; lowIn++ }
        if (hr > 0) { result.hrSum += hr; result.hrN++ }
    }

    /** A work step begins, or goes on after a hold. [by]: effort, or the button that did it (karoo, hood, touch). */
    private fun start(by: String, out: MutableList<Ev>) {
        val resumed = phase == Phase.HOLD
        val step = steps[index]
        // By effort, the seconds that showed the rider on the power are the step's own: it starts where they did.
        val mine: List<Int> = if (by != "effort") emptyList() else if (resumed) recent.toList().takeLast(RESUME_S) else candidate.toList()
        phase = Phase.RUN; clear()
        for (w in mine) { if (inRange(w, step, t)) result.inRange++; t++; result.s++; result.powerSum += w }
        if (resumed) {
            result.held = (result.held - mine.size).coerceAtLeast(0)
            out.add(Ev(Kind.RESUME, "resume n=${index + 1} by=$by held=${result.held}"))
        } else {
            probation = by == "effort"
            val (lo, hi) = step.target(0)
            out.add(Ev(Kind.WORK_START, "start n=${index + 1} type=${step.type} s=${step.s} lo=${watts(lo)} hi=${watts(hi)} by=$by back=${mine.size} waited=${(waited - mine.size).coerceAtLeast(0)}"))
            waited = 0
        }
    }

    private fun hold(why: String, out: MutableList<Ev>) {
        if (probation) { takeBack(out); return }
        // The seconds of low power that led here were not work: take them back.
        val back = minOf(lowRun, t)
        t -= back; result.s -= back; result.powerSum -= lowSum; result.inRange = (result.inRange - lowIn).coerceAtLeast(0); result.held += back
        result.hrSum -= lowHr; result.hrN -= lowHrN
        clear()
        phase = Phase.HOLD
        out.add(Ev(Kind.HOLD, "hold n=${index + 1} why=$why at=$t"))
    }

    /** A start by effort that did not last: as if it had not happened, except for a line in the log. */
    private fun takeBack(out: MutableList<Ev>) {
        out.add(Ev(Kind.READY, "takeback n=${index + 1} s=${result.s} avg=${result.avg}"))
        waited += result.s
        t = 0; result = StepResult(index); probation = false; clear()
        phase = Phase.READY
    }

    private fun close(why: String, out: MutableList<Ev>) {
        result.why = why
        results.add(result)
        val step = steps[index]
        // The range the step asked for over its whole length: a ramp's two ends, whichever way it goes.
        val from = step.target(0); val to = step.target(step.s)
        out.add(Ev(Kind.NOTE, "end n=${index + 1} type=${step.type} s=${result.s} of=${step.s} avg=${result.avg} inrange=${result.inRange} held=${result.held} lo=${watts(minOf(from.first, to.first))} hi=${watts(maxOf(from.second, to.second))} why=$why"))
    }

    /** On to the next step (or to the end). [why]: time, skip, early. */
    private fun next(why: String, out: MutableList<Ev>) {
        val was = steps[index]
        close(why, out)
        index++; t = 0; waited = 0; side = 0; probation = false; clear()
        result = StepResult(index)
        if (index >= steps.size) { phase = Phase.DONE; out.add(Ev(if (was.work) Kind.WORK_END else Kind.DONE, "done s=${results.sumOf { it.s }} held=${results.sumOf { it.held }}")); return }
        val now = steps[index]
        if (gated(index)) { phase = Phase.READY; out.add(Ev(Kind.READY, "ready n=${index + 1}")); return }
        phase = Phase.RUN
        val (lo, hi) = now.target(0)
        // Work after work (an over-under): the figure says which way the target went.
        out.add(Ev(when { now.work && (!was.work || now.mid >= was.mid) -> Kind.WORK_START; was.work -> Kind.WORK_END; else -> Kind.STEP },
            "start n=${index + 1} type=${now.type} s=${now.s} lo=${watts(lo)} hi=${watts(hi)} by=clock"))
    }

    /** Whether a press of the start button would do anything now: what the pages show the button mark for. */
    val canGo: Boolean get() = !done && (phase == Phase.READY || phase == Phase.HOLD ||
        (phase == Phase.RUN && !steps[index].work && index + 1 < steps.size && steps[index + 1].work && steps[index].s - t <= EARLY_S))

    /**
     * The start button ([by]: karoo, hood, touch). READY: the work step starts at the press, whatever the detector
     * was making of things. HOLD: it goes on. In the last [EARLY_S] seconds of the step before a work step: the
     * work starts early. Otherwise nothing.
     */
    fun go(by: String): List<Ev> {
        val out = ArrayList<Ev>()
        if (!canGo) return out
        if (phase == Phase.RUN) { next("early", out); out.removeAt(out.size - 1) }       // not "ready", not "by the clock": it starts by this press
        start(by, out)
        return out
    }

    /** Leaves the current step (menu). A hard work step that follows waits to be started like any other. */
    fun skip(): List<Ev> { val out = ArrayList<Ev>(); if (!done) { out.add(Ev(Kind.NOTE, "skip n=${index + 1} at=$t")); next("skip", out) }; return out }

    /** Back to the start of the current step (menu): what was done of it is closed as a result of its own. */
    fun restart(): List<Ev> {
        val out = ArrayList<Ev>()
        if (done || (phase == Phase.READY && t == 0 && result.held == 0)) return out
        out.add(Ev(Kind.NOTE, "restart n=${index + 1} at=$t"))
        close("restart", out)
        t = 0; waited = 0; probation = false; clear()
        result = StepResult(index)
        phase = if (hard(index)) Phase.READY else Phase.RUN
        if (phase == Phase.READY) out.add(Ev(Kind.READY, "ready n=${index + 1}"))
        return out
    }

    /** The workout is given up (menu, or the ride ended): the step under way is closed. */
    fun stop(why: String): List<Ev> {
        val out = ArrayList<Ev>()
        if (done) return out
        if (result.s > 0 || result.held > 0) close(why, out)
        phase = Phase.DONE
        out.add(Ev(Kind.NOTE, "off why=$why n=${index + 1} s=${results.sumOf { it.s }}"))
        return out
    }

    // --- what the pages draw ---

    /** Counted seconds of the whole workout so far, and planned seconds still to come. */
    val elapsedS get() = results.sumOf { it.s } + result.s
    val remainingS get() = if (done) 0 else (steps[index].s - t).coerceAtLeast(0) + steps.drop(index + 1).sumOf { it.s }

    fun snap(name: String = ""): WorkoutSnap? {
        if (done) return null
        val step = steps[index]
        val (lo, hi) = step.target(t)
        val loW = watts(lo); val hiW = watts(hi)
        val w = live; val slow = mean(LIVE_S)
        // The colour: leaving the band takes a little more than entering it.
        val below = !step.free && !step.floorless && slow < loW * (if (side == 0) 1 - EDGE else 1.0)
        val above = !step.free && slow > hiW * (if (side == 0) 1 + EDGE else 1.0)
        side = if (below) -1 else if (above) 1 else 0
        // The first step of each block of work is an effort: what "3/5" counts (an over-under's halves are one effort, not ten).
        val efforts = steps.indices.filter { steps[it].work && (it == 0 || !steps[it - 1].work) }
        val following = steps.getOrNull(index + 1)
        return WorkoutSnap(name, steps, index, t, phase, running, loW, hiW, side, w, result.avg, (step.s - t).coerceAtLeast(0), waited, arming, result.held,
            if (step.work) efforts.count { it <= index } else efforts.count { it < index } + 1, efforts.size,
            following?.let { watts(it.target(0).first) } ?: 0, following?.let { watts(it.target(0).second) } ?: 0, following?.s ?: 0, following?.type ?: "",
            elapsedS, remainingS, ftp, canGo, watts((lo + hi) / 2), intensity, paused,
            results.map { StepDone(it.index, it.s, it.avg, if (it.s > 0) 100 * it.inRange / it.s else 0, it.avgHr, it.why) }, result.avgHr)
    }

    // --- surviving a restart ---

    /** Everything needed to pick the workout up in the same second of the same step. */
    fun checkpoint(): String = listOf(index, phase.name, t, waited, result.s, result.powerSum, result.inRange, result.held, intensity, result.hrSum, result.hrN, if (paused) 1 else 0).joinToString(",") + ";" +
        results.joinToString("/") { "${it.index}:${it.s}:${it.powerSum}:${it.inRange}:${it.held}:${it.why}:${it.hrSum}:${it.hrN}" }

    /** False (and nothing changed) when [saved] is not a checkpoint of a workout with these steps. */
    fun restore(saved: String): Boolean = try {
        val (head, tail) = saved.split(";", limit = 2).let { it[0].split(",") to it.getOrElse(1) { "" } }
        val i = head[0].toInt(); val p = Phase.valueOf(head[1])
        // 9 fields: an older checkpoint, without heart rate and the pause; 12: with them.
        if ((head.size != 9 && head.size != 12) || i !in 0..steps.size || (i == steps.size) != (p == Phase.DONE)) false else {
            val old = tail.split("/").filter { it.isNotEmpty() }.map { r -> r.split(":").let { StepResult(it[0].toInt(), it[1].toInt(), it[2].toLong(), it[3].toInt(), it[4].toInt(), it[5], it.getOrNull(6)?.toLong() ?: 0, it.getOrNull(7)?.toInt() ?: 0) } }
            index = i; phase = p; t = head[2].toInt(); waited = head[3].toInt()
            result = StepResult(i, head[4].toInt(), head[5].toLong(), head[6].toInt(), head[7].toInt(), "", head.getOrNull(9)?.toLong() ?: 0, head.getOrNull(10)?.toInt() ?: 0); intensity = head[8].toDouble()
            paused = head.getOrNull(11) == "1"
            results.clear(); results.addAll(old)
            recent.clear(); probation = false; clear()
            true
        }
    } catch (e: Exception) { false }
}

/**
 * One frame of a workout for the pages. Watts throughout. [side]: -1 under the target, 0 in it, 1 over it.
 * In READY and HOLD [lo]..[hi] is the target of the work step that is waiting; [waitedS] and [heldS] count up, and
 * [armingS] is how long the rider has now been on the power without the start being certain yet. [workN] of
 * [workCount]: which effort this is, or which comes next. [canGo]: the start button would do something.
 */
data class WorkoutSnap(
    val name: String, val steps: List<WorkoutStep>, val index: Int, val t: Int, val phase: WorkoutEngine.Phase, val running: Boolean,
    val lo: Int, val hi: Int, val side: Int, val live: Int, val stepAvg: Int, val leftS: Int, val waitedS: Int, val armingS: Int, val heldS: Int,
    val workN: Int, val workCount: Int, val nextLo: Int, val nextHi: Int, val nextS: Int, val nextType: String,
    val elapsedS: Int, val remainingS: Int, val ftp: Int, val canGo: Boolean = false,
    /** What a trainer in ERG mode would be set to: the middle of the target as it stands this second (a ramp is followed). */
    val ergW: Int = (lo + hi) / 2, val intensity: Double = 1.0,
    /** Stopped by hand. */
    val paused: Boolean = false,
    /** The steps finished so far, oldest first, and the mean heart rate of the one under way. */
    val results: List<StepDone> = emptyList(), val stepHr: Int = 0,
) {
    val step get() = steps[index]
    /** What to tell the trainer: [ergW], or null where there is nothing to hold (a [WorkoutStep.free] step): then it is let go, not set to 0 W. */
    val ergTarget: Int? get() = ergW.takeIf { it > 0 }
}

/** A finished step as the pages show it: seconds counted, mean power, share of them in range (percent), mean heart rate (0: none), and why it ended. */
data class StepDone(val index: Int, val s: Int, val avg: Int, val inRangePct: Int, val avgHr: Int, val why: String)
