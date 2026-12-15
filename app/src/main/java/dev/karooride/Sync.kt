package dev.karooride

/** Where a sync stands, as the SYNC cell of the ride menu shows it. */
enum class SyncPhase { IDLE, CONNECTING, FETCHING, DONE, CANNOT }

/** Why a sync that was asked for by hand did not happen. */
enum class SyncBlock { NONE, MOVING, NO_WIFI, NO_ANSWER }

/**
 * Where the logs stand on their way to the server: some waiting on the Karoo (the last sync left them, or the bike has
 * been ridden since it), all in the bucket, or all acknowledged by the server.
 */
enum class SyncUp { UNKNOWN, WAITING, SENT, CONFIRMED }

/**
 * Everything the SYNC cell draws. Times of day ([fetchedAt], [upAt], [freshAt]) are wall-clock milliseconds, 0 for
 * never; [waitedMs] of [waitMs] is the bounded wait for a network; [done] of [total] the objects of a new manifest
 * (total 0: the manifest itself is being asked for). [added] and [fresh] are the routes and workouts the last fetch
 * brought that were not on the Karoo before, by their role names in the inbox ("route/<id>.json").
 */
data class SyncView(
    /** The Karoo is provisioned to fetch (a read key and its own key): without that there is nothing to ask for. */
    val ready: Boolean = false,
    val phase: SyncPhase = SyncPhase.IDLE,
    val block: SyncBlock = SyncBlock.NONE,
    val waitedMs: Long = 0, val waitMs: Long = 0,
    val done: Int = 0, val total: Int = 0,
    val added: Int = 0,
    val fetchedAt: Long = 0,
    val up: SyncUp = SyncUp.UNKNOWN, val logs: Int = 0, val upAt: Long = 0,
    val fresh: Set<String> = emptySet(), val freshAt: Long = 0,
    /** With [SyncPhase.FETCHING]: the logs are going up ([sent] of [toSend] bytes); a sync that is shown is over when they have. */
    val sending: Boolean = false,
    val sent: Long = 0, val toSend: Long = 0,
) {
    val busy get() = phase == SyncPhase.CONNECTING || phase == SyncPhase.FETCHING
    /** Everything ridden is off the Karoo: in the bucket, or acknowledged by the server. */
    val delivered get() = up == SyncUp.SENT || up == SyncUp.CONFIRMED
    /** When the Karoo and the bucket were last in step: the later of the last fetch and, when nothing waits, the last log going up. 0: never. */
    val syncedAt get() = if (delivered) maxOf(fetchedAt, upAt) else fetchedAt
    /** Whether route or workout [name] came with a fetch in the last [FRESH_MS]: the pickers mark it. */
    fun isFresh(name: String, now: Long) = name in fresh && now - freshAt in 0 until FRESH_MS

    companion object { const val FRESH_MS = 15 * 60_000L }
}

/**
 * The state machine behind the menu's SYNC cell, pure: [Drop]'s thread and the service feed it and do what it says; the
 * menu draws [view]. It exists so that a rider waiting for a route can ask for a sync and see what it is doing.
 *
 * A press while the bike moves is refused, and says so. Otherwise the Karoo's ride state, if it is on only because
 * of the five minutes it outlasts the last movement, is ended so that the ROM switches Wi-Fi back on; a network is
 * waited for, at most [netWaitMs]; then the server's manifest is fetched, with the count of its new objects shown as
 * they arrive. The end of it stays on the cell for [shownMs]: what came, or which link failed (no Wi-Fi, or Wi-Fi
 * but no answer).
 *
 * Syncs nobody asked for (the timer, waking, the route picker opening) pass through the same object, so the cell
 * shows them at work too; their failures are not shown, because nothing was asked.
 *
 * Ending a ride starts a sync by itself, and that one is shown like one asked for ([ended]), so that the cell does not
 * look as if a sync were still pending: the wait for Wi-Fi, the logs going up ([sending], first: the ride is what
 * matters then), and how it ended.
 *
 * Durations are counted on a clock that only runs forward ([now]); times of day are passed beside it ([wall]).
 */
