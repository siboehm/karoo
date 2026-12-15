package dev.karooride

/**
 * Gears, for both drivetrains: SRAM AXS (ANT+ Shifting profile; docs/sram-axs.md) and Shimano Di2 (over Bluetooth;
 * docs/shimano-di2.md). Pure Kotlin, so everything here runs in JVM tests.
 */

/** How the link to the ridden bike's derailleur stands. Published as [RideState.gearLink]. */
enum class GearLink {
    /** Nothing is being listened for: asleep, or the radio is not up. */
    NONE,
    /** A channel is open for this bike's derailleur and nothing has been heard from it (or it went quiet). */
    SEARCHING,
    /** The derailleur is being heard, but it has not said which gear it is in yet. */
    CONNECTED,
    /** [RideState.gear] and the fields beside it are current. */
    LIVE,
}

/**
 * A gear position. Indexes count from 0 at the easy end: rear 0 is the biggest cog, front 0 the small ring.
 * A 1× drivetrain has [frontCount] 0 or 1.
 */
data class Gear(val rear: Int, val rearCount: Int, val front: Int = -1, val frontCount: Int = 0) {
    val valid get() = rearCount in 2..14 && rear in 0 until rearCount
    val twoBy get() = frontCount >= 2 && front in 0 until frontCount
    /** Nothing easier left: biggest cog, and on a 2× also the small ring. */
    val lowest get() = valid && rear == 0 && (!twoBy || front == 0)
    /** Nothing harder left: smallest cog, and on a 2× also the big ring. */
    val highest get() = valid && rear == rearCount - 1 && (!twoBy || front == frontCount - 1)
    /** The cassette has run out on this chainring while another ring remains: the next shift that way is a front shift. */
    val frontShiftNext get() = valid && twoBy && ((rear == 0 && front > 0) || (rear == rearCount - 1 && front < frontCount - 1))
}

/**
 * Keeps the current gear and says which sound a change deserves:
 * "lowest" / "highest" on arriving at the very end of the range, "front" when the cassette has run out on the
 * current chainring (manual shifting), or when the Di2 itself announces a synchronized front shift.
 */
class GearTracker {
    companion object {
        /** A derailleur stops broadcasting when it sleeps; after this long the gear is no longer shown. */
        const val STALE_MS = 120_000L
        /** Heard, but no broadcast for this long: back to searching. */
        const val QUIET_MS = 15_000L
        /** A notice of the end of the range this long after the gear got there is a press, not the arrival. */
        const val END_SETTLED_MS = 1_000L
    }
    var gear: Gear? = null; private set
    var link = GearLink.NONE; private set
    private var gearUntil = 0L       // the gear is shown until then
    private var heardUntil = 0L      // the derailleur counts as heard until then
    private var listening = false
    /** A channel for this bike's derailleur is open (true) or everything is closed (false). */
    fun listening(on: Boolean, now: Long) { listening = on; if (!on) { gear = null; heardUntil = 0; gearUntil = 0 }; tick(now) }

    /** Any broadcast from the derailleur, whether or not it carried a gear. */
    fun heard(now: Long) { heardUntil = now + QUIET_MS; tick(now) }

    /**
     * A gear report. Returns the sound to play, or null. Reports that do not make sense are ignored.
     * [freshMs]: how long this report stands when no other follows. 0: the broadcast rules ([STALE_MS], [QUIET_MS]: a
     * derailleur on ANT is silent while it sleeps and has not shifted meanwhile). A source that sends its state
     * several times a second for as long as its link is up (the Di2 over Bluetooth) gives a few seconds: once the
     * stream stops nothing is known of the gears any more.
     */
    fun report(now: Long, rear: Int, rearCount: Int, front: Int, frontCount: Int, freshMs: Long = 0): String? {
        heardUntil = now + (if (freshMs > 0) freshMs else QUIET_MS)
        val g = Gear(rear, rearCount, if (frontCount >= 2 && front in 0 until frontCount) front else -1, if (frontCount >= 2) frontCount else 0)
        if (!g.valid) { tick(now); return null }
        val was = gear
        gear = g; gearUntil = now + (if (freshMs > 0) freshMs else STALE_MS); tick(now)
        if (was != g) gearSince = now
        if (was == null || was == g) return null
        if (was.rearCount != g.rearCount || was.frontCount != g.frontCount) return null   // a different drivetrain, not a shift
        return when {
            g.lowest -> "lowest"
            g.highest -> "highest"
            // In synchronized mode the Di2 moves the front derailleur itself, at its own shift points, and says so ([synchroShiftAhead]).
            g.frontShiftNext && !was.frontShiftNext -> "front"
            else -> null
        }
    }

