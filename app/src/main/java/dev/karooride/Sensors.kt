package dev.karooride

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.util.UUID

/**
 * The kinds of Bluetooth sensor the app keeps a link to, with the ones Setup.kt names for each ([setup]). A role without
 * a device is never looked for and shows as absent.
 *
 * A power meter with a known ANT+ number is read over ANT+ alone when [RideSetup.powerOver] says so ([AntPower],
 * [Sensors.antReading]): nothing here scans for it, connects to it or reads its battery over Bluetooth. Reading the same
 * pedals over both radios at once did not help against their dropouts (about a minute, on both radios together).
 */
enum class Role(val label: String, val staleMs: Long) {
    HR("Heart rate", 15_000),
    // Whichever bike is being ridden. Pedals advertise once they have been moved, and moving a bike out of the way
    // is enough: until the bike is settled every one of these that is awake gets a link ([Sensors], "Power meters").
    // The trainer is not among them: it is mains-powered and always advertising, so it would take the power link
    // before a real bike's pedals woke up.
    POWER("Power", 15_000),
    SHIFT("SRAM AXS", 0),   // battery only; gears come over ANT+
    RADAR("Radar", 15_000);
    val devices: List<Known> get() = when (this) {
        HR -> listOfNotNull(setup.heartStrap)
        POWER -> setup.powerMeters
        SHIFT -> listOfNotNull(setup.axs?.takeIf { it.ble != null })
        RADAR -> listOfNotNull(setup.radar)
    }
}

/**
 * Android refuses an app's scans once it has started five within 30 s: silently (no error, no results), and every
 * scan the app has. [Sensors] asks here before each start and so never starts more than [max] in [windowMs], which
 * leaves room for the one start per 30 s that [Di2Ble] allows itself.
 */
class ScanBudget(private val max: Int = 3, private val windowMs: Long = 30_000) {
    private val starts = ArrayDeque<Long>()
    fun mayStart(now: Long): Boolean {
        while (starts.isNotEmpty() && (now - starts.first() >= windowMs || starts.first() > now)) starts.removeFirst()
        return starts.size < max
    }
    fun started(now: Long) { starts.addLast(now) }
}

/**
 * Keeps a GATT link to each [Role]: scans, connects on sight, subscribes, reads the battery, and reconnects
 * after a drop or when a link goes quiet. Every notification is written to the [Recorder] as raw bytes.
 * All callbacks are hopped onto the main thread.
 *
 * Power meters: with several bikes in one place more than one meter can be awake at once. Until the bike is settled
 * every known power meter that advertises is linked, not only the first. One is the role's link (`links[POWER]`, the
 * [PowerSource]): its frames are the ride's power, logged as `power`, `ble POWER`, `bat POWER`. The others are [spares],
 * logged as `power2 <address> …`, which the log's readers ignore. All of them feed [BikeChooser] with their crank counts
 * and power. Once a bike is settled its meter is the role's link and the others are closed; from then on only the
 * settled bike's sensors are searched for.
 * When the source moves from one meter to another the log says so as a POWER link that ends (`state=0 status=-4`) and
 * begins again with the other address (`connecting`, `state=2`), so a reader needs no special case.
 * Links at once, at most: strap, two power meters, the SRAM derailleur, and the radar or the Di2 (never both while
 * the Di2 link is for standing only): five. The Karoo 3 held five; six (Di2 in ride mode, before the bike is settled)
 * is untried.
 */