class SyncFlow(private val netWaitMs: Long = NET_WAIT_MS, private val shownMs: Long = SHOWN_MS, private val publish: (SyncView) -> Unit = {}) {
    enum class Press { REFUSED, START, START_AFTER_RIDE_STOP, ALREADY }
    enum class Wait { GO, WAIT, GIVE_UP }

    var view = SyncView(); private set
    private var manual = false       // a press (or a ride's end) is being served: how it ends is shown, failure included
    private var wait = netWaitMs     // how long the one being served waits for a network
    private var pressedAt = 0L
    private var until = 0L           // DONE and CANNOT stand until then
    private var follow = false       // the press took up a sync that was at work unasked: the full one it asked for comes after it
    private var sendingAt = 0L
    private var broughtBefore = 0    // what the fetch brought, shown once the logs have gone

    private fun show(v: SyncView) { if (v != view) { view = v; publish(v) } }
    private fun cannot(now: Long, why: SyncBlock) { manual = false; follow = false; broughtBefore = 0; until = now + shownMs; show(view.copy(phase = SyncPhase.CANNOT, block = why, sending = false)) }
    /** The sync that was at work when the cell was pressed has ended, and was not the one asked for: the cell waits for that one, as after a press. */
    private fun awaitTheFull(now: Long, wall: Long) { follow = false; pressedAt = now
        show(view.copy(phase = SyncPhase.CONNECTING, block = SyncBlock.NONE, waitedMs = 0, waitMs = wait, done = 0, total = 0, added = 0, sending = false, fetchedAt = if (wall > 0) wall else view.fetchedAt)) }

    /** What is known when the app starts: whether fetching is possible at all, when it last happened, and where the logs stood ([up], as of [upAt]). */
    @Synchronized fun restore(ready: Boolean, fetchedAt: Long, up: SyncUp = SyncUp.UNKNOWN, upAt: Long = 0) =
        show(view.copy(ready = ready, fetchedAt = if (fetchedAt > 0) fetchedAt else view.fetchedAt, up = if (view.up == SyncUp.UNKNOWN) up else view.up, upAt = if (view.upAt == 0L) upAt else view.upAt))

    /**
     * The cell was chosen. [moving]: the bike moves now. [rideState]: the ROM has been told a ride is on (so Wi-Fi is
     * off). START and START_AFTER_RIDE_STOP: the caller queues the sync, after sending the ride-stop for the second.
     */
    @Synchronized fun press(now: Long, moving: Boolean, rideState: Boolean): Press {
        if (!view.ready) return Press.REFUSED
        if (moving) { cannot(now, SyncBlock.MOVING); return Press.REFUSED }       // also with a look at work: what a press asks for sends logs, and those never go while moving
        // One is at work. If it is this press's own, nothing changes. If nobody asked for it, it may be a mere look at the
        // manifest ([FetchCadence]) that sends no log: the caller queues a full sync behind it, and the cell stays at
        // work until that one is through, because the end of the look is not the end of what was asked for.
        if (view.busy) { if (!manual) { follow = true; broughtBefore = 0; wait = netWaitMs }; manual = true; return Press.ALREADY }
        begin(now, netWaitMs)
        return if (rideState) Press.START_AFTER_RIDE_STOP else Press.START
    }
    private fun begin(now: Long, waitMs: Long) {
        manual = true; follow = false; broughtBefore = 0; pressedAt = now; wait = waitMs
        show(view.copy(phase = SyncPhase.CONNECTING, block = SyncBlock.NONE, waitedMs = 0, waitMs = waitMs, done = 0, total = 0, added = 0, sending = false))
    }

