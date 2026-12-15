package dev.karooride

import android.content.Context
import com.dsi.ant.channel.AntChannel
import com.dsi.ant.channel.IAntChannelEventHandler
import com.dsi.ant.message.ChannelId
import com.dsi.ant.message.ChannelType
import com.dsi.ant.message.EventCode
import com.dsi.ant.message.fromant.AcknowledgedDataMessage
import com.dsi.ant.message.fromant.BroadcastDataMessage
import com.dsi.ant.message.fromant.ChannelEventMessage
import com.dsi.ant.message.fromant.DataMessage
import com.dsi.ant.message.fromant.MessageFromAntType
import com.dsi.ant.message.ipc.AntMessageParcel
import kotlin.math.roundToInt

/**
 * The pages of ANT+ FE-C (Fitness Equipment Control: the ANT+ Fitness Equipment device profile, device type 17),
 * as far as a trainer needs them. Pure: bytes in, numbers out, and the other way for the control pages. Byte 0 of
 * every page is its number; multi-byte fields are little-endian. The layouts are checked against what a Wahoo
 * KICKR CORE sent while another app drove it (TrainerTest).
 */
object FeC {
    const val DEVICE_TYPE = 17
    const val PERIOD = 8192          // 4 Hz
    const val RF_FREQUENCY = 57

    const val GENERAL = 0x10         // elapsed time, distance, speed, state
    const val SETTINGS = 0x11        // wheel circumference, incline, resistance level
    const val TRAINER = 0x19         // cadence, power, whether the target can be met
    const val CAPABILITIES = 0x36
    const val COMMAND_STATUS = 0x47
    const val BASIC_RESISTANCE = 0x30
    const val TARGET_POWER = 0x31
    const val TRACK_RESISTANCE = 0x33
    const val REQUEST = 0x46

    /** FE state (the high nibble of the last byte of pages 16, 17, 25), without the lap bit. */
    const val ASLEEP = 1; const val READY = 2; const val IN_USE = 3; const val FINISHED = 4
    /** Page 25, target power limits: the target is being met (or there is none) / the wheel is too slow for it / too fast. */
    const val AT_TARGET = 0; const val TOO_SLOW = 1; const val TOO_FAST = 2

    /** What the trainer has said so far. -1 (or NaN) = not said, or said to be invalid. */
    class State {
        var power = -1; var cadence = -1; var speedMs = Double.NaN
        var feState = 0; var targetFlag = 0
        /** Page 25's trainer status: bit 0 power calibration wanted, bit 1 resistance calibration (a spin-down) wanted, bit 2 user configuration wanted. */
        var status = 0
        var events = -1; var accumulatedPower = -1
        /** Metres ridden since the first page 16 seen (the page's own counter rolls over at 256 m). */
        var distanceM = 0; private var lastDistance = -1
        var elapsedQuarterS = -1
        var wheelCircumferenceM = Double.NaN; var resistancePct = Double.NaN
        var maxResistanceN = -1; var canBasic = false; var canTargetPower = false; var canSimulate = false; var capabilitiesKnown = false
        /** Page 71: the last control page the trainer took, its sequence number, what became of it (0 = done), and the target power it holds in watts. */
        var commandId = -1; var commandSeq = -1; var commandStatus = -1; var commandTargetW = Double.NaN; var commandResistancePct = Double.NaN

        internal fun distance(raw: Int) { if (lastDistance >= 0) distanceM += (raw - lastDistance) and 0xff; lastDistance = raw }
    }

    private fun u8(p: ByteArray, i: Int) = p[i].toInt() and 0xff
    private fun u16(p: ByteArray, i: Int) = u8(p, i) or (u8(p, i + 1) shl 8)