    private var gearSince = 0L
    private var failedShifts = -1

    /**
     * A press with no gear left, SRAM: byte 5 of the ANT+ shifting page counts the shifts the derailleur could not
     * make, the low nibble at the biggest cog, the high nibble at the smallest. For example `…f1 00 2c 20` → `21` in the
     * lowest gear, `…f1 0b 2c 21` → `31` in the highest. It counts at any time, also 49 s after the last shift. Returns
     * that end's sound for every such press, however long the bike has been in the gear; the first value seen is only
     * where the count stands.
     */
    fun failedShiftCounts(counts: Int): String? {
        val was = failedShifts; failedShifts = counts
        if (was == -1 || was == counts) return null
        val g = gear ?: return null
        return when {
            (counts and 0x0f) != (was and 0x0f) && g.lowest -> "lowest"
            (counts shr 4) != (was shr 4) && g.highest -> "highest"
            else -> null
        }
    }

    /**
     * The same on the Di2 over Bluetooth: the derailleur's notice 3 on 2ac2 (the code of Shimano's "over-limit" buzzer
     * on ANT) comes a tenth of a second before the gear record shows the lowest or the highest gear. Whether it also
     * comes for a press when already there is not proven. If it does, this plays the end's sound again: only when the
     * gear has stood at that end for [END_SETTLED_MS], so that arriving is not sounded twice.
     */
    fun endNotice(now: Long): String? {
        val g = gear ?: return null
        if (now - gearSince < END_SETTLED_MS) return null
        return if (g.lowest) "lowest" else if (g.highest) "highest" else null
    }

    /** The Di2 says its next rear shift will bring a front shift with it (notice 4 on 2ac2). */
    fun synchroShiftAhead(): String? = if (gear?.lowest == true || gear?.highest == true) null else "front"

    /** Call once a second: lets the gear and the link go stale. */
    fun tick(now: Long) {
        if (gear != null && now > gearUntil) gear = null
        link = when {
            !listening -> GearLink.NONE
            heardUntil == 0L || now > heardUntil -> GearLink.SEARCHING
            gear == null -> GearLink.CONNECTED
            else -> GearLink.LIVE
        }
    }
}

/** The Shimano Di2 rear derailleur, heard over Bluetooth ([Di2Ble]; docs/shimano-di2.md), and what its hood buttons do. */
object Di2 {
    /** The derailleur's Bluetooth address (Setup.kt). The only device ever paired; null: no Di2 over Bluetooth. */
    val ADDRESS: String? get() = setup.di2?.ble

    /** What a D-Fly channel does ([Di2Setup.buttons]); a long press is reserved. */
    val DFLY_ACTION: Map<Int, String> get() = setup.di2?.buttons ?: emptyMap()
    /**
     * The same for the derailleur's two-byte form of 2ac2 over Bluetooth ([DflyBle.two]): the indication's second
     * byte to the action, e.g. `mapOf(1 to "honk", 2 to "nextpage")`. Empty: the only numbers known are the shift
     * notices 3 and 4. The log shows each one as `di2ble 2ac2 … second byte N`.
     */
    val BLE_SWITCH_ACTION: Map<Int, String> = emptyMap()

    /**
     * What an action becomes while a workout's interval is waiting to be started (READY, or on HOLD): the right
     * button starts it instead of turning the page. The horn is always the horn.
     */
    val DFLY_WHILE_WAITING = mapOf("nextpage" to "start")
    /** The one place that decides what a hood button does now. */
    fun dflyAction(action: String, intervalWaiting: Boolean): String = if (intervalWaiting) DFLY_WHILE_WAITING[action] ?: action else action

}

/** Cycling Power Measurement (0x2A63): the cumulative crank revolution count, or null if the frame carries none. */
fun crankRevolutions(v: ByteArray): Int? {
    if (v.size < 4) return null
    val flags = (v[0].toInt() and 0xff) or ((v[1].toInt() and 0xff) shl 8)
    if (flags and 0x20 == 0) return null
    var o = 4
    if (flags and 0x01 != 0) o += 1     // pedal power balance
    if (flags and 0x04 != 0) o += 2     // accumulated torque
    if (flags and 0x10 != 0) o += 6     // wheel revolution data
    if (v.size < o + 2) return null
    return (v[o].toInt() and 0xff) or ((v[o + 1].toInt() and 0xff) shl 8)
}