@SuppressLint("MissingPermission")
class Sensors(private val ctx: Context, private val clock: () -> Long = System::currentTimeMillis, private val pedalsOver: PedalRadio = setup.powerOver, private val onData: (Role, UUID, ByteArray) -> Unit) {
    companion object { const val FILTERED_SCAN = true
        /**
         * An attempt with no answer from the stack is given up after this long. It has to be longer than Android's own
         * 30 s for a direct connection: the stack's answer (`status=255`) comes 30.02 to 30.04 s after the request. With
         * 30 s here the attempt counted as "the stack does not answer", and the sensor was not asked for again for 30 s.
         */
        const val GIVE_UP_MS = 35_000L
        /** A failure that comes this long after the request is the stack's own time running out: the sensor was not heard. Sooner, it is a refusal. */
        const val NOT_HEARD_MS = 20_000L
        /** A lost sensor is asked for directly for this long; then again from the next [nudge]. */
        const val DIRECT_MS = 120_000L
        /** Wanted again after it was given up for standing, the radar has this long to link before it counts as lost (it usually takes about 3 s). */
        const val RADAR_BACK_MS = 20_000L
    }
    private val main = Handler(Looper.getMainLooper())
    private val adapter = (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
    private val links = HashMap<Role, Link>()
    /** Power meters linked beside the role's own, by address: only while the bike is not settled. */
    private val spares = LinkedHashMap<String, Link>()
    private val source = PowerSource()
    /** Called on the main thread when the ride's power begins to come from another meter than before. */
    var onPowerSource: (() -> Unit)? = null
    private fun all(): List<Link> = links.values + spares.values
    /** Whether the Bluetooth stack still answers, and the last resorts when it does not ([BleHealth]). Di2Ble reports to it too. */
    val health = BleHealth()
    private val cadence = ScanCadence()
    private val backoff = ConnectBackoff()
    /**
     * Every BluetoothGatt this class has closed, for five minutes after: closed again every ten seconds. `close()` on
     * a connection the stack has not registered yet does nothing (Android 12): attempts given up after 30 s came alive
     * up to seven minutes later and delivered heart rate beside the live link.
     */
    private val graveyard = ArrayList<Pair<Long, BluetoothGatt>>()
    private val staleStrikes = HashMap<Role, Int>()
    private var radarSeenSaidAt = 0L
    private var lastTickAt = 0L
    private var restarting = false
    /** The Bluetooth adapter was switched off and on as the last resort and is on again: whatever else hangs on it (the ANT radio service) starts afresh. Main thread. */
    var onAdapterRestart: (() -> Unit)? = null
    /** Everything was closed to let the stack recover: Di2Ble lets go too. Main thread. */
    var onRecover: (() -> Unit)? = null
    /** Read over ANT+ alone ([RideSetup.powerOver]): Bluetooth has nothing to do with it, not even a scan filter with its address. */
    private fun antOnly(k: Known) = k.ant != 0 && (pedalsOver == PedalRadio.ANT || k.ble == null)
    /** The devices Bluetooth is for: what is scanned for and connected to. */
    private val byAddress = Role.values().flatMap { r -> r.devices.filter { !antOnly(it) }.map { it.address to r } }.toMap()
    private val known = Role.values().flatMap { it.devices }.associateBy { it.address }
    /** Decides the bike from the sensors: one that is merely awake names it for now, cranks that turn settle it. */
    val chooser = BikeChooser()
    /** The bike in use; null until a sensor that is tied to a bike connects. */
    val bike: String? get() = chooser.bike ?: setup.onlyBike
    /** Called on the main thread whenever [bike] changes or becomes settled. */
    var onBike: ((String?, Boolean) -> Unit)? = null
    private fun bikeChanged(from: String, how: String) {
        // `bike` is what the log's readers take as the ride's bike, so it is only written once the cranks have turned;
        // a sensor that is merely awake is logged as a guess.
        Recorder.rec("${if (chooser.settled) "bike" else "bikeguess"} ${chooser.bike} (from $from, $how${if (chooser.settled && chooser.alsoTurning.isNotEmpty()) "; also turning: ${chooser.alsoTurning}" else ""})")
        if (chooser.settled) {
            // Its power meter, if it has one here, is the ride's from now on, whichever was heard first.
            if (source.settle(all().firstOrNull { it.role == Role.POWER && known[it.device.address]?.bike == chooser.bike }?.device?.address
                    ?: pedals.entries.firstOrNull { it.value.heard && it.key.bike == chooser.bike }?.key?.address)) { if (pedals.isEmpty()) applySource("settled") else antSource() }
            // Over ANT+: the other pedal sets' channels are closed in a moment ([onBike], AntDebug); nothing more of theirs counts.
            for ((k, p) in pedals) if (k.bike != chooser.bike && p.heard) { p.heard = false; source.unlinked(k.address) }
            // The other bikes' own sensors (derailleur, pedals) are of no further use: let go of them.
            // (The spares first: the role's own link going must not hand the source to a meter that is about to go too.)
            for (l in spares.values + links.values) if (!wanted(l.role, l.device.address)) { l.rec("state=0 status=-2 other-bike"); l.close(); forget(l) }
        }
        try { onBike?.invoke(chooser.bike, chooser.settled) } catch (e: Exception) { Recorder.rec("err onBike $e") }
    }
    /** A sensor fitted to one bike is only of interest while that bike is, or may be, the one ridden. */
    private fun wanted(role: Role, address: String): Boolean { if (role == Role.RADAR && !radarWanted) return false; val b = known[address]?.bike; return b == null || !chooser.settled || b == chooser.bike }
    /**
     * The radar is connected only while an outdoor ride is under way ([RadarLinkPolicy]); otherwise it is neither
     * searched for nor connected, so a Karoo that is merely awake never wakes a radar on a parked bike.
     */
    var radarWanted = false; private set
    private var radarClosingAt = 0L
    fun wantRadar() { if (!radarWanted) radarWantedAt = clock(); radarWanted = true; radarClosingAt = 0L; rescan = true; urgentUntil = clock() + 30_000; cadence.urgent(clock()) }
    /**
     * The radar has been linked on this ride (since the bike was last forgotten: a ride ended, the Karoo slept). With
     * that, wanted and not linked is a radar that has gone ([status], `lost`): its battery, a fall, the stack. Given up
     * on purpose (standing five minutes, the ride's end, sleep) it is not wanted, and that is no loss.
     */
    private var radarUpThisRide = false
    private var radarWantedAt = 0L
    private var rescan = false           // the set of wanted sensors changed: the running scan's filter is out of date
    private var urgentUntil = clock() + 30_000         // scan flat out until then: the app has just started, or the rider is rolling and the radar is not up yet
    /** Gives the radar up: the light off first, then the link, so that nothing of ours is left flashing. */
    fun releaseRadar(why: String) {
        radarWanted = false
        val l = links[Role.RADAR] ?: return
        if (l.connected && radarSession != 0 && l.write(RADAR_CONTROL, LightMode.OFF.command)) { Recorder.rec("light OFF $why"); radarClosingAt = clock() + 1500 }
        else closeRadar()
        radarSession = 0
    }
    private fun closeRadar() { radarClosingAt = 0L; val l = links[Role.RADAR] ?: return; Recorder.rec("ble RADAR state=0 status=-3 released"); l.close(); links.remove(Role.RADAR); radarSession = 0 }
    /** True while the radar is connected or on its way out: sleep waits a moment for the light-off to be sent. */
    val radarLinked get() = links[Role.RADAR]?.connected == true
    private fun wanted(role: Role) = role.devices.any { wanted(role, it.address) }
    /**
     * The cranks of [bike] have turned [revolutions] times in all, says a sensor that is not one of the Bluetooth
     * links here (the trainer, over ANT+: [Trainer]). The same evidence as a power meter's crank count; no power is
     * asked for with it ([BikeChooser.LOAD_W] tells a pedalled bike from a pushed one, and a trainer is not pushed about:
     * an easy spin below it must still put the ride on the trainer).
     */
    fun pedalled(bike: String, from: String, now: Long, revolutions: Int) { if (chooser.cranks(bike, now, revolutions)) bikeChanged(from, "pedalling") }
    // --- Pedals over ANT+ ([RideSetup.powerOver]). The channels are [AntPower]'s; what they hear arrives here (main thread)
    // --- and is treated as the Bluetooth links' frames are: evidence for the bike ([BikeChooser]: four revolutions
    // --- in 15 s with 50 W on one reading), and one pedal set at a time as the ride's power ([PowerSource]).
    private class Pedal { var heard = false; var lastAt = 0L; val cranks = AntCranks(); var battery: AntBattery? = null; var batterySaidAt = 0L }
    private val byAnt = Role.POWER.devices.filter { it.ant != 0 }.associateBy { it.ant }
    private val pedals = LinkedHashMap<Known, Pedal>()
    private fun pedal(number: Int): Pair<Known, Pedal>? { val k = byAnt[number]?.takeIf { antOnly(it) } ?: return null; return k to pedals.getOrPut(k) { Pedal() } }
    private var lastAntSource: String? = null
    /**
     * The source may have changed. The engine is told only when the ride's power now comes from another pedal set than
     * before ([onPowerSource]: its windows begin again): not for the first one, and not for the same set going silent
     * and coming back, which is a dropout and leaves the ride's numbers alone (as a Bluetooth link lost and found did).
     */
    private fun antSource() {
        val now = source.source ?: return
        known[now]?.let { names[Role.POWER] = it.name }
        val moved = lastAntSource != null && lastAntSource != now
        lastAntSource = now
        if (moved) try { onPowerSource?.invoke() } catch (e: Exception) { Recorder.rec("err onPowerSource $e") }
    }
    /** The pedal set whose measurements are the ride's, if it is one heard over ANT+. */
    private fun antSourcePedal(): Pair<Known, Pedal>? = source.source?.let { a -> pedals.entries.firstOrNull { it.key.address == a } }?.let { it.key to it.value }

    /** Pedal set [number] is on the air: awake, which names the bike for now, as a Bluetooth link coming up does. */
    fun antHeard(number: Int) {
        val (k, p) = pedal(number) ?: return
        if (chooser.settled && k.bike != chooser.bike) return
        p.heard = true; everConnected.add(Role.POWER)
        if (k.bike != null && chooser.heard(k.bike)) bikeChanged(k.name, "awake")
        if (source.linked(k.address)) antSource()
    }
    /** Its channel hears it no more (asleep, out of range, or stopped). */
    fun antLost(number: Int) {
        val (k, p) = pedal(number) ?: return
        p.heard = false
        if (source.unlinked(k.address)) antSource()
    }
    /**
     * One measurement of pedal set [number]. Returns whether it is the ride's power (the one source of [PowerSource]);
     * a measurement of another set that is awake before the bike is settled is evidence for the bike and nothing else.
     */
    fun antReading(number: Int, now: Long, r: AntPowerReading): Boolean {
        val (k, p) = pedal(number) ?: return false
        if (chooser.settled && k.bike != chooser.bike) return false
        if (!p.heard) antHeard(number)
        p.lastAt = now
        val revs = if (r.cadence >= 0) p.cranks.count(now, r.cadence) else null
        if (k.bike != null && revs != null && chooser.cranks(k.bike, now, revs, r.watts)) bikeChanged(k.name, "pedalling ${r.watts} W")
        if (chooser.settled && k.bike != chooser.bike) return false           // the choice just made was the other bike
        if (source.frame(k.address, now, r.watts, revs)) antSource()
        return source.source == k.address
    }
    /** A battery page: kept for the page, and written when it is the first, when the status changes, and every ten minutes (as the Bluetooth level was read). */
    fun antBattery(number: Int, b: AntBattery) {
        val (k, p) = pedal(number) ?: return
        val now = clock()
        if (p.battery?.status != b.status || now - p.batterySaidAt >= 600_000) { p.batterySaidAt = now; Recorder.rec("bat POWER ${b.text()} dev=${k.ant}") }
        p.battery = b
    }
    /** The ride's pedal set gave a measurement in the last [AntOnly.LIVE_MS]. */
    fun antLive(now: Long = clock()) = antSourcePedal()?.let { now - it.second.lastAt <= AntOnly.LIVE_MS } == true

    /** The ride is over: the next one works out its bike afresh. */
    fun forgetBike() {
        chooser.reset(); source.unsettle(); cadence.urgent(clock()); radarUpThisRide = false
        // Every bike's sensors are of interest again, and a scan that is running was started with only the last bike's in its filter.
        rescan = true
        try { onBike?.invoke(null, false) } catch (e: Exception) {}
    }

    /** Counts the radar's connections that are ready to be written to; 0 while it is not connected. */
    var radarSession = 0; private set
    private var radarSessions = 0
    val RADAR_CONTROL: UUID get() = garmin("6a4e2f11")
    val RADAR_LIGHT_STATE: UUID get() = garmin("6a4e2f14")
    /** Sets the tail light (`06 09 01 TT` on 6a4e2f11; docs/varia-rearvue-820.md, "Lamp"). True if the write was queued. */
    fun writeLight(mode: LightMode): Boolean { val l = links[Role.RADAR] ?: return false; return radarSession != 0 && l.write(RADAR_CONTROL, mode.command) }
    private var scanning = false
    private val budget = ScanBudget()
    /** Scans started so far. */
    var scans = 0; private set
    private val everConnected = HashSet<Role>()
    /**
     * A hard search has run its five minutes in this run. Not "the search is slow just now" ([ScanCadence.slow]): every
     * hard search that follows (the ride beginning, any link lost) would make a strap that is not worn "lost" again,
     * the red name in the bar, for five minutes each time.
     */
    private var searchedOnce = false
    private var scanStartedAt = 0L
    private val names = HashMap<Role, String>()

    private fun short(u: String) = UUID.fromString("0000$u-0000-1000-8000-00805f9b34fb")
    private fun garmin(u: String) = UUID.fromString("$u-667b-11e3-949a-0800200c9a66")
    private fun sram(u: String) = UUID.fromString("$u-90aa-4c7c-b036-1e01fb8eb7ee")
    private val CCCD = short("2902")
    private val BATTERY = short("2a19")
    val HR_MEASUREMENT: UUID = short("2a37")
    val POWER_MEASUREMENT: UUID = short("2a63")
    val RADAR_V2: UUID = garmin("6a4e3204")

    /** Characteristics to subscribe, in order. The radar order matters: see docs/varia-rearvue-820.md, "Getting the V2 stream". */
    private fun subscriptions(role: Role): List<UUID> = when (role) {
        Role.HR -> listOf(HR_MEASUREMENT, BATTERY)
        Role.POWER -> listOf(POWER_MEASUREMENT, BATTERY)
        Role.SHIFT -> listOf(BATTERY, sram("d905000b"), sram("d9050054"))
        Role.RADAR -> listOf(garmin("6a4e2f11"), garmin("6a4e2811"), BATTERY, RADAR_V2, garmin("6a4e2f14"))
    }

    private inner class Link(val role: Role, val device: BluetoothDevice) : BluetoothGattCallback() {
        var gatt: BluetoothGatt? = null
        var connected = false
        /** A power meter linked beside the role's own: its lines are `power2 <address> …`, and nothing of it reaches the ride. */
        var spare = false
        /** The measurement before the last one (power meters): what a crank count is measured from when this becomes the source. */
        var lastFrame: ByteArray? = null
        var lastFrameAt = 0L
        fun rec(what: String) = Recorder.rec(if (spare) "power2 ${device.address} $what" else "ble ${role.name} $what")
        private fun recBattery(b: Int) = Recorder.rec(if (spare) "power2 ${device.address} bat $b" else "bat ${role.name} $b")
        private val mine get() = links[role] === this || spares[device.address] === this
        var battery: Int? = null
        var lastDataAt = 0L
        var connectedAt = 0L
        val createdAt = clock()
        /** Closed here. Whatever still arrives for it comes from a connection the stack made after that, and ends it. */
        var closed = false; private set
        private var lateSaid = false
        private var dataSaid = false
        /** How long this link may be silent: the role's time, doubled for every link before it that was closed as silent soon after it came up (until one has held five minutes). */
        val staleMs get() = role.staleMs shl (staleStrikes[role] ?: 0).coerceAtMost(3)
        private fun late(g: BluetoothGatt, what: String): Boolean {
            if (!closed) return false
            if (!lateSaid) { lateSaid = true; rec("late $what after close: closed again") }
            try { g.disconnect(); g.close() } catch (e: Exception) {}
            return true
        }
        private val queue = ArrayDeque<() -> Boolean>()

        fun connect() {
            rec(if (spare) "connecting" else "connecting ${device.address}")
            try { gatt = device.connectGatt(ctx, false, this, BluetoothDevice.TRANSPORT_LE) } catch (e: Exception) { Recorder.rec("err connect ${role.name} $e") }
            if (gatt == null) { rec("connect refused by Android"); health.failed(clock()) }
        }
        fun close() {
            closed = true
            gatt?.let { g -> try { g.disconnect(); g.close() } catch (e: Exception) {}; graveyard.add(clock() to g) }
            gatt = null; connected = false
        }
        /** True while a read or descriptor write is in flight; GATT allows one at a time. */
        private var busy = false
        private fun pump() { if (busy) return; while (true) { val op = queue.removeFirstOrNull() ?: return; if (try { op() } catch (e: Exception) { false }) { busy = true; return } } }

        /** Queues a write with response; the result is logged as `ble <ROLE> write <uuid> status=`. Main thread. */
        fun write(uuid: UUID, value: ByteArray): Boolean {
            val g = gatt ?: return false
            val c = g.services.firstNotNullOfOrNull { it.getCharacteristic(uuid) } ?: return false
            queue.add { c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT; c.value = value; g.writeCharacteristic(c) }; pump()
            return true
        }
        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) { main.post {
            if (late(g, "write")) return@post
            rec("write ${c.uuid.toString().substring(0, 8)} status=$status"); busy = false; pump()
        } }

        fun readBattery() = main.post {
            val g = gatt ?: return@post
            val c = g.services.firstNotNullOfOrNull { it.getCharacteristic(BATTERY) } ?: return@post
            queue.add { g.readCharacteristic(c) }; pump()
        }

        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, state: Int) { main.post {
            if (late(g, "state=$state status=$status")) return@post
            rec("state=$state status=$status")
            // Refused before it was ever up (62, 133: not listening just then): again in a moment, not at once and for ever.
            // Failed after the stack had listened for its whole 30 s (255 on this Karoo): the sensor is not on the air, nothing
            // refused anything, and the next request may follow at once (one per 30 s is no flood).
            if (state == BluetoothProfile.STATE_DISCONNECTED && !connected && status != 0 && clock() - createdAt < NOT_HEARD_MS) backoff.refused(device.address, clock())
            if (state == BluetoothProfile.STATE_CONNECTED) { known[device.address]?.let { k -> if (!spare) names[role] = k.name; if (k.bike != null && chooser.heard(k.bike)) bikeChanged(k.name, "awake") }
                everConnected.add(role); connected = true; connectedAt = clock(); lastDataAt = connectedAt; g.discoverServices()
                if (role == Role.RADAR && radarWanted) radarUpThisRide = true }
            if (state == BluetoothProfile.STATE_DISCONNECTED) { try { g.close() } catch (e: Exception) {}; if (mine) { forget(this); if (role == Role.RADAR) radarSession = 0 } }
        } }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) { main.post {
            if (late(g, "services")) return@post
            queue.clear(); busy = false
            val all = g.services.flatMap { it.characteristics }
            all.firstOrNull { it.uuid == BATTERY }?.let { c -> queue.add { g.readCharacteristic(c) } }
            for (u in subscriptions(role)) {
                val c = all.firstOrNull { it.uuid == u } ?: continue
                queue.add {
                    g.setCharacteristicNotification(c, true)
                    val d = c.getDescriptor(CCCD) ?: return@add false
                    d.value = if (c.properties and 0x10 != 0) BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE else BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
                    g.writeDescriptor(d)
                }
            }
            pump()
        } }

        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) { val v = c.value?.clone(); main.post {
            if (late(g, "read")) return@post
            if (c.uuid == BATTERY && status == 0 && v != null && v.isNotEmpty()) { battery = v[0].toInt() and 0xff; recBattery(battery!!) }
            else if (c.uuid != BATTERY) Recorder.rec("${role.name.lowercase()} read ${c.uuid.toString().substring(4, 8)} status=$status ${v?.hex()}")
            busy = false
            pump()
        } }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) { main.post {
            if (late(g, "sub")) return@post
            rec("sub ${d.characteristic.uuid.toString().substring(0, 8)} status=$status"); busy = false; pump()
            // The light is commanded on 6a4e2f11, and only once its indications are on.
            if (role == Role.RADAR && status == 0 && d.characteristic.uuid == RADAR_CONTROL && links[role] === this && radarWanted) radarSession = ++radarSessions
        } }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) { val v = c.value?.clone() ?: return; val u = c.uuid; main.post {
            if (late(g, "data")) return@post
            lastDataAt = clock(); health.data(lastDataAt)
            if (!dataSaid) { dataSaid = true; backoff.good(device.address) }
            if (u == BATTERY) { if (v.isNotEmpty()) { val b = v[0].toInt() and 0xff; if (b != battery) recBattery(b); battery = b }; return@post }
            if (role == Role.POWER && u == POWER_MEASUREMENT && mine) powerFrame(this, lastDataAt, v)
            if (spare) { Recorder.rec("power2 ${device.address} ${u.toString().substring(4, 8)} ${v.hex()}"); if (u == POWER_MEASUREMENT) { lastFrame = v; lastFrameAt = lastDataAt }; return@post }
            // Idle radar heartbeats (2 bytes, ~7 Hz) are counted, not logged.
            if (!(u == RADAR_V2 && v.size == 2)) Recorder.rec("${role.name.lowercase()} ${u.toString().substring(4, 8)} ${v.hex()}")
            if (role == Role.POWER && u == POWER_MEASUREMENT) { lastFrame = v; lastFrameAt = lastDataAt }
            // The SRAM part only says "ff" (something changed) on each shift. The value is read back for the log, but it
            // differs at every read and looks encrypted (docs/sram-axs.md): the gear comes over ANT+.
            if (role == Role.SHIFT && c.properties and 0x02 != 0 && queue.size < 6) { queue.add { g.readCharacteristic(c) }; pump() }
            try { onData(role, u, v) } catch (e: Exception) { Recorder.rec("err onData $e") }
        } }
    }

    private val scanCallback = object : ScanCallback() {
        override fun onScanResult(type: Int, r: ScanResult) {
            val role = byAddress[r.device.address] ?: return
            val now = clock()
            // The radar while no ride is under way: not linked (RadarLinkPolicy), but that it is on and advertising is worth a line.
            if (role == Role.RADAR && !radarWanted) { if (now - radarSeenSaidAt > 300_000) { radarSeenSaidAt = now; Recorder.rec("ble RADAR advertising rssi=${r.rssi} (not linked: no ride under way)") }; return }
            if (!wanted(role, r.device.address) || health.resting(now) || !backoff.may(r.device.address, now)) return
            // The name shown (with the link's battery beside it) is the linked device's: another bike's pedals
            // advertising nearby must not rename it.
            val linked = links[role]
            if (linked == null || linked.device.address == r.device.address) r.scanRecord?.deviceName?.let { names[role] = it }
            if (linked == null) links[role] = Link(role, r.device).also { it.connect() }
            // Another power meter than the one that has the role's link, and the bike not yet settled: listen to it too.
            else if (role == Role.POWER && linked.device.address != r.device.address && r.device.address !in spares) spares[r.device.address] = Link(role, r.device).also { it.spare = true; it.connect() }
            if (role == Role.POWER && source.linked(r.device.address)) applySource("first")
        }
        // 2: the scan could not be registered: the stack did not answer within Android's 2 s, and the call blocked
        // this thread for those 2 s. Not again at once: [ScanCadence.failed].
        override fun onScanFailed(code: Int) { val now = clock(); scanning = false; cadence.failed(now); if (code == 2) health.failed(now); Recorder.rec("ble scan failed $code (${cadence.failures} in a row)") }
    }

    /** A link is gone (closed here, or dropped): out of the books, and if it was the power source another meter takes over. */
    private fun forget(l: Link) {
        if (links[l.role] === l) links.remove(l.role) else if (spares[l.device.address] === l) spares.remove(l.device.address) else return
        if (l.connected || l.connectedAt != 0L) cadence.urgent(clock())
        // A sensor that was linked and is still expected (the bike's power meter, the strap, the radar while wanted): back at once.
        if (l.connectedAt != 0L && !l.spare && l.role != Role.SHIFT && !closingAll && wanted(l.role, l.device.address)) {
            val now = clock()
            lost[l.role] = Lost(l.device, lost[l.role]?.since ?: now)
            recoverNow(now)
        }
        if (l.role == Role.POWER && source.unlinked(l.device.address)) applySource("link gone")
    }

    /**
     * Immediate recovery. A link can time out in mid-ride (status 8). When the only way back was a quarter-time scan
     * hearing an advertisement, power was gone for 66 s. So a sensor that was linked and is still expected is asked for
     * directly, by its address, the moment it is lost (Android then connects as soon as the sensor is heard). The scan
     * runs flat out for half a minute beside it, and for [DIRECT_MS] the request is made again whenever
     * [ConnectBackoff] allows (2 s … 30 s after a refusal, 30 s … after no answer: the rules that keep a sick stack from
     * being flooded). After that the ordinary search goes on, and [nudge] (a button, movement beginning) opens the
     * window again: pedals fall asleep at a long stop, and the ordinary search is only 20 s in every five minutes.
     */
    private class Lost(val device: BluetoothDevice, val since: Long, var saidAt: Long = 0L)
    private val lost = HashMap<Role, Lost>()
    private var directUntil = 0L
    private var closingAll = false
    private var nudgedAt = 0L
    private var wasMoving = false
    /** The bike is moving (RideService, every second): a sensor missing then is logged, and movement beginning searches at once. */
    var moving = false
    private fun recoverNow(now: Long) { directUntil = now + DIRECT_MS; urgentUntil = now + 30_000; rescan = true; cadence.urgent(now); direct(now) }
    private fun direct(now: Long) {
        if (now >= directUntil || health.resting(now)) return
        for ((role, l) in lost.toList()) {
            if (links[role] != null || !wanted(role, l.device.address) || !backoff.may(l.device.address, now)) continue
            links[role] = Link(role, l.device).also { it.connect() }
            if (role == Role.POWER && source.linked(l.device.address)) applySource("first")
        }
    }
    /** Something says the rider is about to ride (a button, the bike moving off): whatever was linked and is missing is asked for at once. */
    fun nudge(why: String) {
        val now = clock()
        if (now - nudgedAt < 20_000 || lost.none { (role, l) -> links[role]?.connected != true && wanted(role, l.device.address) }) return
        nudgedAt = now
        Recorder.rec("ble search now ($why): ${lost.keys.filter { links[it]?.connected != true }.joinToString(" ") { it.name }}")
        recoverNow(now)
    }

    /** One measurement of one power meter: evidence for the bike, and for which meter the ride's power comes from. Before it is logged or passed on. */
    private fun powerFrame(l: Link, now: Long, v: ByteArray) {
        val k = known[l.device.address]; val watts = powerWatts(v); val revs = crankRevolutions(v)
        if (k?.bike != null && revs != null && chooser.cranks(k.bike, now, revs, watts)) bikeChanged(k.name, "pedalling${if (watts >= 0) " $watts W" else ""}")
        if (links[l.role] !== l && spares[l.device.address] !== l) return       // closed by the choice just made
        if (source.frame(l.device.address, now, watts, revs)) applySource("pedalled")
    }

    /**
     * Makes the role's link the one [source] names. The meter that had it becomes a spare, the spare becomes the
     * role's link: said in the log as the POWER link ending and beginning again with the other address, with the
     * battery level that goes with it, so that the log's readers give every reading to the right device.
     */
    private fun applySource(why: String) {
        val now = links[Role.POWER]
        val next = source.source?.let { spares[it] }
        if (next == null) return                                                   // the role's link is the source already, or there is none
        if (now != null) {
            Recorder.rec("ble POWER state=0 status=-4 not-the-source")
            links.remove(Role.POWER); now.spare = true; spares[now.device.address] = now
            now.rec("connecting"); if (now.connected) now.rec("state=2 status=0 was-POWER")
        }
        spares.remove(next.device.address); next.spare = false; links[Role.POWER] = next
        Recorder.rec("ble POWER connecting ${next.device.address}")
        if (next.connected) { Recorder.rec("ble POWER state=2 status=0 source ($why)"); next.battery?.let { Recorder.rec("bat POWER $it") } }
        known[next.device.address]?.let { names[Role.POWER] = it.name }
        try { onPowerSource?.invoke() } catch (e: Exception) { Recorder.rec("err onPowerSource $e") }
        // Its last measurement first, if that was a moment ago: the crank count the next one is measured from, so that the first revolution counts.
        next.lastFrame?.takeIf { clock() - next.lastFrameAt < 3000 }?.let { f -> Recorder.rec("power 2a63 ${f.hex()}"); try { onData(Role.POWER, POWER_MEASUREMENT, f) } catch (e: Exception) { Recorder.rec("err onData $e") } }
    }

    /** A role still has something to be found: its link is not up; or, for the power meters before the bike is settled, any one of them is not. */
    private fun missing(role: Role): Boolean =
        if (role.devices.all { antOnly(it) }) false            // nothing of it is Bluetooth's to find
        else if (role == Role.POWER && !chooser.settled) role.devices.any { d -> !antOnly(d) && wanted(role, d.address) && all().none { it.device.address == d.address && it.connected } }
        else wanted(role) && links[role]?.connected != true

    private fun startScan() {
        val s = adapter?.bluetoothLeScanner ?: return
        try {
            scans++; budget.started(clock())
            // Flat out only for the half minute after the app starts or the radar is wanted; a quarter of the time otherwise
            // (and [ScanCadence] decides when at all). This controller filters nothing itself, so every advertisement in
            // range is work for the stack whatever the filter says.
            lowLatency = clock() < urgentUntil
            val mode = if (lowLatency) ScanSettings.SCAN_MODE_LOW_LATENCY else ScanSettings.SCAN_MODE_BALANCED
            // Filtered by address: Android suspends unfiltered scans whenever the screen is off. The radar is always in
            // it: when it is not wanted, hearing it is only noted (see the callback).
            val filters = if (FILTERED_SCAN) byAddress.filter { it.value == Role.RADAR || wanted(it.value, it.key) }.keys.map { android.bluetooth.le.ScanFilter.Builder().setDeviceAddress(it).build() } else null
            s.startScan(filters, ScanSettings.Builder().setScanMode(mode).build(), scanCallback)
            scanning = true; rescan = false; scanStartedAt = clock(); Recorder.rec("ble scan start${if (lowLatency) " fast" else ""}")
        } catch (e: Exception) { Recorder.rec("ble scan error $e") }
    }
    private fun stopScan() { try { adapter?.bluetoothLeScanner?.stopScan(scanCallback) } catch (e: Exception) {}; scanning = false }
    private var lowLatency = false

    /** Closes everything this class holds, the graves included. */
    private fun closeAll(why: String) {
        stopScan()
        closingAll = true
        for (l in spares.values + links.values) { l.rec("state=0 status=-5 $why"); l.close(); forget(l) }
        closingAll = false
        links.clear(); spares.clear(); radarSession = 0; radarClosingAt = 0L
        for ((_, g) in graveyard) try { g.disconnect(); g.close() } catch (e: Exception) {}
        try { onRecover?.invoke() } catch (e: Exception) { Recorder.rec("err onRecover $e") }
    }

    /**
     * The clock this class reads was set by [byMs] (RideService, [ClockWatch]): the time each link last gave data moves
     * with it. Otherwise a step forward reads as that many seconds of silence and every link is closed.
     */
    fun clockStepped(byMs: Long) { for (l in all()) { if (l.lastDataAt != 0L) l.lastDataAt += byMs }; if (lastTickAt != 0L) lastTickAt += byMs }

    private var ticks = 0
    /** Call once a second from the main thread. */
    fun tick() {
        ticks++
        val now = clock()
        if (adapter == null) return
        if (!adapter.isEnabled) { if (ticks % 10 == 1) { Recorder.rec("ble adapter off, enabling"); try { adapter.enable() } catch (e: Exception) {} }; scanning = false; return }
        if (restarting) { restarting = false; Recorder.rec("ble adapter on again"); cadence.urgent(now); cadence.retry(); try { onAdapterRestart?.invoke() } catch (e: Exception) { Recorder.rec("err onAdapterRestart $e") } }
        // Back from sleep, or the first second: whatever is missing is searched for in earnest.
        if (now - lastTickAt > 10_000) { cadence.urgent(now); if (lastTickAt != 0L && lost.isNotEmpty()) { directUntil = now + DIRECT_MS; urgentUntil = now + 30_000 } }
        lastTickAt = now
        if (cadence.slow(now)) searchedOnce = true
        // The graves: closed again, until they are five minutes old.
        if (ticks % 10 == 0 && graveyard.isNotEmpty()) { for ((_, g) in graveyard) try { g.close() } catch (e: Exception) {}; graveyard.removeAll { now - it.first > 300_000 } }
        when (health.tick(now)) {
            BleHealth.Act.RECOVER -> { Recorder.rec("ble recover: nothing can be registered and no link delivers: closing ${all().size} links, resting ${BleHealth.REST_MS / 1000} s"); closeAll("recovery"); cadence.urgent(now); cadence.retry() }
            BleHealth.Act.RESTART -> {
                Recorder.rec("ble adapter restart: closing and resting did not help")
                closeAll("adapter-restart"); restarting = true
                try { adapter.disable() } catch (e: Exception) { Recorder.rec("err adapter disable $e"); restarting = false }
                return
            }
            BleHealth.Act.NONE -> {}
        }
        if (health.resting(now)) return
        // What was linked and is missing: asked for again when it may be; said in the log when the bike moves without it; forgotten when it is back.
        if (moving && !wasMoving) nudge("moving")
        wasMoving = moving
        direct(now)
        for ((role, l) in lost.toList()) {
            if (links[role]?.connected == true) { if (l.saidAt != 0L) Recorder.rec("ble ${role.name} back after ${(now - l.since) / 1000} s"); lost.remove(role) }
            else if (!wanted(role, l.device.address)) lost.remove(role)
            else if (moving && now - l.since >= 10_000 && now - l.saidAt >= 30_000) { l.saidAt = now; Recorder.rec("ble ${role.name} missing ${(now - l.since) / 1000} s moving") }
        }
        // Android quietly throttles long scans; restart every 4 minutes while anything is missing.
        if (radarClosingAt != 0L && now >= radarClosingAt) closeRadar()
        if (!radarWanted && radarClosingAt == 0L && links[Role.RADAR] != null) closeRadar()      // a connection that completed after it was given up
        val missing = Role.values().any { missing(it) }
        // Never more starts than Android allows ([ScanBudget]): a scan that fails as soon as it starts, or a link that
        // comes and goes, would otherwise use them up within seconds and silence every scan of the app.
        // And only when [ScanCadence] says so: all the time while something was just lost or a ride begins, 20 s in
        // every five minutes for what has not been there for five minutes (a bike without a power meter).
        val want = missing && cadence.wanted(now)
        if (scanning && lowLatency && now - scanStartedAt > 30_000) rescan = true          // flat out is for half a minute
        if (want && (!scanning || rescan || now - scanStartedAt > 240_000) && budget.mayStart(now)) { stopScan(); startScan() }
        if (!want && scanning) { stopScan(); Recorder.rec(if (missing) "ble scan pause" else "ble scan stop, all connected") }
        if (scanning && now - scanStartedAt > 5_000) { cadence.ok(); health.worked(now) }
        for (link in all()) {
            val quiet = now - link.lastDataAt
            if (link.connected && link.staleMs > 0 && quiet > link.staleMs) {
                // Silent for too long: the link is made afresh. If the one before was closed the same way soon after it came
                // up, this is no fault of the link (a stack that has fallen behind delivers everything minutes late): the next
                // is given twice as long, up to two minutes, instead of a new connection every 24 s.
                staleStrikes[link.role] = if (now - link.connectedAt < 120_000) (staleStrikes[link.role] ?: 0) + 1 else 1
                link.rec("quiet ${quiet}ms, reconnecting"); link.rec("state=0 status=-1 closed-by-app"); link.close(); forget(link)
            }
            else if (!link.connected && now - link.createdAt > GIVE_UP_MS) {
                // No answer at all in 35 s ([GIVE_UP_MS]). The request is still with the stack and may yet be carried out (the grave sees to
                // that); the next one waits, so that they do not pile up.
                link.rec("connect timed out"); backoff.unanswered(link.device.address, now); health.failed(now); link.close(); forget(link)
            }
            if (link.connected && now - link.connectedAt > 300_000 && quiet < 5_000) staleStrikes.remove(link.role)
            if (link.role == Role.RADAR && links[Role.RADAR] !== link) radarSession = 0
            if (link.connected && ticks % 600 == 0) link.readBattery()
        }
    }

    fun status(values: Map<Role, String>): List<SensorStatus> = Role.values().filter { (it.devices.isEmpty() && it != Role.SHIFT) || it == Role.RADAR || wanted(it) }.map { r ->
        // Not in Setup.kt: shown as not there, never as lost.
        if (r.devices.isEmpty()) return@map SensorStatus(r.label, "", false, "", null, absent = true)
        if (r.devices.all { antOnly(it) }) {
            // Over ANT+ there is no link: it is there while it measures. The battery is a word (page 0x52), when one has come.
            val (k, p) = antSourcePedal() ?: (null to null)
            val live = antLive()
            return@map SensorStatus(r.label, k?.name ?: "", live, if (live) "${values[r] ?: ""} over ANT+".trim() else "", null,
                absent = !live && r !in everConnected && searchedOnce, batteryWord = p?.battery?.word)
        }
        val l = links[r]
        // Never there in this run, and the hard search is over: not on this bike, or not worn. Said quietly on the page.
        SensorStatus(r.label, names[r] ?: "", l?.connected == true, if (l?.connected == true) values[r] ?: "" else "", l?.battery,
            absent = l == null && r !in everConnected && searchedOnce,
            // Moving on after a long stop it is wanted again and takes a few seconds to link: not "lost" for those.
            lost = r == Role.RADAR && radarWanted && radarUpThisRide && l?.connected != true && clock() - radarWantedAt > RADAR_BACK_MS)
    }

    fun stop() { for (l in links.values) if (l.connected && l.role != Role.SHIFT && l.role != Role.RADAR) lost[l.role] = Lost(l.device, clock())      // asked for directly at the next wake
        stopScan(); all().forEach { it.close() }; links.clear(); spares.clear(); source.clear(); pedals.clear(); lastAntSource = null; radarSession = 0; radarClosingAt = 0L; radarWanted = false; backoff.clear()
        // After the sleep it is another outing: what was linked before it is searched for afresh, and what the search after the
        // wake does not find is not there ([status]: a strap worn on one ride and not on the next is no alarm).
        everConnected.clear(); searchedOnce = false; radarUpThisRide = false }
}
