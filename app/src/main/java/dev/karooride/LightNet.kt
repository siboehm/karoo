package dev.karooride

import com.dsi.ant.channel.AntChannel
import com.dsi.ant.channel.IAntChannelEventHandler
import com.dsi.ant.message.ChannelId
import com.dsi.ant.message.ChannelType
import com.dsi.ant.message.EventCode
import com.dsi.ant.message.fromant.BroadcastDataMessage
import com.dsi.ant.message.fromant.ChannelEventMessage
import com.dsi.ant.message.fromant.MessageFromAntType
import com.dsi.ant.message.ipc.AntMessageParcel

/**
 * Wakes the Varia as a ride begins and puts it to standby as it ends, over ANT+ (docs/varia-rearvue-820.md, "ANT+:
 * wake, standby, state"). The unit is a bike light on ANT+; a computer "connects" it (page 33: its light
 * index goes from 0 to 1) and "disconnects" it (page 32). What that does to it:
 *  - connect: out of standby within a second, and only then is its Bluetooth, and with it the radar, there at all;
 *  - disconnect: standby (blue LED, no radar, no Bluetooth) at once;
 *  - no word from the computer for two minutes: the same as a disconnect. So a ride must ping it, and a Karoo that
 *    dies leaves a Varia that goes to sleep by itself.
 * The radar's data and the lamp's modes stay on Bluetooth ([Sensors]). A unit that will not be connected is left as it
 * is: awake it gives its radar over Bluetooth as before. Pure: times and pages in, the page to send out.
 */
class LightNetLogic(private val device: Int = setup.radarLightAnt) {
    companion object {
        const val CONNECT_EVERY_MS = 2_000L
        /** The unit waits two minutes; the profile asks for a ping at least every 30 s. */
        const val PING_EVERY_MS = 20_000L
        const val DISCONNECT_EVERY_MS = 1_000L
        /** The lamp's "off" over Bluetooth goes first ([Sensors.releaseRadar] closes that link 1.5 s later). */
        const val SIGN_OFF_AFTER_MS = 2_500L
        const val GIVE_UP_MS = 20_000L
        private const val CONTROLLER = 0xAA
        /** Page 33: be the main light (index 1), a tail light, lamp state as it is; the shared channel's transmission type ends in 6. */
        fun connect(device: Int) = byteArrayOf(0x21, 1, 1, CONTROLLER.toByte(), 0x40, device.toByte(), (device shr 8).toByte(), 0x06)
        /** Page 32: light index 1 goes. */
        val DISCONNECT = byteArrayOf(0x20, 1, CONTROLLER.toByte(), 1, 0, 0, 0, 0)
        /** Page 70, asking for page 18: the profile's ping. */
        val PING = byteArrayOf(0x46, 0, -1, -1, -1, 4, 0x12, 1)
    }
    var wanted = false; private set
    /** The light index it last said: 0 = not connected, 1 = connected, null = not heard since the channel was opened or lost. */
    var index: Int? = null; private set
    /** Nothing left to do: the channel can go. */
    var done = true; private set
    private var wantedAt = 0L; private var sentAt = Long.MIN_VALUE / 2

    fun want(now: Long, on: Boolean) { if (on == wanted) return; wanted = on; wantedAt = now; done = false; sentAt = Long.MIN_VALUE / 2 }
    /** A page of the unit. Returns a log line when its connection changed. */
    fun page(p: ByteArray): String? {
        if (p.size < 8 || p[0].toInt() != 1) return null
        val i = p[1].toInt() and 0x3f
        if (i == index) return null
        val was = index; index = i
        return if (i > 0) "connected index=$i" else if (was == null) "heard, not connected" else if (wanted) "let go by itself" else "standby"
    }
    fun lost() { index = null }
    /** The radio is being switched off: an unfinished sign-off is left to the unit's own two minutes. */
    fun radioOff() { index = null; if (!wanted) done = true }
    /** Once a second. The page to send now, or null. */
    fun tick(now: Long): ByteArray? {
        if (done) return null
        val i = index
        if (!wanted) {
            if (now - wantedAt < SIGN_OFF_AFTER_MS) return null
            if (i == 0 || now - wantedAt > GIVE_UP_MS) { done = true; return null }
            return if (i != null && due(now, DISCONNECT_EVERY_MS)) DISCONNECT else null
        }
        return when {
            i == null -> null
            i == 0 -> if (due(now, CONNECT_EVERY_MS)) connect(device) else null
            else -> if (due(now, PING_EVERY_MS)) PING else null
        }
    }
    private fun due(now: Long, every: Long): Boolean { if (now - sentAt < every) return false; sentAt = now; return true }
}