    /**
     * The ride was ended, and the sync that follows is the caller's to queue: it is shown as one asked for, with
     * [waitMs] for Wi-Fi to come back (the ROM switches it on again when its ride state ends). False on a Karoo that
     * cannot fetch: there is no cell to show it in.
     */
    @Synchronized fun ended(now: Long, waitMs: Long): Boolean {
        if (!view.ready) return false
        if (view.busy) { if (!manual) { follow = true; broughtBefore = 0; wait = waitMs }; manual = true; return true }
        begin(now, waitMs)
        return true
    }

    /** The bike has been ridden since the logs last went up: what was delivered is not everything any more. Once a second while riding. */
    @Synchronized fun rode() { if (view.up != SyncUp.WAITING) show(view.copy(up = SyncUp.WAITING, logs = maxOf(view.logs, 1))) }

    /** Whether a press is waiting to be served: the sync that is running should make way for it. */
    @Synchronized fun asked() = manual && view.phase == SyncPhase.CONNECTING

    /**
     * Called by the sync that serves a press, every fraction of a second until it may go: there is a network (GO), or
     * there is none after [netWaitMs], or the bike has started to move (GIVE_UP, and the cell says which).
     * A sync whose press has meanwhile been given up on (see [tick]) goes ahead unshown if there is a network.
     */
    @Synchronized fun waiting(now: Long, online: Boolean, moving: Boolean): Wait {
        if (!manual || view.phase != SyncPhase.CONNECTING) return if (online && !moving) Wait.GO else Wait.GIVE_UP
        if (moving) { cannot(now, SyncBlock.MOVING); return Wait.GIVE_UP }
        if (online) return Wait.GO
        if (now - pressedAt >= wait) { cannot(now, SyncBlock.NO_WIFI); return Wait.GIVE_UP }
        show(view.copy(waitedMs = now - pressedAt))
        return Wait.WAIT
    }

    /** What a sync ended with is on the cell, and the sync now at work is not one that was asked for: it works unseen. */
    private fun holding() = !manual && (view.phase == SyncPhase.DONE || view.phase == SyncPhase.CANNOT)

    /**
     * The manifest is being asked for ([total] 0), or [done] of its [total] new objects are here. Not shown over the
     * end of another sync that still stands there: Wi-Fi coming back starts a sync of its own right behind the one
     * that waited for it, and that one must not wipe "+1" off the cell.
     */
    @Synchronized fun fetching(done: Int, total: Int) { if (!holding()) show(view.copy(phase = SyncPhase.FETCHING, block = SyncBlock.NONE, done = done, total = total, sending = false)) }

    /**
     * The server's manifest was read and is in force. [added]: the routes and workouts that were not on the Karoo before.
     * Shown as the end of a press, and unasked whenever something new came; otherwise only the time moves.
     */
    @Synchronized fun fetched(now: Long, wall: Long, added: Set<String>, /** The logs go up next, in the same sync (one asked for by hand): the press is over when they have ([up]). */ more: Boolean = false) {
        if (holding() && added.isEmpty()) { show(view.copy(fetchedAt = wall)); return }
        val fresh = if (added.isNotEmpty()) added else view.fresh; val freshAt = if (added.isNotEmpty()) wall else view.freshAt
        if (manual && follow) { awaitTheFull(now, wall); show(view.copy(fresh = fresh, freshAt = freshAt)); broughtBefore = added.size; return }
        if (manual && more) {
            sendingAt = now; broughtBefore += added.size
            show(view.copy(phase = SyncPhase.FETCHING, block = SyncBlock.NONE, sending = true, done = 0, total = 0, fetchedAt = wall, fresh = fresh, freshAt = freshAt)); return
        }
        val shown = manual || added.isNotEmpty()
        manual = false; until = now + shownMs
        show(view.copy(phase = if (shown) SyncPhase.DONE else SyncPhase.IDLE, block = SyncBlock.NONE, added = added.size, fetchedAt = wall, done = 0, total = 0,
            fresh = if (added.isNotEmpty()) added else view.fresh, freshAt = if (added.isNotEmpty()) wall else view.freshAt))
    }