/** Cycling Power Measurement (0x2A63): the instantaneous power in watts, or -1 if the frame is too short to hold one. */
fun powerWatts(v: ByteArray): Int = if (v.size < 4) -1 else (((v[2].toInt() and 0xff) or ((v[3].toInt() and 0xff) shl 8)).toShort()).toInt().coerceAtLeast(0)

/**
 * Which bike is being ridden. With several bikes in one place, a sensor that is merely awake and in range is weak
 * evidence (the derailleur of a parked bike can connect seconds before the ridden bike's pedals do): it names the
 * bike only until something better comes along. Cranks that turn under load are strong evidence: the bike whose power
 * meter counts revolutions with real power on them is the one being ridden, and that settles it until the ride ends.
 *
 * Moving a bike wakes its power meter too, so every known power meter that is awake is listened to until one settles
 * ([Sensors], [PowerSource]). What settles is pedalling, not being moved: a bike that is wheeled about turns its
 * cranks as well (measured: four revolutions at 4 to 28 W while pushed, then 82, 111, 145 W when ridden off), so the
 * revolutions count only together with a reading of [LOAD_W] or more. Where a sensor gives no power with its crank
 * count the revolutions alone decide.
 */
class BikeChooser {
    companion object {
        /** This many crank revolutions within [WORK_WINDOW_MS] is pedalling, not a pedal knocked in passing. */
        const val WORK_REVS = 4
        const val WORK_WINDOW_MS = 15_000L
        /** Power at or above this, within the same window, is a rider on the pedals and not a bike being pushed. */
        const val LOAD_W = 50
        /** A settled bike gives way only after its own cranks have been still this long. */
        const val TAKEOVER_AFTER_MS = 30_000L
    }
    var bike: String? = null; private set
    /** True once the cranks of [bike] have turned. */
    var settled = false; private set
    /** For the log, after [cranks] settled a bike: the other bikes whose cranks also turned in the window, with their best power ("Road 6 W"); empty if none. */
    var alsoTurning = ""; private set
    /**
     * The bike that is being pedalled on the spot: the trainer's, while the trainer itself reports work and GPS sees
     * no movement ([IndoorRule]); null otherwise. Pedals can be moved from one bike to another: if those of another bike
     * are fitted to the trainer bike, a pedal power meter and the trainer count the same cranks. While this is set no
     * other bike is settled by its cranks, and this one takes the ride at once, also from a bike that settled a moment
     * before the trainer was heard to work.
     */
    var onTheSpot: String? = null
    private val revs = HashMap<String, ArrayDeque<Pair<Long, Int>>>()   // bike -> (time, cumulative revolutions): changes, and the last time the newest count was still seen
    private val loads = HashMap<String, ArrayDeque<Pair<Long, Int>>>()  // bike -> (time, watts) of the readings in the window; absent for a sensor that gives none
    private val workedAt = HashMap<String, Long>()

    /** A sensor fitted to [b] connected. Returns true if the bike changed. */
    fun heard(b: String): Boolean {
        if (bike != null) return false
        bike = b; return true
    }

    private fun turned(b: String, now: Long): Int { val q = revs[b] ?: return 0; if (q.size < 2 || now - q.last().first > WORK_WINDOW_MS) return 0; return (q.last().second - q.first().second) and 0xffff }
    private fun best(b: String, now: Long): Int? = loads[b]?.let { q -> q.filter { now - it.first <= WORK_WINDOW_MS }.maxOfOrNull { it.second } ?: 0 }

