package dev.karooride

/**
 * The power bench: the Karoo measures itself. A fixed plan of states, one consumer switched on per step against a
 * quiet baseline, each held for a couple of minutes while the fuel gauge's current is logged once a second. The log
 * then gives the current each consumer draws: its step's mean less the mean of the baselines around it.
 *
 * This file is the plan and its runner, with nothing of Android in it: [BenchRig] is the device (RideService), and
 * in the tests a fake with a fake clock and a fake gauge. The runner is called once a second.
 *
 * Log lines (kind `bench`):
 *   bench start plan=<name> steps=<N> total_s=<s> <gauge>
 *   bench step=<name> begin n=<i> of=<N> base=<lit|dark|none> plan_s=<s> <gauge> <facts>
 *   bench ua=<microamps> [f0=<kHz> f1=...]     once a second between a step's begin and end; each core's frequency
 *   bench step=<name> end n=<i> s=<measured s> <gauge> <facts>
 *   bench end why=<done|button|charger|screen|killed|...> <gauge>
 *   bench refused why=<...>
 * `<gauge>` is `uah=<charge counter> ...` as the rig gives it, `<facts>` what was really so (`screen=on|off`,
 * `bright=<the window's brightness, -1 = the system's level>`, `sysb=<the system's setting>`, `links=`, `online=`,
 * `passive=<fixes that arrived for others since the last line>`, `cpu=<the app's processor ms>`): a step is judged by
 * them, not by its name.
 *
 * Why the plan looks as it does: the system's brightness (setting 15 of 255) draws 23 mA less than the "night" window
 * level 0.2, so the lit baseline is the system level and 0.2 is a step; GPS showed no cost in 100 s, so its step is
 * twice as long; a quarter and half of a core cost 1 and 11 mA, nothing like a line, so a whole core and two whole
 * cores are steps of their own.
 */
enum class BenchScreen { OFF, NIGHT, SYSTEM, HALF, FULL }
/** What is drawn: the plain bench page; the ride page with nothing changing; with its numbers changing once a second; the map following a moving rider; the ride page fed by the ride itself. */
enum class BenchPage { BENCH, RIDE_STATIC, RIDE_1HZ, MAP, RIDE }
/** Bluetooth: nothing; our two scan modes (filtered, balanced or low-latency) with no link; the sensors' own normal operation. */
enum class BenchBle { OFF, SCAN_BALANCED, SCAN_FAST, NORMAL }
/** ANT: nothing; as it is standing or indoors (background scan, trainer and derailleur channels); as on an outdoor ride (the derailleur's searching channel alone). */
enum class BenchAnt { OFF, SCAN, SEARCH }
/** Wi-Fi: off (the ROM's ride state, as on a ride); on and idle; on with a look at the server's manifest every 60 s. */
enum class BenchWifi { OFF, IDLE, LOOK }

data class BenchState(
    val screen: BenchScreen = BenchScreen.OFF,
    val page: BenchPage = BenchPage.BENCH,
    val gps: Boolean = false,
    /** The barometer and the light sensor. */
    val sensors: Boolean = false,
    val ble: BenchBle = BenchBle.OFF,
    val ant: BenchAnt = BenchAnt.OFF,
    val wifi: BenchWifi = BenchWifi.OFF,
    /** Padding lines written to the log, in bytes a second (0 = only the bench's own lines). */
    val recorderBps: Int = 0,
    /** Threads kept busy for this many percent of one core in all: up to 100 one thread, above that one thread per 100. */
    val cpuPct: Int = 0,
    /** The ride loop with the built-in simulator. */
    val ride: Boolean = false,
    /** The wake lock released for the step: the processor may sleep. */
    val sleep: Boolean = false,
)

class BenchStep(val name: String, val state: BenchState, val settleS: Int = BenchPlans.SETTLE_S, val measureS: Int = BenchPlans.MEASURE_S) {
    /** Which baseline this step is measured against: the one with the same screen block. */
    val base: String get() = when { state.sleep || state.ride -> "none"; state.screen == BenchScreen.OFF -> "dark"; else -> "lit" }
    val isBase: Boolean get() = state == BenchPlans.DARK || state == BenchPlans.LIT
}

object BenchPlans {
    const val SETTLE_S = 20
    const val MEASURE_S = 100
    /** A step waits this much longer than its settling time for the rig to be ready (the screen to go off, mostly). */
    const val READY_EXTRA_S = 60
    /** Android switches the screen off only this long after the last button (system setting, 5 min on the Karoo): the dark block comes no sooner. */
    const val SCREEN_TIMEOUT_S = 300
    /** About ten times what a ride writes (some hundred bytes a second), so that it can be seen at all. */
    const val RECORDER_BPS = 4000

    /** Quiet, screen off, processor awake. */
    val DARK = BenchState()
    /** Quiet, the plain bench page at the system's brightness. */
    val LIT = BenchState(screen = BenchScreen.SYSTEM)
    const val GPS_S = 200
    /** Everything as on a ride outdoors by day. */
    val RIDE = BenchState(screen = BenchScreen.SYSTEM, page = BenchPage.RIDE, gps = true, sensors = true, ble = BenchBle.NORMAL, ant = BenchAnt.SEARCH, ride = true)