    /** Takes one 8-byte page into [s]. Returns the page number, or -1 for bytes that are not a page. Pages it does not know leave [s] alone. */
    fun feed(p: ByteArray, s: State): Int {
        if (p.size != 8) return -1
        when (u8(p, 0)) {
            GENERAL -> {
                s.elapsedQuarterS = u8(p, 2); s.distance(u8(p, 3))
                s.speedMs = u16(p, 4).let { if (it == 0xffff) Double.NaN else it / 1000.0 }
                s.feState = (u8(p, 7) shr 4) and 7
            }
            SETTINGS -> {
                s.wheelCircumferenceM = u8(p, 3).let { if (it == 0xff) Double.NaN else it / 100.0 }
                s.resistancePct = u8(p, 6).let { if (it == 0xff) Double.NaN else it / 2.0 }
                s.feState = (u8(p, 7) shr 4) and 7
            }
            TRAINER -> {
                s.events = u8(p, 1)
                s.cadence = u8(p, 2).let { if (it == 0xff) -1 else it }
                s.accumulatedPower = u16(p, 3)
                s.power = (u8(p, 5) or ((u8(p, 6) and 0x0f) shl 8)).let { if (it == 0xfff) -1 else it }
                s.status = u8(p, 6) shr 4
                s.targetFlag = u8(p, 7) and 3
                s.feState = (u8(p, 7) shr 4) and 7
            }
            CAPABILITIES -> {
                s.maxResistanceN = u16(p, 5).let { if (it == 0xffff) -1 else it }
                s.canBasic = u8(p, 7) and 1 != 0; s.canTargetPower = u8(p, 7) and 2 != 0; s.canSimulate = u8(p, 7) and 4 != 0; s.capabilitiesKnown = true
            }
            COMMAND_STATUS -> {
                s.commandId = u8(p, 1).let { if (it == 0xff) -1 else it }; s.commandSeq = u8(p, 2); s.commandStatus = u8(p, 3)
                s.commandTargetW = if (s.commandId == TARGET_POWER) u16(p, 6) / 4.0 else Double.NaN
                s.commandResistancePct = if (s.commandId == BASIC_RESISTANCE) u8(p, 7) / 2.0 else Double.NaN
            }
        }
        return u8(p, 0)
    }

    private fun page(n: Int) = ByteArray(8) { if (it == 0) n.toByte() else 0xff.toByte() }

    /** Control page 49: hold [watts] (ERG). The field is in quarter watts and ends at 4000 W. */
    fun targetPower(watts: Int): ByteArray = page(TARGET_POWER).also { val q = watts.coerceIn(0, 4000) * 4; it[6] = q.toByte(); it[7] = (q shr 8).toByte() }
    /** Control page 48: a fixed brake setting, in percent of the trainer's maximum. */
    fun basicResistance(percent: Double): ByteArray = page(BASIC_RESISTANCE).also { it[7] = (percent.coerceIn(0.0, 100.0) * 2).roundToInt().toByte() }
    /** Control page 51: behave like a road of this [gradePct] (−200 … +200 %, in hundredths); the rolling resistance is left at the trainer's default. */
    fun trackResistance(gradePct: Double): ByteArray = page(TRACK_RESISTANCE).also { val g = ((gradePct.coerceIn(-200.0, 200.0) + 200) * 100).roundToInt(); it[5] = g.toByte(); it[6] = (g shr 8).toByte() }
    /** Common page 70: ask the trainer to send page [wanted] ([times] times, as broadcasts). */
    fun request(wanted: Int, times: Int = 2): ByteArray = page(REQUEST).also { it[5] = times.toByte(); it[6] = wanted.toByte(); it[7] = 1 }
}

/** One second of the trainer for everything that is not the radio: what it measures and whether it is there. */
data class TrainerReading(val power: Int, val cadence: Int, val speedMs: Double, val feState: Int, val targetFlag: Int, val status: Int, val distanceM: Int)

/**
 * What the pages show of the trainer. [linked]: it is being heard. [mode]: whether we are steering it. [toldW]: the
 * ERG target last delivered to it (-1: none); [heldW]: the target the trainer itself reports holding (-1: not
 * known). [flag]: [FeC.AT_TARGET], [FeC.TOO_SLOW] or [FeC.TOO_FAST]. [lostS]: seconds since it was last heard.
 */
data class TrainerSnap(val linked: Boolean, val mode: TrainerControl.Mode = TrainerControl.Mode.ALONE, val toldW: Int = -1, val heldW: Int = -1, val flag: Int = 0, val lostS: Int = 0)

