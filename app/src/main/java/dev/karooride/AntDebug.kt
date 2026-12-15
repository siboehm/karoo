package dev.karooride

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.os.IBinder
import android.util.Log
import com.dsi.ant.AntService
import com.dsi.ant.channel.AntChannel
import com.dsi.ant.channel.Capabilities
import com.dsi.ant.channel.IAntChannelEventHandler
import com.dsi.ant.message.ChannelId
import com.dsi.ant.message.ChannelType
import com.dsi.ant.message.ExtendedAssignment
import com.dsi.ant.message.LibConfig
import com.dsi.ant.message.fromant.AcknowledgedDataMessage
import com.dsi.ant.message.fromant.BroadcastDataMessage
import com.dsi.ant.message.fromant.DataMessage
import com.dsi.ant.message.fromant.MessageFromAntType
import com.dsi.ant.message.ipc.AntMessageParcel

/**
 * Listens to everything on the ANT+ network with one background-scan channel. Every broadcast whose payload
 * changed is recorded; gear position (Shifting profile, device type 34) is decoded and handed to [onGear].
 * Needs `io.hammerhead.phoneservice` disabled on the Karoo: while it runs, the radio does not answer us.
 */
object AntDebug {
    /** (rear gear index from 0, rear gear count, front index, front count, source: "ant/<number>"). Index 31 / count 0 mean unknown. */
    @Volatile var onGear: ((Int, Int, Int, Int, String) -> Unit)? = null
    /** Any broadcast from the ridden bike's own derailleur, whether or not it carried a gear. */
    @Volatile var onHeard: (() -> Unit)? = null
    /** Byte 5 of the derailleur's shifting page: its counts of shifts that could not be made. After [onGear] for the same page. */
    @Volatile var onFailedShifts: ((Int) -> Unit)? = null
    /** A derailleur channel is open (true), or none is (false). */
    @Volatile var onListening: ((Boolean) -> Unit)? = null
    const val SHIFTING = 34
    private var channel: AntChannel? = null
    // Each channel's messages arrive on a receive thread of its own, and several write here.
    private val last = java.util.concurrent.ConcurrentHashMap<String, String>()
    private fun log(s: String) { Log.i("RideAnt", s); Recorder.rec("ant $s") }

    private var connection: ServiceConnection? = null
    @Volatile private var boundTo: Context? = null
    /**
     * Counts starts, stops and reconnections of the radio service, so that a set-up retry can tell it is out of date.
     * Written on the main thread.
     */
    @Volatile private var generation = 0