    /**
     * The power meter on [b] reported its cumulative crank revolutions, and with them [watts] (negative: this sensor
     * gives none). Returns true if the bike changed or became settled.
     */
    fun cranks(b: String, now: Long, count: Int, watts: Int = -1): Boolean {
        if (watts >= 0) loads.getOrPut(b) { ArrayDeque() }.let { l -> l.addLast(now to watts); while (now - l.first().first > WORK_WINDOW_MS) l.removeFirst() }
        val q = revs.getOrPut(b) { ArrayDeque() }
        // The same count again: it still stood at this moment. That keeps the count from before the first stroke as the
        // one to measure from (dropped as "older than the window", the fifth revolution settled the bike, not the fourth).
        if (q.isNotEmpty() && q.last().second == count) { q[q.lastIndex] = now to count; return false }
        q.addLast(now to count)
        while (q.isNotEmpty() && now - q.first().first > WORK_WINDOW_MS) q.removeFirst()
        val turned = (q.last().second - q.first().second) and 0xffff
        if (q.size < 2 || turned < WORK_REVS || turned > 200) return false
        // Pushed, not pedalled: the cranks went round but nothing in the window had a rider's power on it.
        if ((best(b, now) ?: LOAD_W) < LOAD_W) return false
        workedAt[b] = now
        // The trainer is being pedalled and GPS sees no movement: whatever else turns is on the same cranks.
        val spot = onTheSpot
        if (spot != null && b != spot) return false
        if (b == bike) { val was = settled; settled = true; if (!was) note(b, now); return !was }
        if (settled && b != spot && now - (workedAt[bike] ?: 0L) < TAKEOVER_AFTER_MS) return false
        bike = b; settled = true; note(b, now)
        return true
    }

    private fun note(b: String, now: Long) {
        alsoTurning = revs.keys.filter { it != b && turned(it, now) > 0 }.sorted().joinToString(", ") { o -> o + (best(o, now)?.let { " $it W" } ?: "") }
    }

    /** The ride is over (ended, or the Karoo went to sleep): the next ride decides afresh. */
    fun reset() { bike = null; settled = false; revs.clear(); loads.clear(); workedAt.clear(); alsoTurning = "" }
}

/**
 * Which of the power meters that are linked the ride's numbers come from. Until the bike is settled every known power
 * meter that is awake has a link ([Sensors]), but the engine, the page and the log's `power` lines are only ever
 * given one of them at a time: this one. Two meters are never added up or averaged together.
 *
 *  - The first meter linked is the source. With one meter awake (nearly always) nothing more happens here.
 *  - Before the bike is settled the source moves to another meter when that one shows a rider ([BikeChooser.LOAD_W]
 *    or more) and the source has not for [IDLE_MS]; or when it shows any life (power above zero, a crank
 *    revolution) and the source has shown none for [IDLE_MS]. So the page is not blank while the rider pedals the bike
 *    whose meter was heard second, and a bike that was only moved does not hold the reading.
 *  - A source whose link goes takes the next meter that is linked.
 *  - [settle] ends it: the settled bike's meter is the source, whatever came before.
 * Meters are named by their Bluetooth address.
 */
class PowerSource {
    companion object { const val IDLE_MS = 3_000L; private const val NEVER = Long.MIN_VALUE / 2 }
    var source: String? = null; private set
    private var locked = false
    private val linked = LinkedHashSet<String>()
    private val aliveAt = HashMap<String, Long>(); private val loadedAt = HashMap<String, Long>(); private val lastRevs = HashMap<String, Int>()

    /** A link to [id] exists (or is being made). Returns true if the source changed. */
    fun linked(id: String): Boolean { linked.add(id); if (source != null) return false; source = id; return true }

    /** The link to [id] is gone. Returns true if the source changed (to another meter, or to none). */
    fun unlinked(id: String): Boolean {
        linked.remove(id); aliveAt.remove(id); loadedAt.remove(id); lastRevs.remove(id)
        if (source != id) return false
        source = linked.firstOrNull(); if (source == null) locked = false
        return true
    }

    /** A measurement from [id]: [watts], and the cumulative crank revolutions if the frame has them. Returns true if the source changed (then: to [id]). */
    fun frame(id: String, now: Long, watts: Int, revs: Int?): Boolean {
        val turned = revs != null && lastRevs[id].let { it != null && it != revs }
        if (revs != null) lastRevs[id] = revs
        if (watts > 0 || turned) aliveAt[id] = now
        if (watts >= BikeChooser.LOAD_W) loadedAt[id] = now
        val s = source
        if (s == id || locked || id !in linked) return false
        val take = s == null || (watts >= BikeChooser.LOAD_W && now - (loadedAt[s] ?: NEVER) > IDLE_MS) || ((watts > 0 || turned) && now - (aliveAt[s] ?: NEVER) > IDLE_MS)
        if (take) source = id
        return take
    }

    /** The bike is settled and [id] is its meter (null: it has none here, as the trainer). Returns true if the source changed. */
    fun settle(id: String?): Boolean { locked = true; if (id == null || id !in linked || source == id) return false; source = id; return true }

    /** The ride is over: the next one chooses afresh among the meters that are linked. */
    fun unsettle() { locked = false }