/**
 * Decides, once a second, what to tell the trainer. Pure; [Trainer] does the radio.
 *
 * The rules, and why:
 *  - Without a workout the trainer is left entirely alone ([Mode.ALONE]): whatever mode it is in, it stays in, and
 *    another app may drive it. Nothing is ever sent before the first workout target.
 *  - A target is never more than [MAX_FTP] of FTP nor more than [MAX_W] watts, whatever the workout file says.
 *  - No ERG target stands while nobody is pedalling. In ERG a trainer raises its brake as the flywheel slows, to
 *    keep the power up; left with a 320 W target and no rider it winds the brake to its limit and the first pedal
 *    stroke is against a wall. So after [STOPPED_S] seconds without cadence (and whenever the workout's clock is
 *    not running) the trainer is released to [Mode.FREE]: an ordinary flat road. The target comes back once the
 *    cranks have turned for [SPINNING_S] seconds.
 *  - When the workout ends or is switched off the trainer is released the same way, once.
 *  - The target is sent when it changes (a ramp: when it has moved [RAMP_W] watts), again every [RESEND_S] seconds
 *    as long as it stands, at once after the link comes back, and again a second later if the radio did not get
 *    the last one through (ANT does not repeat an acknowledged message by itself).
 *  - Steering that does not work is given up, so that the session is still a session: after [MAX_FAILS] sends in a
 *    row that the trainer did not acknowledge, or at once when it answers that it will not do it ([refused]), the
 *    mode is [Mode.NO_ERG]: the trainer is only the power meter, the rider holds the targets without its help, and
 *    the page says so. One more try is made every [RETRY_S] seconds (never after a refusal); the first that gets
 *    through puts ERG back. Giving up the steering is not giving up the release: a target that may still stand in
 *    the trainer is let go as above (pedalling stops, the workout ends), until a release is acknowledged.
 */
class TrainerControl {
    enum class Mode { ALONE, ERG, FREE, NO_ERG }
    companion object {
        const val MAX_W = 600
        const val MAX_FTP = 1.5
        const val STOPPED_S = 3
        const val SPINNING_S = 2
        const val RESEND_S = 10
        const val RAMP_W = 2
        const val MAX_FAILS = 6
        const val RETRY_S = 60
        const val RELEASE_AGAIN_S = 5
        /** The road the trainer is left on when we let go of it: flat. */
        const val FREE_GRADE_PCT = 0.0
        fun bounded(watts: Int, ftp: Int): Int = watts.coerceIn(0, minOf(MAX_W, (MAX_FTP * ftp).roundToInt()))
    }

    var mode = Mode.ALONE; private set
    /** The ERG target last delivered, or -1. */
    var toldW = -1; private set
    private var stopped = 0; private var spinning = 0
    private var sinceSent = 0
    private var pending: Pair<Mode, Int>? = null       // what was handed to the radio and not yet confirmed delivered
    private var failed = false
    private var fails = 0                              // sends in a row that were not acknowledged
    private var refusedByTrainer = false
    private var sinceGaveUp = 0
    private var standing = false                       // an ERG target was handed to the radio and no release has been acknowledged since
    private var releases = 0                           // releases said since the steering was given up, none of them acknowledged yet

