package dev.karooride

/**
 * Keeping the app's use of Bluetooth small enough that the Karoo's Bluetooth stack stays well (docs/karoo-3.md,
 * "Bluetooth"). Pure Kotlin.
 *
 * What this is against: twelve minutes into a ride through town the stack fell behind. The radar's records came 10 s
 * late, then 94 s late; a scan could no longer be registered within Android's 2 s; a connection came up four minutes
 * after it was asked for. The app had two scans running for the whole ride, one of them unfiltered, on a controller
 * without hardware scan filters; and it then made a slow stack into a dead one: links torn down as "quiet" while their
 * data was only late, connection attempts given up after 30 s that came alive minutes later as connections nobody held,
 * a scan start tried four times every 30 s, each try blocking the ride loop for 2 s.
 */

/**
 * When a scan may run. A sensor that was just lost, or a ride that is just beginning, is searched for without pause
 * for [hardMs]. After that whatever is still missing has not been there for five minutes (a bike without a power
 * meter, a strap left at home, a derailleur asleep): it is looked for [onMs] in every [everyMs], which finds a
 * sensor that wakes later within five minutes and leaves the radio and the stack alone for the rest.
 *
 * A scan that could not be registered ([failed]) is not tried again for a minute, then two, four, up to ten: every
 * failed try costs the caller 2 s inside Android.
 */
class ScanCadence(private val hardMs: Long = HARD_MS, private val onMs: Long = ON_MS, private val everyMs: Long = EVERY_MS) {
    companion object {
        const val HARD_MS = 300_000L
        const val ON_MS = 20_000L
        const val EVERY_MS = 300_000L
        const val FAIL_FIRST_MS = 60_000L
        const val FAIL_MAX_MS = 600_000L
        private const val NEVER = Long.MIN_VALUE / 2
    }
    private var hardUntil = NEVER
    private var blockedUntil = NEVER
    /** Registrations that failed in a row. */
    var failures = 0; private set

    /** Something is worth a hard search from now: the app started or woke, a ride began, a link was lost, a bike was forgotten. */
    fun urgent(now: Long) { hardUntil = now + hardMs }
    /** The hard search is over: what is still missing is taken to be not there. */
    fun slow(now: Long) = hardUntil != NEVER && now >= hardUntil
    fun wanted(now: Long): Boolean = now >= blockedUntil && (hardUntil == NEVER || now < hardUntil || (now - hardUntil) % everyMs >= everyMs - onMs)
    fun failed(now: Long) { failures++; blockedUntil = now + minOf(FAIL_FIRST_MS shl (failures - 1).coerceAtMost(4), FAIL_MAX_MS) }
    /**
     * Everything was closed, or the adapter restarted, to let the stack recover ([BleHealth]): the next try is not held
     * back by the failures before that, or nothing would be searched for until up to ten minutes after the cure. A try
     * that fails all the same waits as long as it would have ([failures] stands).
     */
    fun retry() { blockedUntil = NEVER }
    /** A scan has been running without complaint. */
    fun ok() { failures = 0 }
}

/**
 * How long to wait before asking for a connection to one device again. A refusal that comes back at once (statuses
 * 62, 133: the device was not listening just then) is tried again after 2 s, 4 s, ... 30 s. An attempt that got no
 * answer at all in 30 s means the stack is not answering: the next one waits 30 s, 60 s, ... 5 min, so that requests
 * do not pile up in a queue that is already behind.
 */