    fun clear() { source = null; locked = false; linked.clear(); aliveAt.clear(); loadedAt.clear(); lastRevs.clear() }
}

/**
 * What a Di2 rear derailleur notifies on 2ac1 (service 18ef) once it is bonded (docs/shimano-di2.md, "gear record").
 * The first byte is a record type:
 *
 *   type 00, 17 bytes, four a second for as long as the link is up:
 *     00 06 03 FF FC RR RC 00 00 00 fb ee 12 ff ff ff ff
 *     FF front position, FC number of chainrings, RR rear position, RC number of cogs; for example 02 02 06 0c.
 *     Bytes 1, 2 (06 03) and 10-12 (fb ee 12) were the same in every record; what they are is not known.
 *   type 04, `04 ff ff`; type 06, `06 11 12 00 00 0f`; type 01, `01 ff.. 00 ff..` every 30 s: not decoded.
 *
 * Positions count from 1 at the easy end: rear 1 is the biggest cog, front 1 the small ring (checked against road speed
 * over cadence). [REAR_ONE_IS_BIGGEST_COG] and [FRONT_ONE_IS_SMALL_RING] are the two lines to change should another
 * derailleur count the other way.
 *
 * Logging the whole 4 Hz stream would be thousands of lines an hour, so [feed] returns only the lines worth writing:
 * every change of the type-00 record, and once a minute that it still stands; `gear front=a/b rear=c/d` whenever a
 * position changes; every other record once when first seen on a link. [end] gives how often each came.
 */
class Di2BleRecords {
    companion object {
        const val REAR_ONE_IS_BIGGEST_COG = true
        const val FRONT_ONE_IS_SMALL_RING = true
        /** A gear from this stream stands this long without another record (they come every 250 ms). */
        const val FRESH_MS = 3_000L
        const val AGAIN_MS = 60_000L
        private const val MAX_DISTINCT = 24
    }
    /** As the derailleur sends them, counting from 1; 0: not said yet. */
    var front = 0; private set
    var frontCount = 0; private set
    var rear = 0; private set
    var rearCount = 0; private set
    val hasGear get() = frontCount in 1..3 && front in 1..frontCount && rearCount in 2..14 && rear in 1..rearCount
    /** For [GearTracker]: 0 is the biggest cog / the small ring. */
    val modelRear get() = if (REAR_ONE_IS_BIGGEST_COG) rear - 1 else rearCount - rear
    val modelFront get() = if (FRONT_ONE_IS_SMALL_RING) front - 1 else frontCount - front
    /** The record just fed was a type-00 one with a gear in it. */
    var gearInLast = false; private set
    private var last00: String? = null
    private var said00At = 0L
    private var same = 0
    private var total00 = 0
    private val seen = LinkedHashMap<String, Int>()

    private fun hex(p: ByteArray) = p.joinToString("") { "%02x".format(it) }

    /** One notification of 2ac1. Returns the lines to log for it (none for most). */
    fun feed(now: Long, p: ByteArray): List<String> {
        gearInLast = false
        if (p.isEmpty()) return emptyList()
        val h = hex(p); val out = ArrayList<String>()
        if ((p[0].toInt() and 0xff) != 0 || p.size < 7) {
            val n = seen[h]
            if (n != null) seen[h] = n + 1
            else if (seen.size < MAX_DISTINCT) { seen[h] = 1; out += "2ac1 new $h" }
            return out
        }
        total00++
        if (h != last00) { out += if (last00 == null) "2ac1 00 $h" else "2ac1 00 $last00 -> $h"; last00 = h; said00At = now; same = 0 }
        else { same++; if (now - said00At >= AGAIN_MS) { out += "2ac1 00 $h still, x$same"; said00At = now; same = 0 } }
        val f = p[3].toInt() and 0xff; val fc = p[4].toInt() and 0xff; val r = p[5].toInt() and 0xff; val rc = p[6].toInt() and 0xff
        if (f != front || fc != frontCount || r != rear || rc != rearCount) {
            front = f; frontCount = fc; rear = r; rearCount = rc
            out += "gear front=$f/$fc rear=$r/$rc" + if (hasGear) "" else " (not a gear position)"
        }
        gearInLast = hasGear
        return out
    }