    /**
     * One second. [want]: the ERG target the workout asks for now, or null when there is no workout or its clock is
     * not running. [cadence]: rpm, 0 or less when the cranks are still or unknown. [linked]: the trainer is heard.
     * Returns the page to send now, or null.
     */
    fun tick(want: Int?, ftp: Int, cadence: Int, linked: Boolean): ByteArray? {
        if (cadence > 0) { spinning++; stopped = 0 } else { stopped++; spinning = 0 }
        if (!linked) {
            // Whatever it was told, it may have forgotten: once it is back, say it again.
            if (mode == Mode.ERG || mode == Mode.FREE) { toldW = -1; mode = Mode.ERG }
            pending = null; failed = false; return null
        }
        sinceSent++
        if (mode == Mode.NO_ERG) {
            // Given up. With no workout there is nothing left to want; otherwise one try a minute, unless the trainer itself said no.
            sinceGaveUp++
            // A target the trainer took before the steering failed (or took without the acknowledgement reaching us)
            // still stands in it. It must not stand while nobody pedals or once the workout is over, here either:
            // the release is said, and said again every [RELEASE_AGAIN_S] seconds until one is acknowledged.
            if (standing && (want == null || stopped > STOPPED_S)) {
                if (want != null || releases < MAX_FAILS) {
                    if (releases > 0 && sinceSent < RELEASE_AGAIN_S) return null
                    releases++; pending = Mode.FREE to -1; failed = false; sinceSent = 0
                    return FeC.trackResistance(FREE_GRADE_PCT)
                }
                standing = false        // the workout is over and it does not answer: nothing more can be done from here
            }
            if (want == null) { mode = Mode.ALONE; return null }
            return if (!refusedByTrainer && sinceGaveUp >= RETRY_S && spinning >= SPINNING_S) { sinceGaveUp = 0; send(Mode.ERG, bounded(want, ftp)) } else null
        }
        if (pending != null && !failed && sinceSent <= 2) return null      // the radio is still at it
        val pedalling = if (mode == Mode.ERG && toldW >= 0) stopped <= STOPPED_S else spinning >= SPINNING_S
        val erg = if (want != null && pedalling) bounded(want, ftp) else null
        return when {
            erg != null -> if (mode != Mode.ERG || toldW < 0 || failed || kotlin.math.abs(erg - toldW) >= RAMP_W || (erg != toldW && sinceSent >= 5) || sinceSent >= RESEND_S) send(Mode.ERG, erg) else null
            mode == Mode.ALONE -> null                                          // never commanded: not ours to touch
            mode == Mode.ERG || failed -> send(Mode.FREE, -1)                   // let go: workout over, clock stopped, or nobody pedalling
            else -> null
        }
    }

    private fun send(m: Mode, w: Int): ByteArray {
        pending = m to w; failed = false; sinceSent = 0
        // Taken as done here; [delivered] takes it back if the radio says otherwise.
        mode = m; toldW = if (m == Mode.ERG) w else -1
        if (m == Mode.ERG) standing = true
        return if (m == Mode.ERG) FeC.targetPower(w) else FeC.trackResistance(FREE_GRADE_PCT)
    }

    /** The radio's verdict on the last page [tick] returned: acknowledged by the trainer, or not. */
    fun delivered(ok: Boolean) {
        if (pending == null) return
        if (ok) { if (pending!!.first == Mode.FREE) { standing = false; releases = 0 }; pending = null; fails = 0; return }
        if (mode == Mode.NO_ERG) { pending = null; return }        // a release said while the steering is given up: [tick] says it again
        failed = true; fails++
        if (pending!!.first == Mode.ERG) toldW = -1
        if (fails >= MAX_FAILS) giveUp()
    }

    /** The trainer answered (page 71) that it will not do what it was last told: not supported, or rejected. */
    fun refused() { refusedByTrainer = true; standing = false; giveUp() }

    private fun giveUp() { mode = Mode.NO_ERG; toldW = -1; pending = null; failed = false; sinceGaveUp = 0 }
}

/**
 * Whether the ride is on the trainer, second by second. Pure; RideService feeds it and acts on the answer.
 *
 * The ride is indoors when the trainer's own cranks have settled the bike ([BikeChooser], as [Trainer.BIKE]) while
 * GPS saw no movement. It stays indoors whatever else turns: pedal power meters fitted to the bike on the trainer
 * are the same cranks ([onTheSpot] tells the chooser so; the trainer is the power meter indoors, and Sensors keeps
 * the pedals' link closed as it does for any other bike's sensors). Only real GPS movement takes a ride out again:
 * [AWAY_S] seconds of it that end more than [AWAY_M] metres from where the session began (the Karoo was carried to
 * another bike), or [AWAY_S] seconds of it when the session began without a fix. A trainer that is merely switched
 * on shows no work and decides nothing; and while GPS sees movement its cranks are no evidence for this ride at all
 * (someone else may be on it).
 */
