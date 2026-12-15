package dev.karooride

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
 * Pedal power over ANT+ (Bike Power, device type 11). With [PedalRadio.ANT] ([RideSetup.powerOver]) this is the only
 * radio the pedals are read over and no Bluetooth connection to them exists. This file: the pages into watts, rpm and
 * battery ([AntPowerDecoder], [AntBattery]), one channel per pedal set ([AntPower]), the crank count the bike choice
 * needs ([AntCranks]), the log's `power src=` lines ([AntOnly]), and how much arrives ([AntRate]).
 *
 * Why ANT+ alone: Favero Assioma pedals send the same power over both radios, equal to the watt. With a Bluetooth link
 * open, Assioma PRO MX pedals on firmware 7.330 went silent for about a minute now and then (the link ends with
 * `status=8`). Their own crank count began again at 0 each time, so the pedals had restarted, and they were silent on
 * ANT+ for the same time: listening to both fills no gap. Whether the Bluetooth connection is what makes them restart
 * is not proven.
 *
 * [PowerFallback] is the other arrangement, for [PedalRadio.BLE]: Bluetooth first, the broadcast while it is silent.
 * See docs/favero-assioma-pedals.md.
 */

/** One new measurement out of the broadcast. [cadence] is rpm, or -1 when the page does not say. */
data class AntPowerReading(val watts: Int, val cadence: Int, val page: Int)

/**
 * ANT+ Bike Power pages into readings. One per channel; pages are fed in the order they arrive.
 *
 *  - 0x10, power-only: byte 1 counts the measurements, byte 3 is the cadence (0xFF: not known), bytes 6-7 the power
 *    in watts (little-endian). A page is sent four times a second and measured about once: only a page whose count
 *    has moved is a reading.
 *  - 0x12, crank torque: byte 1 counts crank revolutions, bytes 4-5 are the time of the last one in 1/2048 s, bytes
 *    6-7 the torque added up in 1/32 Nm. Power is what lies between two pages: 128·π·Δtorque/Δtime. The Assioma PRO
 *    MX does not send it, the Duo does. Used only on a channel that has never shown a 0x10: one page speaks, not two.
 *  - Everything else (0x13 pedal smoothness, 0x50-0x52 maker, product, battery) says nothing here.
 */
class AntPowerDecoder {
    companion object { const val POWER_ONLY = 0x10; const val CRANK_TORQUE = 0x12; const val MAX_W = 3000 }
    private var count10 = -1
    private var has10 = false
    private var count12 = -1; private var period12 = 0; private var torque12 = 0
    /** Counts the new measurements seen (of the page that speaks), whether or not a reading came of them. */
    var events = 0L; private set

    fun reset() { count10 = -1; has10 = false; count12 = -1 }

    fun feed(p: ByteArray): AntPowerReading? {
        if (p.size < 8) return null
        fun u8(i: Int) = p[i].toInt() and 0xff
        fun u16(i: Int) = u8(i) or (u8(i + 1) shl 8)
        when (u8(0)) {
            POWER_ONLY -> {
                has10 = true
                if (u8(1) == count10) return null
                count10 = u8(1); events++
                val w = u16(6); if (w > MAX_W) return null
                return AntPowerReading(w, u8(3).let { if (it == 0xff) -1 else it }, POWER_ONLY)
            }
            CRANK_TORQUE -> {
                val count = u8(1); val period = u16(4); val torque = u16(6)
                if (count == count12) return null
                val revs = if (count12 < 0) 0 else (count - count12) and 0xff
                val dPeriod = (period - period12) and 0xffff; val dTorque = (torque - torque12) and 0xffff
                count12 = count; period12 = period; torque12 = torque; if (!has10) events++
                // The first page has nothing before it; and after more than 20 revolutions unheard the 32 s clock may have gone round.
                if (has10 || revs !in 1..20 || dPeriod == 0) return null
                val w = (128 * Math.PI * dTorque / dPeriod).roundToInt(); if (w > MAX_W) return null
                val cad = u8(3).let { if (it == 0xff) (revs * 60.0 * 2048 / dPeriod).roundToInt().coerceIn(0, 250) else it }
                return AntPowerReading(w, cad, CRANK_TORQUE)
            }
        }
        return null
    }
}