    /** The fetch did not come through: [why] is NO_ANSWER, or MOVING when the bike rode off under it. */
    @Synchronized fun failed(now: Long, why: SyncBlock) { if (manual && follow) awaitTheFull(now, 0) else if (manual) cannot(now, why) else if (view.busy) show(view.copy(phase = SyncPhase.IDLE, sending = false)) }

    /**
     * The logs are going up: [sent] of [total] bytes are in the bucket. Shown for every sync (the arrow that points
     * up, and how far it is), except over the end of another that still stands on the cell.
     */
    @Synchronized fun sending(now: Long, sent: Long, total: Long) {
        if (holding()) return
        if (!view.sending) sendingAt = now
        show(view.copy(phase = SyncPhase.FETCHING, block = SyncBlock.NONE, sending = true, done = 0, total = 0, sent = sent, toSend = total))
    }

    /**
     * Where the logs stand after a sync. [now]: the forward-only clock, from a sync whose logs have gone or could not:
     * one that is shown ends here, with the tick, or with [why] when they did not all go ([failed]: the bike rode off under
     * it, or the bucket stopped answering).
     */
    @Synchronized fun up(state: SyncUp, logs: Int, at: Long, now: Long = -1, why: SyncBlock = SyncBlock.NO_ANSWER, failed: Boolean = state == SyncUp.WAITING) {
        show(view.copy(up = state, logs = logs, upAt = if (at > 0) at else view.upAt))
        if (now < 0 || !view.sending) return
        if (!manual) show(view.copy(phase = SyncPhase.IDLE, sending = false))
        else if (follow) awaitTheFull(now, 0)          // it was at work unasked when the cell was pressed: the one asked for comes behind it
        else if (failed) cannot(now, why)
        else done(now)
    }
    private fun done(now: Long) { manual = false; until = now + shownMs; show(view.copy(phase = SyncPhase.DONE, block = SyncBlock.NONE, sending = false, added = broughtBefore, done = 0, total = 0)); broughtBefore = 0 }

    /**
     * Once a second, from the service. What a sync ended with gives way to the resting cell after [shownMs]. And a
     * press nobody has come to serve (the sync thread held up by a request that hangs) is given up on, [BACKSTOP_MS]
     * after the wait for a network would have ended: the cell never stands at "connecting" for good.
     */
    @Synchronized fun tick(now: Long) {
        if ((view.phase == SyncPhase.DONE || view.phase == SyncPhase.CANNOT) && now >= until) show(view.copy(phase = SyncPhase.IDLE, block = SyncBlock.NONE, added = 0))
        if (view.phase == SyncPhase.CONNECTING && manual && now - pressedAt >= wait + BACKSTOP_MS) cannot(now, SyncBlock.NO_ANSWER)
        if (view.sending && manual && now - sendingAt >= SENDING_BACKSTOP_MS) done(now)
    }

    companion object {
        /** How long a press waits for a network. The ROM has Wi-Fi back about 6 s after the ride-stop, the first answer came 12 s later. */
        const val NET_WAIT_MS = 30_000L
        /** How long the sync at a ride's end waits for it. Longer than a press: the Karoo may be switched off before the next sync. */
        const val END_WAIT_MS = 45_000L
        const val SHOWN_MS = 8_000L
        const val BACKSTOP_MS = 20_000L
        /** A press whose logs are still "going up" after this long is shown as done all the same (the logs' own mark says where they stand). */
        const val SENDING_BACKSTOP_MS = 10 * 60_000L
        /** A fetch older than this is repeated when the route or workout picker opens ([Drop.requestIfStale]). */
        const val STALE_MS = 3 * 60_000L

        /** The routes and workouts in [after] that [before] did not have, by role name. A changed route is not a new one. */
        fun added(before: Set<String>, after: Set<String>): Set<String> = after.filterTo(HashSet()) { it !in before && (it.startsWith("route/") || it.startsWith("workout/")) }
    }
}