class IndoorRule {
    companion object {
        const val AWAY_S = 10
        const val AWAY_M = 100.0
        /** The trainer counts as being pedalled for this long after it last showed power or cadence: a pause, a lost page. */
        const val WORK_MEMORY_MS = BikeChooser.WORK_WINDOW_MS
    }
    var indoor = false; private set
    /** The trainer is being pedalled and GPS sees no movement: for [BikeChooser.onTheSpot]. */
    var onTheSpot = false; private set
    private var revs = 0.0
    private var gpsStreak = 0
    private var workAt = Long.MIN_VALUE / 2
    private var at: DoubleArray? = null       // where the session began, when GPS knew

    /**
     * One second of the trainer, before the bike is chosen. [cadence], [power]: its reading; 0 or less when it is
     * not heard, or says nothing. Returns its crank count for [BikeChooser.cranks], or null when there is none to give.
     */
    fun trainer(now: Long, cadence: Int, power: Int, gpsMoving: Boolean): Int? {
        gpsStreak = if (gpsMoving) gpsStreak + 1 else 0
        if (cadence > 0 || power > 0) workAt = now
        onTheSpot = gpsStreak == 0 && now - workAt <= WORK_MEMORY_MS
        if (cadence <= 0) return null
        revs += cadence / 60.0
        return if (gpsStreak == 0) revs.toInt() else null
    }

    /** The same second, after the bike is chosen. [lat], [lon]: the last fix, if [hasFix]. Returns true if [indoor] changed. */
    fun decide(bike: String?, settled: Boolean, hasFix: Boolean, lat: Double, lon: Double): Boolean {
        val away = gpsStreak >= AWAY_S && (at?.let { metres(it[0], it[1], lat, lon) > AWAY_M } ?: true)
        val now = bike == Trainer.BIKE && settled && !(indoor && away) && (indoor || onTheSpot)
        if (now == indoor) return false
        indoor = now
        at = if (indoor && hasFix) doubleArrayOf(lat, lon) else null
        return true
    }
}

/**
 * The link to the trainer: one ANT+ channel of its own for the trainer with the number [NUMBER], on the predefined
 * ANT+ network. The trainer broadcasts four pages a second; control pages go back to it as acknowledged messages on
 * the same channel.
 *
 * Why ANT+ FE-C and not Bluetooth FTMS: every page needed is heard on this radio, FTMS depends on the trainer's
 * firmware, and ANT+ leaves the trainer's Bluetooth connections to a phone or laptop. What ANT gives up is an answer
 * in the same breath: delivery is the radio's acknowledgement ([onDelivered]), and what the trainer made of the
 * command is page 71, which is asked for after every target.
 */
object Trainer {
    /** From Setup.kt. 0: there is none, and no channel is opened for it (0 would mean "any trainer in range"). */
    val NUMBER get() = setup.trainer?.ant ?: 0
    val NAME get() = setup.trainer?.name ?: "Trainer"
    val BIKE get() = setup.trainerBike
    /** Without a page for this long the trainer counts as gone. */
    const val LOST_AFTER_MS = 5000L

    /** A page arrived and was decoded. Called on the radio's thread. */
    @Volatile var onReading: ((TrainerReading, FeC.State) -> Unit)? = null
    /** The radio's verdict on the last [send]. Called on the radio's thread. */
    @Volatile var onDelivered: ((Boolean) -> Unit)? = null
    @Volatile var lastHeardAt = 0L; private set
    /**
     * Log every page received, not only those that say something new. Set while the ride is on the trainer, so that
     * a session's log holds the whole conversation, whatever became of the steering.
     */
    @Volatile var verbose = false
    @Volatile private var channel: AntChannel? = null      // opened and closed on the radio's thread ([AntDebug]), written to from the ride loop
    private val state = FeC.State()
    private val last = HashMap<Int, String>()
    private fun log(s: String) = Recorder.rec("trainer $s")