/**
 * Coasting. The Assioma Duo measures once a crank turn: while the cranks stand still it goes on sending the same
 * measurement over and over (seen: `count 159, 297 W` for 93 s of coasting), where the PRO MX sends a new one of 0 W
 * each second. Repeats alone for [AFTER_MS] are 0 W and 0 rpm, said once a second like any measurement. Only a channel
 * that hears nothing is "no signal"; 0 W and no signal are not the same.
 */
class AntCoasting {
    companion object { const val AFTER_MS = 3_500L; const val EVERY_MS = 1_000L }     // 3.5 s: a turn at 17 rpm
    private var measuredAt = 0L; private var saidAt = 0L
    fun measured(now: Long) { measuredAt = now }
    /** A message without a new measurement. True: it stands for 0 W now. */
    fun repeat(now: Long): Boolean {
        if (measuredAt == 0L || now - measuredAt < AFTER_MS || now - saidAt < EVERY_MS) return false
        saidAt = now; return true
    }
    fun reset() { measuredAt = 0L; saidAt = 0L }
}

/**
 * Common page 0x52, battery status, which ANT+ power meters send now and then (the PRO MX: `52ff01000000fab3`, the Duo:
 * `52ff0120f10033a4`; about every 30 s on the air). Byte 6 is the voltage's fraction in 1/256 V; byte 7 has the whole
 * volts in bits 0-3 (15: not said) and the status in bits 4-6: 1 new, 2 good, 3 ok, 4 low, 5 critical. There is no
 * percentage on ANT+. Seen beside the Bluetooth level: PRO MX "ok" with 3.96 to 3.99 V at 70 to 74 %; the Duo "good"
 * at 4.20 V. Where the pedals put "low" is not known.
 */
data class AntBattery(val status: Int, val volts: Double) {
    val word: String get() = WORDS[status]
    /** Low or critical: charge. */
    val low: Boolean get() = status >= 4
    /** As the log has it after `bat POWER `: `status=ok v=3.98`. */
    fun text() = "status=$word" + if (volts > 0) " v=%.2f".format(java.util.Locale.US, volts) else ""
    companion object {
        const val PAGE = 0x52
        val WORDS = listOf("", "new", "good", "ok", "low", "critical")
        fun of(p: ByteArray): AntBattery? {
            if (p.size < 8 || (p[0].toInt() and 0xff) != PAGE) return null
            val d = p[7].toInt() and 0xff; val status = (d shr 4) and 7; val coarse = d and 0x0f
            if (status !in 1..5) return null
            return AntBattery(status, if (coarse == 0x0f) 0.0 else coarse + (p[6].toInt() and 0xff) / 256.0)
        }
    }
}

/**
 * The cumulative crank revolutions [BikeChooser] counts with, for a meter heard over ANT+: the power-only page has
 * the cadence and no crank count, so the revolutions are the cadence added up over the time between readings (at
 * most 3 s of it for one reading: a gap is not pedalling). 80 rpm for three seconds is four revolutions.
 */
class AntCranks {
    private var turns = 0.0; private var lastAt = 0L
    fun count(now: Long, cadenceRpm: Int): Int {
        if (lastAt != 0L && cadenceRpm > 0) turns += cadenceRpm / 60.0 * ((now - lastAt).coerceIn(0L, 3000L) / 1000.0)
        lastAt = now
        return (turns + 1e-6).toInt() and 0xffff
    }
}

/**
 * The log lines for the pedals' power with ANT+ as their only radio: when the ride's power begins to come
 * (`power src=ant dev=12345`), when it stops (`power src=none was=ant for=1812.3s ant-silent=5.0s dev=12345
 * last=255W/77rpm pedalling=1 moving=1`: nothing new for [SILENT_MS]; `pedalling=1` when the last readings before
 * the silence had the cranks turning, which pedals that go to sleep at a stop do not), and when it is back
 * (`power src=ant was=none silent=70.3s dev=12345`). So `grep 'power src=none.*pedalling=1'` over the logs
 * finds the real dropouts. Pure: times in, lines out.
 */
class AntOnly {
    companion object {
        /** No new measurement for this long is a loss (the pedals measure once a second; the engine shows 0 W after 4.5 s). */
        const val SILENT_MS = 5_000L
        /** For the page and the bar: the power meter is there while its last measurement is at most this old. */
        const val LIVE_MS = 6_000L
        private const val NEVER = Long.MIN_VALUE / 2
    }
    var live = false; private set
    private var lastAt = NEVER; private var since = NEVER; private var lastPedalAt = NEVER
    private var lastW = 0; private var lastCad = 0; private var dev = 0
    private fun s(ms: Long) = "%.1f".format(java.util.Locale.US, ms / 1000.0)