    /** The link is over: how often each record came, and the next link starts afresh. */
    fun end(): List<String> {
        val out = ArrayList<String>()
        if (total00 > 0) out += "2ac1 00 x$total00, last $last00"
        for ((h, n) in seen) out += "2ac1 seen $h x$n"
        front = 0; frontCount = 0; rear = 0; rearCount = 0; last00 = null; same = 0; total00 = 0; seen.clear(); gearInLast = false
        return out
    }
}

/**
 * D-Fly switch events over Bluetooth LE (Shimano service 18ef, characteristic 2ac2, indications; the derailleur
 * must be bonded for them to flow; docs/shimano-di2.md). Layout as two public projects have it:
 * kelvkk/shimano-di2-media-controls (an Android app in use on an EW-WU111) and bossm8/Torqa PR #129:
 * `[counter, ch1, ch2, ch3, ch4]`; in a channel's byte bit 0x10 = short press, 0x20 = long press, 0x40 = double press,
 * 0xF_ = no button assigned, no bit = released. As in kelvkk's app, an event is a channel's byte differing from the
 * frame before, and the first frame of a connection is only the baseline (so nothing honks on connecting), with the
 * one exception [feed] describes. Seen on an RDR8150: `231111f0f0`, `241112f0f0`, ...: short presses, counted.
 */
class DflyBle {
    companion object { const val SHORT = 0x10; const val LONG = 0x20; const val DOUBLE = 0x40
        /** A frame that comes within this long of subscribing may be the state as it stands, not a press ([feed]). */
        const val LINK_UP_MS = 2_000L
    }
    private var last: IntArray? = null

    /** A new connection: the next frame is the baseline again. */
    fun reset() { last = null }

    /**
     * The presses in one indication, as (channel 1..4, [SHORT] / [LONG] / [DOUBLE]); empty for the baseline, repeats and releases.
     *
     * The first frame of a link. The RDR8150 does not send its state on subscribing (none of five links did); it sends a
     * frame when a button is pressed, each channel's byte counting its presses in the low nibble. So the first frame,
     * e.g. `2211f0f0f0`, is usually a real press, and taking it as the baseline loses that press. Where the first frame
     * has a press on one channel alone and nothing (f0) on the others, that button was pressed. Still only a baseline:
     * a first frame with presses on two or more channels (which was just pressed cannot be told), and one that comes in
     * the moment of subscribing ([atLinkUp]).
     */
    fun feed(p: ByteArray, atLinkUp: Boolean = false): List<Pair<Int, Int>> {
        if (p.size < 5) return emptyList()
        val now = IntArray(4) { p[it + 1].toInt() and 0xff }
        val was = last; last = now
        if (was == null) {
            val only = (0..3).singleOrNull { now[it] shr 4 != 0xF } ?: return emptyList()
            val v = now[only]
            val kind = if (v and DOUBLE != 0) DOUBLE else if (v and LONG != 0) LONG else if (v and SHORT != 0) SHORT else return emptyList()
            return if (atLinkUp) emptyList() else listOf((only + 1) to kind)
        }
        val out = ArrayList<Pair<Int, Int>>()
        for (i in 0..3) {
            val v = now[i]
            if (v == was[i] || v shr 4 == 0xF) continue
            val kind = if (v and DOUBLE != 0) DOUBLE else if (v and LONG != 0) LONG else if (v and SHORT != 0) SHORT else continue
            if (kind == LONG && was[i] shr 4 != 0xF && was[i] and LONG != 0) continue      // still held: one long press, not many
            out += (i + 1) to kind
        }
        return out
    }

    /**
     * The derailleur's own form of 2ac2 is two bytes, not five, for example `10 03`. It is an event and not a state sent
     * on subscribing, so nothing is skipped as a "baseline" in this form. Second bytes 3 and 4 are shift notices
     * ([Di2Ble.NOTICE_END_OF_RANGE], [Di2Ble.NOTICE_FRONT_SHIFT_NEXT]). Returns (kind by the bits of the five-byte table,
     * second byte); kind 0 when no press bit is set.
     */
    fun two(p: ByteArray): Pair<Int, Int>? {
        if (p.size != 2) return null
        val v = p[0].toInt() and 0xff
        return (if (v and DOUBLE != 0) DOUBLE else if (v and LONG != 0) LONG else if (v and SHORT != 0) SHORT else 0) to (p[1].toInt() and 0xff)
    }

    /**
     * How many presses an event of [feed] is worth: a double press advances twice. The derailleur sends a double press
     * as one event, with no short press before it (`26f04bf0f0`).
     */
    fun presses(kind: Int): Int = when (kind) { SHORT -> 1; DOUBLE -> 2; else -> 0 }