class ConnectBackoff {
    companion object { const val QUICK_MS = 2_000L; const val QUICK_MAX_MS = 30_000L; const val SILENT_MS = 30_000L; const val SILENT_MAX_MS = 300_000L }
    private val notBefore = HashMap<String, Long>()
    private val quick = HashMap<String, Int>()
    private val silent = HashMap<String, Int>()
    fun may(address: String, now: Long) = now >= (notBefore[address] ?: Long.MIN_VALUE)
    fun refused(address: String, now: Long) { val n = (quick[address] ?: 0) + 1; quick[address] = n; notBefore[address] = now + minOf(QUICK_MS shl (n - 1).coerceAtMost(5), QUICK_MAX_MS) }
    fun unanswered(address: String, now: Long) { val n = (silent[address] ?: 0) + 1; silent[address] = n; notBefore[address] = now + minOf(SILENT_MS shl (n - 1).coerceAtMost(4), SILENT_MAX_MS) }
    /** It connected and data came. */
    fun good(address: String) { quick.remove(address); silent.remove(address); notBefore.remove(address) }
    fun clear() { notBefore.clear(); quick.clear(); silent.clear() }
}

/**
 * Whether the stack is beyond what closing and waiting can mend, and what to do about it. Fed by everything that
 * registers with it; asked once a second.
 *
 *  - [Act.RECOVER]: registrations have been failing for [SICK_MS] and no link has delivered anything for [DEAD_MS]:
 *    close everything the app holds, wait [REST_MS], begin again. At most once in [RECOVER_EVERY_MS].
 *  - [Act.RESTART]: that was done [RESTART_AFTER_MS] ago and nothing is better: switch the Bluetooth adapter off and
 *    on (an ordinary app may on Android 12; Sensors already switches it on when it finds it off). At most once in
 *    [RESTART_EVERY_MS]. It is the last resort because it also takes the ANT radio down for a few seconds.
 * Links that work are never touched: with data arriving nothing is done, whatever fails beside them.
 */
class BleHealth {
    enum class Act { NONE, RECOVER, RESTART }
    companion object {
        const val SICK_MS = 180_000L; const val DEAD_MS = 60_000L; const val REST_MS = 30_000L
        const val RECOVER_EVERY_MS = 300_000L; const val RESTART_AFTER_MS = 300_000L; const val RESTART_EVERY_MS = 900_000L
        /**
         * Failures no further apart than this, with nothing working between them, are one illness. It has to be longer than
         * the longest pause between two tries of a scan ([ScanCadence.FAIL_MAX_MS]). With [SICK_MS] here, a stack that
         * registered nothing at all would be ill for its first three tries only (a minute and two apart); the later tries,
         * four, eight and ten minutes apart, would each begin a new illness that never reached three minutes, so everything
         * would be closed once and the adapter restart would never come.
         */
        const val APART_MS = ScanCadence.FAIL_MAX_MS + 60_000L
        private const val NEVER = Long.MIN_VALUE / 2
    }
    private var failingSince = NEVER
    private var lastFailAt = NEVER
    private var lastDataAt = NEVER
    private var recoveredAt = NEVER
    private var restartedAt = NEVER
    /** Until then nothing is started: the rest after a recovery. */
    var restUntil = NEVER; private set

    /** A scan or a connection could not be registered, or a connection attempt got no answer at all. */
    fun failed(now: Long) { if (failingSince == NEVER || now - lastFailAt > APART_MS) failingSince = now; lastFailAt = now }
    /** A registration worked. */
    fun worked(now: Long) { failingSince = NEVER }
    /** A link delivered something. */
    fun data(now: Long) { lastDataAt = now }
    fun resting(now: Long) = now < restUntil

    fun tick(now: Long): Act {
        // (One failure alone is not "failing": with [APART_MS] as long as it is, a lone attempt without an answer would otherwise close everything three minutes later.)
        if (failingSince == NEVER || lastFailAt == failingSince || now - failingSince < SICK_MS || now - lastFailAt > APART_MS) return Act.NONE
        if (lastDataAt != NEVER && now - lastDataAt < DEAD_MS) return Act.NONE
        if (recoveredAt != NEVER && now - recoveredAt >= RESTART_AFTER_MS && now - restartedAt >= RESTART_EVERY_MS) { restartedAt = now; recoveredAt = now; restUntil = now + REST_MS; return Act.RESTART }
        if (now - recoveredAt >= RECOVER_EVERY_MS) { recoveredAt = now; restUntil = now + REST_MS; return Act.RECOVER }
        return Act.NONE
    }
}