    /** A measurement that is the ride's. Returns the line if power has just begun or come back. */
    fun reading(now: Long, device: Int, watts: Int, cadence: Int): String? {
        val line = if (live && device == dev) null
            else if (live) "power src=ant dev=$device was=ant/$dev"
            else if (lastAt == NEVER) "power src=ant dev=$device"
            else "power src=ant was=none silent=${s(now - lastAt)}s dev=$device"
        if (line != null) since = now
        live = true; dev = device; lastAt = now; lastW = watts; lastCad = maxOf(cadence, 0)
        if (watts > 0 || cadence > 0) lastPedalAt = now
        return line
    }
    /** Once a second. Returns the line when the power has just been lost. */
    fun tick(now: Long, moving: Boolean): String? {
        if (!live || now - lastAt <= SILENT_MS) return null
        live = false
        return "power src=none was=ant for=${s(lastAt - since)}s ant-silent=${s(now - lastAt)}s dev=$dev last=${lastW}W/${lastCad}rpm pedalling=${if (lastAt - lastPedalAt <= 3000) 1 else 0} moving=${if (moving) 1 else 0}"
    }
    /** The ride is over, or the Karoo sleeps: what follows is no loss. */
    fun reset() { live = false; lastAt = NEVER; since = NEVER; lastPedalAt = NEVER; dev = 0 }
}

/**
 * Which of the pedals' two voices the ride's power comes from. Pure: times in, the source out.
 *
 *  - Bluetooth is the source whenever it speaks. A Bluetooth measurement always takes the ride back, at once.
 *  - ANT+ takes over when Bluetooth has given this ride power before ([reset] forgets that: a ride ended, the Karoo
 *    slept), has now said nothing for [BLE_SILENT_MS] (it notifies once a second; the engine shows 0 W after 4.5 s),
 *    and the broadcast has a measurement no older than [ANT_FRESH_MS]. Pedals that go to sleep at a stop end both at
 *    the same moment: by the time Bluetooth has been silent 3 s the last broadcast is as old, and nothing switches.
 *  - Once ANT+ has the ride it keeps it through lost packets, until it has itself been silent for [GONE_MS]; then
 *    there is no source (NONE), until either speaks.
 * The ride is given one source's numbers at a time, so nothing can be counted twice; every change is one log line
 * (`power src=ant …`, `power src=ble …`, `power src=none …`).
 */
class PowerFallback {
    enum class Src { NONE, BLE, ANT }
    companion object {
        const val BLE_SILENT_MS = 3_000L; const val ANT_FRESH_MS = 2_500L; const val GONE_MS = 15_000L
        /** How long one broadcast measurement stands on the page: the engine's own time for a reading (RideEngine.tick). */
        const val SHOWN_MS = 4_500L
        private const val NEVER = Long.MIN_VALUE / 2
    }
    var src = Src.NONE; private set
    private var lastBle = NEVER; private var lastAnt = NEVER; private var since = NEVER
    /** Seconds of this ride (since [reset]) that ANT+ was the source, for the log. */
    var antMs = 0L; private set

    /** A Bluetooth measurement of the ride's power meter. Returns the log line if the source changed. */
    fun ble(now: Long): String? { lastBle = now; return decide(now) }
    /** A new measurement out of the broadcast. Returns the log line if the source changed; then ask [src] whether it is the ride's. */
    fun ant(now: Long): String? { lastAnt = now; return decide(now) }
    /** Once a second. */
    fun tick(now: Long): String? = decide(now)
    /** ANT+ is the source and its last measurement is fresh enough to stand on the page: the power meter is not "lost". */
    fun covering(now: Long) = src == Src.ANT && now - lastAnt <= SHOWN_MS
    /** Bluetooth gave power on this ride and is silent now (whatever ANT+ does): the broadcast's rate is logged more often. */
    fun bleSilent(now: Long) = lastBle != NEVER && now - lastBle > BLE_SILENT_MS
    fun reset() { src = Src.NONE; lastBle = NEVER; lastAnt = NEVER; since = NEVER; antMs = 0 }