    private fun lit(n: Int) = BenchStep("lit-base-$n", LIT)
    private fun dark(n: Int, settleS: Int = SETTLE_S) = BenchStep("dark-base-$n", DARK, settleS)

    /** The whole plan: the screen block first (it must outlast the screen's timeout), then the dark block, the sleep, the ride. */
    val DEFAULT: List<BenchStep> = listOf(
        lit(1),
        BenchStep("screen-night", LIT.copy(screen = BenchScreen.NIGHT)),
        BenchStep("screen-50", LIT.copy(screen = BenchScreen.HALF)),
        BenchStep("screen-100", LIT.copy(screen = BenchScreen.FULL)),
        lit(2),
        BenchStep("page-ride-static", LIT.copy(page = BenchPage.RIDE_STATIC)),
        BenchStep("page-ride-1hz", LIT.copy(page = BenchPage.RIDE_1HZ)),
        BenchStep("page-map", LIT.copy(page = BenchPage.MAP)),
        lit(3),
        BenchStep("wifi-idle", LIT.copy(wifi = BenchWifi.IDLE), settleS = 45),
        BenchStep("wifi-look", LIT.copy(wifi = BenchWifi.LOOK), settleS = 5, measureS = 180),
        BenchStep("lit-base-4", LIT, settleS = 30),
        dark(1, settleS = 40),
        BenchStep("cpu-10", DARK.copy(cpuPct = 10)),
        BenchStep("cpu-25", DARK.copy(cpuPct = 25)),
        BenchStep("cpu-50", DARK.copy(cpuPct = 50)),
        BenchStep("cpu-100", DARK.copy(cpuPct = 100)),
        BenchStep("cpu-200", DARK.copy(cpuPct = 200)),
        dark(2),
        BenchStep("recorder", DARK.copy(recorderBps = RECORDER_BPS)),
        BenchStep("gps", DARK.copy(gps = true), settleS = 30, measureS = GPS_S),
        BenchStep("sensors", DARK.copy(sensors = true)),
        dark(3),
        BenchStep("ble-scan-balanced", DARK.copy(ble = BenchBle.SCAN_BALANCED)),
        BenchStep("ble-scan-fast", DARK.copy(ble = BenchBle.SCAN_FAST)),
        BenchStep("ble-normal", DARK.copy(ble = BenchBle.NORMAL), settleS = 30),
        BenchStep("ant-scan", DARK.copy(ant = BenchAnt.SCAN), settleS = 30),
        BenchStep("ant-search", DARK.copy(ant = BenchAnt.SEARCH)),
        dark(4, settleS = 30),
        BenchStep("sleep", DARK.copy(sleep = true), settleS = 0, measureS = 300),
        BenchStep("ride", RIDE, settleS = 30, measureS = 240),
        BenchStep("lit-base-5", LIT, settleS = 30),
    )

    /** A first pass with the screen on throughout (nothing waits for it to go off): baseline, screen levels, GPS, processor, ride. */
    val QUICK: List<BenchStep> = listOf(
        lit(1),
        BenchStep("screen-night", LIT.copy(screen = BenchScreen.NIGHT)),
        BenchStep("screen-100", LIT.copy(screen = BenchScreen.FULL)),
        lit(2),
        BenchStep("gps", LIT.copy(gps = true), settleS = 30, measureS = GPS_S),
        BenchStep("cpu-50", LIT.copy(cpuPct = 50)),
        BenchStep("cpu-100", LIT.copy(cpuPct = 100)),
        lit(3),
        BenchStep("ride", RIDE, settleS = 30, measureS = 240),
        BenchStep("lit-base-4", LIT, settleS = 30),
    )

    fun plan(name: String?): List<BenchStep>? = when (name) { null, "", "default" -> DEFAULT; "quick" -> QUICK; else -> null }
    fun totalS(plan: List<BenchStep>) = plan.sumOf { it.settleS + it.measureS }
}

/** What the screen is to show while the bench runs: nothing in it changes within a step, so that a static page is static. */
data class BenchView(val n: Int, val of: Int, val name: String, val doneAt: String, val screen: BenchScreen, val page: BenchPage)

/** The device, as the runner needs it. */
interface BenchRig {
    /** Milliseconds that also count while the processor sleeps. */
    fun elapsedMs(): Long
    /** The fuel gauge's current now, in microamps as it reports them. */
    fun currentUa(): Int
    /** More for the once-a-second line (` f0=<kHz> ...`: each core's frequency), or nothing. */
    fun sample(): String = ""
    /** `uah=<charge counter>` and whatever else the gauge offers, for the step boundaries. */
    fun gauge(): String
    /** What is really so right now: `screen=on|off links=<n> online=<0|1> cpu=<ms>`. */
    fun facts(): String
    /** Null when a bench may start now; otherwise the reason it may not (`charging`, `ride`, ...). */
    fun refusal(): String?
    fun charging(): Boolean
    /** Puts the device into [state] (everything not named in it off); null: back to normal operation, everything restored. */
    fun apply(state: BenchState?)
    /** Whether [state] has taken hold (the screen is off where it should be). */
    fun ready(state: BenchState): Boolean
    /** Once a second within a step: redraw the page, write the padding, ask for the look. [second] counts from the step's settling. */
    fun second(state: BenchState, second: Int)
    /** Lets the processor sleep and has it woken after [ms]; [wake] holds it awake again. */
    fun sleepFor(ms: Long)
    fun wake()
    fun show(view: BenchView?)
    /** The clock time [inS] seconds from now, as "14:52". */
    fun clockIn(inS: Int): String
    /** Remembered across a kill: a bench was running ([on]) or is over. */
    fun remember(on: Boolean)
    fun log(line: String)
}