    /** Opens the channel ([acquire] gives a channel on the ANT+ network). Safe to call again; does nothing while it is open. */
    fun open(acquire: () -> AntChannel) {
        if (channel != null || NUMBER == 0) return
        try {
            val ch = acquire()
            ch.setChannelEventHandler(object : IAntChannelEventHandler {
                override fun onChannelDeath() { log("channel death"); if (channel === ch) channel = null }
                override fun onReceiveMessage(type: MessageFromAntType, p: AntMessageParcel) {
                    when (type) {
                        MessageFromAntType.BROADCAST_DATA, MessageFromAntType.ACKNOWLEDGED_DATA -> {
                            val m: DataMessage = if (type == MessageFromAntType.BROADCAST_DATA) BroadcastDataMessage(p) else AcknowledgedDataMessage(p)
                            val page = FeC.feed(m.payload, state)
                            if (page < 0) return
                            if (lastHeardAt == 0L) log("link up")
                            lastHeardAt = System.currentTimeMillis()
                            // The raw page too, when it says something new (page 25 counts events, so it is new four times a second while ridden).
                            val hex = m.payload.joinToString("") { "%02x".format(it) }
                            if (verbose || last[page] != hex) {
                                last[page] = hex; Recorder.rec("ant fec $hex")
                                if (page == FeC.COMMAND_STATUS) log("status cmd=${state.commandId} seq=${state.commandSeq} st=${state.commandStatus}" + if (state.commandTargetW.isNaN()) "" else " w=${state.commandTargetW.roundToInt()}")
                                if (page == FeC.CAPABILITIES) log("caps max=${state.maxResistanceN} basic=${if (state.canBasic) 1 else 0} erg=${if (state.canTargetPower) 1 else 0} sim=${if (state.canSimulate) 1 else 0}")
                            }
                            try { onReading?.invoke(TrainerReading(state.power, state.cadence, state.speedMs, state.feState, state.targetFlag, state.status, state.distanceM), state) } catch (e: Throwable) {}
                        }
                        MessageFromAntType.CHANNEL_EVENT -> when (ChannelEventMessage(p).eventCode) {
                            EventCode.TRANSFER_TX_COMPLETED -> { log("ack"); try { onDelivered?.invoke(true) } catch (e: Throwable) {} }
                            EventCode.TRANSFER_TX_FAILED -> { log("send failed"); try { onDelivered?.invoke(false) } catch (e: Throwable) {} }
                            // The search gives up after a while so as not to starve the other channels; start it again.
                            EventCode.CHANNEL_CLOSED -> if (channel === ch) try { ch.open() } catch (e: Throwable) { log("reopen $e") }
                            EventCode.RX_FAIL_GO_TO_SEARCH -> { log("link lost, searching"); lastHeardAt = 0L }
                            else -> {}
                        }
                        else -> {}
                    }
                }
            })
            ch.assign(ChannelType.BIDIRECTIONAL_SLAVE)
            ch.setChannelId(ChannelId(NUMBER, FeC.DEVICE_TYPE, 0))
            ch.setPeriod(FeC.PERIOD)
            ch.setRfFrequency(FeC.RF_FREQUENCY)
            ch.setSearchTimeout(com.dsi.ant.message.LowPrioritySearchTimeout.TWENTY_FIVE_SECONDS, com.dsi.ant.message.HighPrioritySearchTimeout.DISABLED)
            ch.open()
            channel = ch
            log("channel open for $NUMBER")
        } catch (e: Throwable) { log("channel error $e") }
    }

    fun close() { try { channel?.release() } catch (e: Throwable) {}; channel = null; lastHeardAt = 0L; last.clear() }

    /** Hands one control page to the radio as an acknowledged message. False if there is no channel or the radio refused it. */
    fun send(page: ByteArray, what: String): Boolean {
        val ch = channel ?: return false
        return try { ch.startSendAcknowledgedData(page); log("send $what ${page.joinToString("") { "%02x".format(it) }}"); true } catch (e: Throwable) { log("send error $e"); false }
    }

    /** Asks the trainer for one of its pages ([FeC.COMMAND_STATUS] after a target: what it made of it; [FeC.CAPABILITIES] once: what it can do). Best effort. */
    fun ask(page: Int) { val ch = channel ?: return; try { ch.startSendAcknowledgedData(FeC.request(page)); log("ask $page") } catch (e: Throwable) {} }
}