    private fun decide(now: Long): String? {
        val bleAge = now - lastBle; val antAge = now - lastAnt
        val want = when {
            lastBle == NEVER -> Src.NONE                                   // never before Bluetooth has given this ride power
            bleAge <= BLE_SILENT_MS -> Src.BLE
            antAge <= ANT_FRESH_MS -> Src.ANT
            src == Src.ANT && antAge <= GONE_MS -> Src.ANT
            src == Src.BLE && bleAge <= GONE_MS -> Src.BLE                  // silent, and nothing to turn to yet
            else -> Src.NONE
        }
        if (want == src) return null
        val was = src; val held = if (since == NEVER) 0 else now - since
        if (was == Src.ANT) antMs += held
        src = want; since = now
        fun s(ms: Long) = "%.1f".format(java.util.Locale.US, ms / 1000.0)
        return when (want) {
            Src.BLE -> if (was == Src.NONE && held == 0L) "power src=ble" else "power src=ble was=${was.name.lowercase()} for=${s(held)}s"
            Src.ANT -> "power src=ant was=${was.name.lowercase()} ble-silent=${s(bleAge)}s"
            Src.NONE -> "power src=none was=${was.name.lowercase()} for=${s(held)}s ble-silent=${s(bleAge)}s ant-silent=${if (lastAnt == NEVER) "ever" else s(antAge) + "s"}"
        }
    }
}

/**
 * How much of the broadcast arrives, for the log: one line a minute, one every ten seconds while Bluetooth is silent
 * (the seconds that matter). `ant pwr dev=12345 msgs=241 events=60 s=60 ble=live src=ble`: messages received (the
 * pedals send 4.005 a second: 240 a minute is all of them), new measurements among them (about one a second), over
 * how many seconds. A line with `msgs=0` is a channel that is open and hears nothing. With ANT+ as the only radio
 * ([bleField] false) there is no `ble=`, and the ten-second lines are written while the power is gone (`src=none`).
 */
class AntRate(private val everyMs: Long = 60_000L, private val closeMs: Long = 10_000L, private val bleField: Boolean = true) {
    private var msgs = 0; private var events = 0; private var from = 0L; private var wasSilent = false
    @Synchronized fun message(newEvent: Boolean) { msgs++; if (newEvent) events++ }
    /** Once a second while the channel is open. Returns the line when one is due. */
    @Synchronized fun tick(now: Long, device: Int, bleSilent: Boolean, src: String): String? {
        if (from == 0L || now < from) { from = now; msgs = 0; events = 0; wasSilent = bleSilent; return null }
        // Bluetooth has just gone silent, or is back: the count so far is closed with it, so that each line is all of one kind.
        if (bleSilent == wasSilent && now - from < (if (bleSilent) closeMs else everyMs)) return null
        val line = "ant pwr dev=$device msgs=$msgs events=$events s=${(now - from + 500) / 1000}${if (bleField) " ble=" + (if (wasSilent) "silent" else "live") else ""} src=$src"
        from = now; msgs = 0; events = 0; wasSilent = bleSilent
        return line
    }
    @Synchronized fun reset() { from = 0L; msgs = 0; events = 0 }
}

/**
 * The channels: one for each pedal set that is wanted, by its ANT+ number ([Known.ant]) on the ANT+ network, opened
 * from [AntDebug]. With [PedalRadio.ANT]: every known pedal set while the bike is not settled (whichever is pedalled
 * settles it, [Sensors.antReading]), then the settled bike's alone. Never a wildcard: a trainer and strangers' power
 * meters are device type 11 too. Each searches at low priority only, so the search for pedals that are asleep never
 * takes reception from the derailleur's channel; awake pedals are still found within a second.
 */
object AntPower {
    const val DEVICE_TYPE = 11
    /** Bike Power: 8182/32768 s, 4.005 messages a second. */
    const val PERIOD = 8182
    const val RF_FREQUENCY = 57

    /** A new measurement of pedal set [Int], and the page it came in. Called on the radio's thread. */
    @Volatile var onReading: ((Int, AntPowerReading, ByteArray) -> Unit)? = null
    /** The first message of a pedal set since its channel was opened or lost it. Radio thread. */
    @Volatile var onHeard: ((Int) -> Unit)? = null
    /** The channel has lost its pedal set and searches again. Radio thread. */
    @Volatile var onLost: ((Int) -> Unit)? = null
    /** A battery page. Radio thread. */
    @Volatile var onBattery: ((Int, AntBattery) -> Unit)? = null