class PowerBench(private val rig: BenchRig) {
    var plan: List<BenchStep> = emptyList(); private set
    /** Index of the step being settled or measured, or -1. */
    var at = -1; private set
    val running get() = at >= 0
    /** The state the device is in for the bench right now, or null. */
    val state: BenchState? get() = plan.getOrNull(at)?.state
    private var enteredAt = 0L
    private var beganAt = 0L          // 0 while settling
    private var seconds = 0
    private var asleep = false

    /** Starts [planName]; returns null, or the reason nothing was started (also logged). */
    fun start(planName: String?): String? {
        val p = BenchPlans.plan(planName)
        val why = when { running -> "running"; p == null -> "no-such-plan"; else -> rig.refusal() }
        if (why != null || p == null) { rig.log("bench refused why=$why"); return why }
        plan = p
        rig.remember(true)
        rig.log("bench start plan=${if (p === BenchPlans.QUICK) "quick" else "default"} steps=${p.size} total_s=${BenchPlans.totalS(p)} ${rig.gauge()}")
        enter(0)
        return null
    }

    private fun enter(i: Int) {
        at = i; enteredAt = rig.elapsedMs(); beganAt = 0L; seconds = 0
        val step = plan[i]
        rig.apply(step.state)
        rig.show(BenchView(i + 1, plan.size, step.name, rig.clockIn(BenchPlans.totalS(plan.drop(i))), step.state.screen, step.state.page))
        if (step.settleS == 0) begin(step)
    }

    private fun begin(step: BenchStep) {
        beganAt = rig.elapsedMs()
        rig.log("bench step=${step.name} begin n=${at + 1} of=${plan.size} base=${step.base} plan_s=${step.measureS} ${rig.gauge()} ${rig.facts()}")
        if (step.state.sleep) { asleep = true; rig.sleepFor(step.measureS * 1000L) }
    }

    /** Once a second (and when the sleep step's alarm goes). */
    fun tick() {
        if (!running) return
        if (rig.charging()) { abort("charger"); return }
        val step = plan[at]
        val now = rig.elapsedMs()
        if (beganAt == 0L) {
            rig.second(step.state, seconds++)
            val waited = now - enteredAt
            if (waited < step.settleS * 1000L) return
            if (!rig.ready(step.state) && waited < (step.settleS + BenchPlans.READY_EXTRA_S) * 1000L) return
            begin(step)
            return
        }
        if (now - beganAt >= step.measureS * 1000L) {
            if (asleep) { asleep = false; rig.wake() }
            rig.log("bench step=${step.name} end n=${at + 1} s=${(now - beganAt) / 1000} ${rig.gauge()} ${rig.facts()}")
            if (at + 1 < plan.size) enter(at + 1) else finish("done")
            return
        }
        // Asleep the processor should not get here at all; if it does, the line says that it was awake.
        rig.log("bench ua=${rig.currentUa()}${rig.sample()}")
        if (!asleep) rig.second(step.state, seconds++)
    }

    /** Ends the bench now and restores everything: a button, the charger, the screen switched by hand. */
    fun abort(why: String) { if (running) finish(why) }

    private fun finish(why: String) {
        if (asleep) { asleep = false; rig.wake() }
        at = -1
        rig.apply(null)
        rig.show(null)
        rig.log("bench end why=$why ${rig.gauge()}")
        rig.remember(false)
    }
}

/** Keeps threads busy for [set] percent of one core in all: one thread for up to 100 (that share of every 100 ms), one more for each further 100. */
class BenchLoad {
    /** Each thread's share, percent; a new generation of threads for every change. */
    @Volatile private var pct = 0
    @Volatile private var generation = 0
    val threads get() = Thread.getAllStackTraces().keys.count { it.name == "bench-load" && it.isAlive }
    @Synchronized fun set(percent: Int) {
        val total = percent.coerceIn(0, 400)
        val n = if (total == 0) 0 else (total + 99) / 100
        val mine = ++generation
        pct = if (n == 0) 0 else total / n
        repeat(n) {
            Thread({
                var x = 1.0
                while (generation == mine) {
                    val share = pct
                    val until = System.nanoTime() + share * 1_000_000L
                    while (System.nanoTime() < until && generation == mine) x = Math.sqrt(x + 1.0) * 1.000001
                    if (share < 100) try { Thread.sleep((100 - share).toLong()) } catch (e: InterruptedException) { return@Thread }
                }
            }, "bench-load").apply { isDaemon = true; start() }
        }
    }
}