    /** What to do for one indication: the mapped action of each short press ([Di2.DFLY_ACTION]); long and double are reserved. */
    fun actions(p: ByteArray): List<String> = feed(p).filter { it.second == SHORT }.mapNotNull { Di2.DFLY_ACTION[it.first] }
}

/**
 * When the app may hold a Bluetooth link to the Di2 rear derailleur, and what to do on it. Pure decisions; [Di2Ble]
 * does the Bluetooth.
 *
 * The caution here comes from Shimano's own manual for this derailleur: "The rear derailleur does not shift gears
 * when connected over Bluetooth LE." That seems to be about an E-TUBE session: on an RDR8150 the link was held for
 * whole rides in [Mode.RIDE] and the bike shifted as always. The default is still [Mode.STANDING], until it has been
 * tried on the bike at hand: connect only while the bike stands, and let go the moment it moves.
 *
 * On a link, in this order: pair once if the derailleur is not bonded yet (only ever while standing; the hood
 * buttons' indications need a bond), then listen (subscribe, read the open characteristics), then, while the bike
 * stands, look at the two readable characteristics every couple of seconds so that a shift made at a standstill
 * shows in the log whether or not anything is notified.
 */
class Di2BleLogic(var mode: Mode = Mode.STANDING, var pinned: String? = null) {
    enum class Mode { /** Never connect (the kill switch). */ OFF, /** Connected only while the bike stands. */ STANDING, /** Stay connected while riding. */ RIDE }
    enum class Link { IDLE, CONNECTING, CONNECTED }
    sealed class Do {
        data class Connect(val address: String) : Do()
        data class Disconnect(val why: String) : Do()
        /** Start pairing with the derailleur. Only ever issued while standing, once per app start. */
        object Bond : Do()
        /** Subscribe and read the baseline. The first time in an app start only while standing (in RIDE mode with the bond made: at once); after a reconnect at once. */
        object Listen : Do()
        /** Read the open characteristics again, to see whether they changed. Only while standing. */
        object Poll : Do()
        object Battery : Do()
        override fun toString(): String = javaClass.simpleName
    }
    companion object {
        /** Standing means: no movement and no pedalling for this long. */
        const val STILL_MS = 5_000L
        /** Only a derailleur heard advertising this recently is awake and worth a connection attempt. */
        const val ADVERT_FRESH_MS = 15_000L
        /** Before the derailleur is known by address, only one this close is taken to be the rider's. */
        const val MIN_RSSI_UNPINNED = -80
        const val BATTERY_EVERY_MS = 600_000L
        const val POLL_MS = 2_000L
        /** Android gives a pairing 30 s; after this long without an answer the attempt is over for this app start. */
        const val BOND_TIMEOUT_MS = 40_000L
        const val BACKOFF_MS = 5_000L
        const val BACKOFF_MAX_MS = 300_000L
        const val GOOD_LINK_MS = 30_000L
        const val CONNECT_TIMEOUT_MS = 30_000L
        private const val NEVER = Long.MIN_VALUE / 2
    }

    var link = Link.IDLE; private set
    /** A pairing is under way: nothing else is done on the link meanwhile. */
    var bonding = false; private set
    private var bondTried = false          // once per app start
    private var bondStartedAt = NEVER
    private var listenedBefore = false     // in this app start
    private var listening = false          // on this link
    private val adverts = HashMap<String, Pair<Long, Int>>()    // address -> (last heard, rssi)
    private var stillSince = NEVER
    private var nextConnectAt = NEVER
    private var failures = 0
    private var connectingAt = 0L
    private var connectedAt = NEVER
    private var ready = false
    private var lastBatteryAt = NEVER
    private var lastPollAt = NEVER
    private var target: String? = null

    fun advert(now: Long, address: String, rssi: Int) { adverts[address] = now to rssi }