    private class Ch(val number: Int, val channel: AntChannel) { val decoder = AntPowerDecoder(); val coasting = AntCoasting(); val rate = AntRate(bleField = setup.powerOver == PedalRadio.BLE); @Volatile var heard = false }
    private val channels = java.util.concurrent.ConcurrentHashMap<Int, Ch>()
    /** The pedal sets a channel is open for. */
    val devices: Set<Int> get() = channels.keys.toSortedSet()
    /** The one device with [PedalRadio.BLE] (one channel at most); 0: no channel. */
    val device: Int get() = channels.keys.minOrNull() ?: 0
    fun rate(number: Int): AntRate? = channels[number]?.rate
    private fun log(s: String) = Recorder.rec("ant pwr $s")

    /** Makes the open channels those for [numbers]: closes the others (saying [why]), opens what is missing ([acquire] gives a channel on the ANT+ network). Main thread. */
    fun want(numbers: Set<Int>, why: String, acquire: () -> AntChannel) {
        for (n in channels.keys.toList()) if (n !in numbers) close(n, why)
        for (n in numbers) if (n != 0 && !channels.containsKey(n)) open(n, acquire)
    }

    private fun open(number: Int, acquire: () -> AntChannel) {
        try {
            val ch = acquire()
            val c = Ch(number, ch)
            ch.setChannelEventHandler(object : IAntChannelEventHandler {
                override fun onChannelDeath() { log("channel death dev=$number"); if (channels[number] === c) { channels.remove(number); if (c.heard) try { onLost?.invoke(number) } catch (e: Throwable) {} } }
                override fun onReceiveMessage(type: MessageFromAntType, p: AntMessageParcel) {
                    when (type) {
                        MessageFromAntType.BROADCAST_DATA, MessageFromAntType.ACKNOWLEDGED_DATA -> {
                            val m: DataMessage = if (type == MessageFromAntType.BROADCAST_DATA) BroadcastDataMessage(p) else AcknowledgedDataMessage(p)
                            if (channels[number] !== c) return
                            if (!c.heard) { c.heard = true; log("heard dev=$number"); try { onHeard?.invoke(number) } catch (e: Throwable) {} }
                            val page = m.payload
                            val before = c.decoder.events
                            val r = c.decoder.feed(page)
                            val new = c.decoder.events != before
                            c.rate.message(new)
                            val at = android.os.SystemClock.elapsedRealtime()
                            if (new) c.coasting.measured(at)
                            else if (c.coasting.repeat(at)) try { onReading?.invoke(number, AntPowerReading(0, 0, AntPowerDecoder.POWER_ONLY), page.clone()) } catch (e: Throwable) {}
                            if (r != null) try { onReading?.invoke(number, r, page.clone()) } catch (e: Throwable) {}
                            else AntBattery.of(page)?.let { b -> try { onBattery?.invoke(number, b) } catch (e: Throwable) {} }
                        }
                        MessageFromAntType.CHANNEL_EVENT -> when (ChannelEventMessage(p).eventCode) {
                            // The low-priority search gives up after 25 s; start it again (pedals asleep at a stop wake up later).
                            EventCode.CHANNEL_CLOSED -> if (channels[number] === c) try { ch.open() } catch (e: Throwable) { log("reopen dev=$number $e") }
                            EventCode.RX_FAIL_GO_TO_SEARCH -> { c.heard = false; c.decoder.reset(); c.coasting.reset(); log("lost dev=$number, searching"); try { onLost?.invoke(number) } catch (e: Throwable) {} }
                            else -> {}
                        }
                        else -> {}
                    }
                }
            })
            try {
                ch.assign(ChannelType.BIDIRECTIONAL_SLAVE)
                ch.setChannelId(ChannelId(number, DEVICE_TYPE, 0))
                ch.setPeriod(PERIOD)
                ch.setRfFrequency(RF_FREQUENCY)
                ch.setSearchTimeout(com.dsi.ant.message.LowPrioritySearchTimeout.TWENTY_FIVE_SECONDS, com.dsi.ant.message.HighPrioritySearchTimeout.DISABLED)
                channels[number] = c
                ch.open()
            } catch (e: Throwable) { channels.remove(number); try { ch.release() } catch (e2: Throwable) {}; throw e }
            log("channel open for $number")
        } catch (e: Throwable) { log("channel error dev=$number $e") }
    }

    private fun close(number: Int, why: String) {
        val c = channels.remove(number) ?: return
        try { c.channel.release() } catch (e: Throwable) {}
        if (why.isNotEmpty()) log("channel closed dev=$number: $why")
    }

    /** Closes every channel. Nothing is reported for them ([onLost]): whoever closes knows. */
    fun close(why: String = "") { for (n in channels.keys.toList()) close(n, why) }
}