/** The channel for [LightNetLogic]. Everything here runs on the radio's thread ([AntDebug]), except the pages that arrive. */
object LightNet {
    /** The RearVue 820's ANT+ number (the same for its light, type 35, and its radar, type 40). */
    val DEVICE get() = setup.radarLightAnt
    private const val TYPE = 35
    private const val PERIOD = 4084
    private val logic = LightNetLogic()
    private var ch: AntChannel? = null
    private var refused = 0
    private fun log(s: String) = Recorder.rec("ant light $s")
    private fun now() = android.os.SystemClock.elapsedRealtime()

    fun want(on: Boolean, why: String) { if (DEVICE == 0) return; synchronized(logic) { if (logic.wanted != on) log("${if (on) "wake" else "sign off"}: $why"); logic.want(now(), on) } }

    /** Once a second while [busy]. [acquire] gives a channel on the ANT+ network. */
    fun tick(acquire: () -> AntChannel) {
        if (synchronized(logic) { logic.done }) { close(); return }
        if (ch == null) { try { open(acquire()) } catch (e: Throwable) { log("channel error $e") }; return }
        val page = synchronized(logic) { logic.tick(now()) } ?: return
        try { ch?.startSendAcknowledgedData(page) } catch (e: Throwable) { log("send $e") }
        if (page[0].toInt() == 0x21) { if (++refused % 30 == 5) log("connect not taken, tries=$refused (the radar may still be there over Bluetooth)") } else refused = 0
    }
    val busy get() = synchronized(logic) { !logic.done } || ch != null

    private fun open(c: AntChannel) {
        try {
            c.setChannelEventHandler(object : IAntChannelEventHandler {
                override fun onChannelDeath() { log("channel death"); if (ch === c) { ch = null; synchronized(logic) { logic.lost() } } }
                override fun onReceiveMessage(type: MessageFromAntType, p: AntMessageParcel) {
                    if (ch !== c) return
                    if (type == MessageFromAntType.BROADCAST_DATA) synchronized(logic) { logic.page(BroadcastDataMessage(p).payload) }?.let { log(it) }
                    else if (type == MessageFromAntType.CHANNEL_EVENT) when (ChannelEventMessage(p).eventCode) {
                        EventCode.CHANNEL_CLOSED -> try { c.open() } catch (e: Throwable) { log("reopen $e") }       // the search gives up after 25 s
                        EventCode.RX_FAIL_GO_TO_SEARCH -> { synchronized(logic) { logic.lost() }; log("lost, searching") }
                        else -> {}
                    }
                }
            })
            c.assign(ChannelType.BIDIRECTIONAL_SLAVE)
            c.setChannelId(ChannelId(DEVICE, TYPE, 0)); c.setPeriod(PERIOD); c.setRfFrequency(57)
            c.setSearchTimeout(com.dsi.ant.message.LowPrioritySearchTimeout.TWENTY_FIVE_SECONDS, com.dsi.ant.message.HighPrioritySearchTimeout.DISABLED)
            ch = c; c.open()
        } catch (e: Throwable) { ch = null; try { c.release() } catch (e2: Throwable) {}; throw e }
    }
    fun radioOff() { close(); synchronized(logic) { logic.radioOff() } }
    fun close() { val c = ch ?: return; ch = null; synchronized(logic) { logic.lost() }; try { c.release() } catch (e: Throwable) {} }
}