    /**
     * Every call into the radio service (acquiring, setting up, opening and releasing a channel) is a round trip to
     * another process that returns when the radio has answered: 1 to 2 s per channel. On the main thread that is 3 to
     * 6 s without a page drawn, a button taken or a sensor heard, at every start, wake and end of a ride. So all of it
     * happens on this thread, in the order it was asked for. The channel fields below belong to it; binding and
     * unbinding stay on the main thread.
     */
    private val radio: android.os.Handler by lazy { android.os.Handler(android.os.HandlerThread("ant").apply { start() }.looper) }
    private val ui = android.os.Handler(android.os.Looper.getMainLooper())
    /** For tests: called with the name of each piece of radio work as it begins, on the thread it runs on. */
    @Volatile internal var probe: ((String) -> Unit)? = null
    /** The first line of everything that talks to the radio: logs an error if it runs on the main thread. */
    private fun radioWork(what: String) {
        try { probe?.invoke(what) } catch (e: Throwable) {}
        if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) Recorder.rec("err ant on-main $what")
    }
    private var stopLock: android.os.PowerManager.WakeLock? = null

    /**
     * Closes every channel and lets go of the radio service, so the radio stops waking the processor while asleep.
     * Returns at once. The channels are released on the radio's thread, under a wake lock of their own because the
     * caller is about to let go of the processor, and the service is unbound after that.
     */
    fun stop() {
        val conn = connection; val ctx = boundTo
        connection = null
        generation++
        val lock = try { stopLock ?: (ctx?.getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager)?.newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "ride:ant")?.apply { setReferenceCounted(false) }?.also { stopLock = it } } catch (e: Throwable) { null }
        try { lock?.acquire(60_000L) } catch (e: Throwable) {}
        radio.post {
            radioWork("stop")
            try { channel?.release() } catch (e: Throwable) {}
            try { shiftChannel?.release() } catch (e: Throwable) {}
            Trainer.close(); AntPower.close(); LightNet.radioOff()
            channel = null; shiftChannel = null; provider = null
            try { onListening?.invoke(false) } catch (e: Throwable) {}
            log("stopped")
            ui.post {
                try { conn?.let { ctx?.unbindService(it) } } catch (e: Throwable) {}
                // Not while a start that came meanwhile (a wake right after the sleep) is setting the radio up again.
                if (connection == null) try { lock?.release() } catch (e: Throwable) {}
            }
        }
    }

    fun start(ctx: Context) {
        if (connection != null) return
        try {
            boundTo = ctx
            val conn = object : ServiceConnection {
                override fun onServiceConnected(n: ComponentName, b: IBinder) {
                    val h = radio
                    var tries = 0
                    val mine = ++generation
                    fun attempt() {
                        // Stopped (asleep) or bound again since this was scheduled: an old retry must not open channels that
                        // nobody would close.
                        if (mine != generation) return
                        tries++
                        radioWork("setup")
                        try {
                            val provider = AntService(b).channelProvider
                            val caps = Capabilities().apply { supportBackgroundScanning(true) }
                            val n = provider.numChannelsAvailable
                            if (tries % 12 == 1) log("try $tries channels available=$n bgscan=${provider.getNumChannelsAvailable(caps)}")
                            if (n == 0) { h.postDelayed({ attempt() }, 5000); return }
                            // On an outdoor ride neither the scan nor the trainer's channel is open ([setOutdoor]).
                            if (!outdoor) openScan(provider, ctx)
                            AntDebug.provider = provider
                            applyBike()
                            // The trainer has a channel of its own, on the same predefined network ([Trainer]).
                            if (!outdoor) Trainer.open { acquireAntPlus(provider, ctx, Capabilities()) }
                        } catch (e: Throwable) {
                            log("setup error $e")
                            if (tries < 200) h.postDelayed({ attempt() }, 15000)
                        }
                    }
                    h.post { attempt() }
                }
                override fun onServiceDisconnected(n: ComponentName) { log("service disconnected") }
            }
            connection = conn
            val ok = AntService.bindService(ctx, conn)
            log("bind=$ok")
        } catch (e: Throwable) { log("bind error $e") }
    }

    /** The background scan. Throws when it cannot be set up, after giving back a channel that was acquired for it. */
    private fun openScan(provider: com.dsi.ant.channel.AntChannelProvider, ctx: Context) {
        // The Karoo's radio service has a predefined ANT+ network (raw value 1) that the public library's enum does not
        // list, and it only takes 16-byte private keys. Ask for network 1 through the library's own communicator.
        val ch = acquireAntPlus(provider, ctx, Capabilities().apply { supportBackgroundScanning(true) })
        try {
            ch.setChannelEventHandler(handler)
            ch.assign(ChannelType.BIDIRECTIONAL_SLAVE, ExtendedAssignment().apply { enableBackgroundScanning() })
            ch.setAdapterWideLibConfig(LibConfig().apply { enableChannelIdOutput = true; enableRssiOutput = true })
            ch.setChannelId(ChannelId(0, 0, 0))
            ch.setPeriod(8070)
            ch.setRfFrequency(57)
            ch.open()
        } catch (e: Throwable) { try { ch.release() } catch (e2: Throwable) {}; throw e }
        channel = ch
        log("background scan open")
    }

    /**
     * Whether an outdoor ride is under way: from ten seconds of real movement until five minutes after it stops or the
     * ride is ended, like the radar's link ([RadarLinkPolicy]). While it is, two channels that can find nothing useful
     * are closed: the trainer's, which would search all ride, and the background scan, which keeps the radio listening
     * without pause to hear strangers' sensors and, a second time, the ones linked over Bluetooth. The derailleur's own
     * channel stays. Any thread.
     */
    fun setOutdoor(on: Boolean) { radio.post {
        if (outdoor == on) return@post
        outdoor = on
        radioWork("outdoor")
        val ctx = boundTo ?: return@post; val p = provider ?: return@post
        if (on) {
            try { channel?.release() } catch (e: Throwable) {}
            channel = null; Trainer.close()
            log("scan and trainer channels closed: riding outdoors")
        } else {
            try { if (channel == null) openScan(p, ctx) } catch (e: Throwable) { log("scan reopen $e") }
            Trainer.open { acquireAntPlus(p, ctx, Capabilities()) }
        }
    } }
    @Volatile private var outdoor = false
    private val scanLog = AntScanLog()

    /**
     * Shifting page 1: byte 3 = current gear (rear in bits 0-4, front in bits 5-7), byte 4 = gear counts packed the
     * same way (layout as decoded by Hammerhead's own sensor service; see docs/sram-axs.md).
     */
    private fun gearFrom(payload: ByteArray) {
        try { onHeard?.invoke() } catch (e: Throwable) {}
        if (payload.size < 5 || (payload[0].toInt() and 0xff) != 1) return
        val cur = payload[3].toInt() and 0xff; val tot = payload[4].toInt() and 0xff
        try { onGear?.invoke(cur and 0x1f, tot and 0x1f, cur shr 5, tot shr 5, "ant/$DERAILLEUR") } catch (e: Throwable) {}
        // Byte 5: shifts that could not be made (a press with no gear left), see [GearTracker.failedShiftCounts].
        if (payload.size >= 6) try { onFailedShifts?.invoke(payload[5].toInt() and 0xff) } catch (e: Throwable) {}
    }

    // --- Which derailleur is listened for follows the bike ([RideSetup.wantsAxs]): also while the bike is not known yet. When
    // --- bikes are stored together, another bike's derailleur is often awake at the start.
    @Volatile private var bike: String? = null
    @Volatile private var bikeSettled = false
    private var provider: com.dsi.ant.channel.AntChannelProvider? = null

    /** The bike in use (null = not known yet) and whether its cranks have turned. Any thread. */
    fun setBike(b: String?, settled: Boolean) { bike = b; bikeSettled = settled; radio.post { applyBike() } }

    /**
     * Called now and then from the service's tick: a pedal channel that could not be opened, or died, is asked for again.
     * With ANT+ as the pedals' only radio, a missing channel is a ride without power. Any thread.
     */
    fun keepPower() { radio.post { if (provider != null && AntPower.devices != setup.powerChannels(bike, bikeSettled, setup.powerOver)) applyBike() } }

    /** The Varia radar is to be awake (a ride is under way) or in standby: [LightNet]. Any thread. */
    fun light(on: Boolean, why: String) { radio.post { LightNet.want(on, why); if (!lightTicking) { lightTicking = true; lightTick() } } }
    private var lightTicking = false
    private fun lightTick() {
        radioWork("light")
        val ctx = boundTo; val p = provider
        if (ctx != null && p != null) LightNet.tick { acquireAntPlus(p, ctx, Capabilities()) }
        if (LightNet.busy) radio.postDelayed({ lightTick() }, 1000) else lightTicking = false
    }

    private fun applyBike() {
        radioWork("bike")
        val ctx = boundTo ?: return; val provider = provider ?: return
        val wantSram = setup.wantsAxs(bike)
        if (!wantSram && shiftChannel != null) { try { shiftChannel?.release() } catch (e: Throwable) {}; shiftChannel = null; log("shift channel closed: bike is $bike") }
        if (wantSram && shiftChannel == null) openDedicated(ctx, provider)
        // The pedals' ANT+ channels ([AntPower]): every known pedal set until the bike is settled, then its own alone.
        AntPower.want(setup.powerChannels(bike, bikeSettled, setup.powerOver), "bike is ${if (bikeSettled) bike else "not settled"}") { acquireAntPlus(provider, ctx, Capabilities()) }
        try { onListening?.invoke(shiftChannel != null) } catch (e: Throwable) {}
    }

    // --- A channel of its own for the SRAM AXS derailleur. The background scan hears every device in turn, so a shift can
    // --- take seconds to show (measured: median 0.6 s, worst 9 s). A dedicated channel receives every broadcast, four a
    // --- second.
    val DERAILLEUR get() = setup.axs?.ant ?: 0
    private var shiftChannel: AntChannel? = null
    private var dedicatedTried = 0L
    private fun openDedicated(ctx: Context, provider: com.dsi.ant.channel.AntChannelProvider) {
        try {
            val ch = acquireAntPlus(provider, ctx, Capabilities())
            ch.setChannelEventHandler(object : IAntChannelEventHandler {
                override fun onChannelDeath() { log("shift channel death"); if (shiftChannel === ch) shiftChannel = null }
                override fun onReceiveMessage(type: MessageFromAntType, p: AntMessageParcel) {
                    when (type) {
                        MessageFromAntType.BROADCAST_DATA -> { val m = BroadcastDataMessage(p); gearFrom(m.payload)
                            val hex = m.payload.joinToString("") { "%02x".format(it) }
                            if (last["shift"] != hex) { last["shift"] = hex; Recorder.rec("ant shiftch $hex") } }
                        MessageFromAntType.CHANNEL_EVENT -> {
                            val code = com.dsi.ant.message.fromant.ChannelEventMessage(p).eventCode
                            if (code == com.dsi.ant.message.EventCode.CHANNEL_CLOSED) { if (shiftChannel === ch) try { ch.open() } catch (e: Throwable) { log("shift reopen $e") } }
                            else if (code == com.dsi.ant.message.EventCode.RX_FAIL_GO_TO_SEARCH) Recorder.rec("ant shiftch lost, searching")
                        }
                        else -> {}
                    }
                }
            })
            ch.assign(ChannelType.BIDIRECTIONAL_SLAVE)
            ch.setChannelId(ChannelId(DERAILLEUR, SHIFTING, 0))
            ch.setPeriod(8192)
            ch.setRfFrequency(57)
            ch.open()
            shiftChannel = ch
            log("shift channel open for $DERAILLEUR")
        } catch (e: Throwable) { log("shift channel error $e") }
    }

    private fun acquireAntPlus(provider: com.dsi.ant.channel.AntChannelProvider, ctx: Context, caps: Capabilities): AntChannel {
        val f = provider.javaClass.getDeclaredField("mAntChannelProvider").apply { isAccessible = true }
        val comm = f.get(provider)
        val m = comm.javaClass.methods.first { it.name == "acquireChannel" && it.parameterTypes.size == 5 }
        val error = android.os.Bundle()
        val ipc = m.invoke(comm, ctx, 1, caps, null, error)
        if (ipc == null) { error.classLoader = AntChannel::class.java.classLoader; throw IllegalStateException("no channel: ${error.keySet().joinToString { k -> "$k=${error.get(k)}" }}") }
        val ctor = AntChannel::class.java.declaredConstructors.first { it.parameterTypes.size == 1 }.apply { isAccessible = true }
        return ctor.newInstance(ipc) as AntChannel
    }

    private val handler = object : IAntChannelEventHandler {
        override fun onChannelDeath() { log("channel death"); channel = null }
        override fun onReceiveMessage(type: MessageFromAntType, p: AntMessageParcel) {
            val m: DataMessage = when (type) {
                MessageFromAntType.BROADCAST_DATA -> BroadcastDataMessage(p)
                MessageFromAntType.ACKNOWLEDGED_DATA -> AcknowledgedDataMessage(p)
                else -> return
            }
            val ext = m.extendedData
            val id = if (ext != null && ext.hasChannelId()) ext.channelId else null
            val key = "${id?.deviceNumber}/${id?.deviceType}/${id?.transmissionType}"
            if (id != null) FindSensors.heardAnt(id.deviceNumber, id.deviceType, if (ext != null && ext.hasRssi()) ext.rssi.rssiValue else 0)
            // Only our own derailleur: the scan also hears those of riders passing by.
            if (id?.deviceType == SHIFTING && id.deviceNumber == DERAILLEUR && setup.wantsAxs(bike)) gearFrom(m.payload)
            // A derailleur's pages whenever they change (gears and battery can be read from the log); anything else once a minute.
            if (!scanLog.say(key, id?.deviceType ?: -1, m.payload, android.os.SystemClock.elapsedRealtime())) return
            val hex = m.payload.joinToString("") { "%02x".format(it) }
            Recorder.rec("ant dev=$key rssi=${if (ext != null && ext.hasRssi()) ext.rssi.rssiValue else 0} $hex")
        }
    }
}