    /**
     * Call once a second. [still]: not moving and not pedalling right now. [bike]: the bike in use, or null.
     * [bonded]: Android holds a bond with the connected derailleur. [mayBond]: pairing with it is allowed (it is the
     * one in Setup.kt by address, and earlier attempts have not failed too often).
     */
    fun tick(now: Long, still: Boolean, bike: String?, bonded: Boolean = false, mayBond: Boolean = false): List<Do> {
        if (still) { if (stillSince == NEVER) stillSince = now } else stillSince = NEVER
        val standing = stillSince != NEVER && now - stillSince >= STILL_MS
        val allowed = mode != Mode.OFF && setup.wantsDi2(bike)
        val out = ArrayList<Do>()
        if (link != Link.IDLE) {
            val why = when {
                mode == Mode.OFF -> "switched off"
                !allowed -> "other bike"
                mode == Mode.STANDING && !still -> "moving"            // at once: no waiting for the five seconds
                bonding && !still -> "moving while pairing"            // a pairing is never carried on at speed
                link == Link.CONNECTING && now - connectingAt > CONNECT_TIMEOUT_MS -> "connect timed out"
                else -> null
            }
            if (why != null) {
                if (why == "connect timed out") penalise(now) else nextConnectAt = now + BACKOFF_MS
                reset(); return listOf(Do.Disconnect(why))
            }
            if (link != Link.CONNECTED || !ready) return out
            if (bonding) {
                if (bonded) bonding = false
                else { if (now - bondStartedAt > BOND_TIMEOUT_MS) bonding = false; return out }
            }
            if (!bonded && mayBond && !bondTried && standing) { bonding = true; bondTried = true; bondStartedAt = now; return listOf(Do.Bond) }
            // In RIDE mode a bonded link is listened to at once, moving or not: there is no pairing left for a subscription to
            // set off, and a first listen that waited for a stop meant no gears until the first stop after switching on.
            if (!listening) { if (standing || listenedBefore || (mode == Mode.RIDE && bonded)) { listening = true; listenedBefore = true; lastPollAt = now; out += Do.Listen } }
            else if (still && now - lastPollAt >= POLL_MS) { lastPollAt = now; out += Do.Poll }
            if (now - lastBatteryAt >= BATTERY_EVERY_MS) { lastBatteryAt = now; out += Do.Battery }
            return out
        }
        if (!allowed || now < nextConnectAt || !(mode == Mode.RIDE || standing)) return out
        val fresh = adverts.filter { now - it.value.first <= ADVERT_FRESH_MS }
        val pick = pinned?.takeIf { it in fresh } ?: if (pinned == null) fresh.filter { it.value.second >= MIN_RSSI_UNPINNED }.maxByOrNull { it.value.second }?.key else null
        if (pick != null) { target = pick; link = Link.CONNECTING; connectingAt = now; out += Do.Connect(pick) }
        return out
    }

    fun onConnected(now: Long) { if (link == Link.CONNECTING) { link = Link.CONNECTED; connectedAt = now } }
    /** Services are discovered: the link can be used. */
    fun onReady() { ready = true }
    /** The pairing ended, one way or the other. */
    fun onBondResult() { bonding = false }
    /** The link is gone without our asking (the derailleur slept, or the connection failed). */
    fun onDisconnected(now: Long) { if (link == Link.IDLE) return; if (connectedAt != NEVER && now - connectedAt >= GOOD_LINK_MS) { failures = 0; nextConnectAt = now + BACKOFF_MS } else penalise(now); reset() }

    private fun penalise(now: Long) { failures++; nextConnectAt = now + minOf(BACKOFF_MS shl failures.coerceAtMost(6), BACKOFF_MAX_MS) }
    private fun reset() { link = Link.IDLE; ready = false; listening = false; bonding = false; connectedAt = NEVER; lastBatteryAt = NEVER }
}

/**
 * Which broadcasts of the ANT+ background scan get a line in the log. Written in full, the scan was a third of a ride's
 * log (25,000 lines), nearly all of it the radar, the strap and the pedals repeating what their own links had already
 * said. A derailleur's pages (device type 34) are kept whenever they change: the gears and the shift battery are read
 * from them afterwards. Every other device gets one line a minute, which still says what was in range.
 */
class AntScanLog(private val everyMs: Long = 60_000L) {
    companion object { const val SHIFTING = 34 }
    private val lastPayload = HashMap<String, Long>()
    private val saidAt = HashMap<String, Long>()
    fun say(key: String, deviceType: Int, payload: ByteArray, now: Long): Boolean {
        if (deviceType == SHIFTING) {
            var v = 0L; for (b in payload) v = (v shl 8) or (b.toLong() and 0xff)
            if (lastPayload[key] == v) return false
            lastPayload[key] = v; return true
        }
        val at = saidAt[key]
        if (at != null && now >= at && now - at < everyMs) return false
        saidAt[key] = now; return true
    }
}
