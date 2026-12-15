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
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import java.util.UUID

/**
 * Shimano Di2 over Bluetooth LE: the rear derailleur at [Di2.ADDRESS] (measured on an RDR8150). The decisions (when a
 * link may exist, pairing, listening, reconnecting) are [Di2BleLogic]; this is the Bluetooth. What the derailleur
 * sends, and the sources: docs/shimano-di2.md.
 *
 * - Scans only while a link could be made, and connects by itself to the derailleur in Setup.kt and to no other.
 * - Pairs with it once, while the bike stands: `createBond()` on that one address. The derailleur's pairing is
 *   Just Works (Android's "consent" variant, no passkey). If Android asks for the consent, its own dialog is left
 *   to show and the rider taps Pair; an app cannot answer that itself (it takes BLUETOOTH_PRIVILEGED). A pairing
 *   request for any other device, or one nobody here started, is kept off the screen and not answered.
 * - Listens: indications of the D-Fly service (2ac2 hood buttons first, then 2ac1, 2ac0, 2ac3), logged raw
 *   (`di2ble ntf <id> <hex>`; the 2ac1 stream only where it changes); 2ac2 drives the hood-button table. It never
 *   writes to a Shimano characteristic and leaves E-TUBE's own service (18ff) alone, apart from one read of its four
 *   readable characteristics after the first pairing.
 * - While the bike stands it reads 2ac0 and 2ac3 every two seconds and logs `di2ble CHANGED <id> <old> -> <new>`
 *   when one differs: press a shift lever at a standstill and the log says what changes with it.
 * - Mode (kept across restarts): OFF = never connect, STANDING (default) = only while the bike stands, RIDE = also
 *   while riding. `am broadcast -a dev.karooride.DI2BLE --ez on false|true`, `--es mode off|standing|ride`,
 *   `--ez bond false|true` (never pair / allow pairing again after failures).
 */
@SuppressLint("MissingPermission")
object Di2Ble {
    /** A hood-button action ("honk" / "nextpage") decoded from 2ac2. Called on the main thread. */
    @Volatile var onSwitch: ((String) -> Unit)? = null
    /** The derailleur's two-byte notices on 2ac2: [NOTICE_FRONT_SHIFT_NEXT] and [NOTICE_END_OF_RANGE]. */
    @Volatile var onNotice: ((Int) -> Unit)? = null
    const val NOTICE_END_OF_RANGE = 3
    const val NOTICE_FRONT_SHIFT_NEXT = 4
    /** The gears as the derailleur's 2ac1 stream has them: (rear index from 0 at the biggest cog, cogs, front index from 0 at the small ring, rings). Main thread, four times a second while linked. */
    @Volatile var onGear: ((Int, Int, Int, Int) -> Unit)? = null
    /** The link is up and listened to (true) or gone (false). Main thread. */
    @Volatile var onLink: ((Boolean) -> Unit)? = null
    private val STREAM = shimano("2ac1")
    private val records = Di2BleRecords()
    private var linkSaid = false
    private var dflySeen = 0
    private var listenAt = 0L
    private fun link(up: Boolean) { if (up == linkSaid) return; linkSaid = up; if (!up) for (l in records.end()) log(l); try { onLink?.invoke(up) } catch (e: Throwable) {} }
    private fun sha8(v: ByteArray) = java.security.MessageDigest.getInstance("SHA-256").digest(v).take(4).joinToString("") { "%02x".format(it) }

    private const val SHIMANO_BASE = "-5348-494d-414e-4f5f424c4500"
    private const val BLUETOOTH_BASE = "-0000-1000-8000-00805f9b34fb"
    private fun shimano(u: String) = UUID.fromString("0000$u$SHIMANO_BASE")
    private fun short(u: String) = UUID.fromString("0000$u$BLUETOOTH_BASE")
    private val DFLY = shimano("2ac2")
    /** The D-Fly service's other indications and notifications, in the order they are subscribed once bonded. */
    private val LISTEN_BONDED = listOf(DFLY, shimano("2ac1"), shimano("2ac0"), shimano("2ac3"))
    /** Readable without a bond: looked at for changes while standing. */
    private val WATCHED = listOf(shimano("2ac0"), shimano("2ac3"))
    /** E-TUBE's service: readable only when bonded (status 137 without). Read once, never written, never subscribed. */
    private val PROTECTED_READS = listOf(shimano("2af4"), shimano("2af6"), shimano("2af7"), shimano("2af8"))
    private val BATTERY = short("2a19")
    private val CCCD = short("2902")
    const val SHIMANO_MANUFACTURER = 0x044A
    /** GATT statuses that mean "not without pairing": insufficient authentication, authorization, encryption; auth failed. */
    private val REFUSED = setOf(5, 8, 15, 137)
    /** After this many pairing requests nobody here asked for, nothing protected is touched any more in this app start. */
    private const val MAX_STRAY_PAIRING_REQUESTS = 2
    /** After this many failed pairings (over all app starts) no more are tried until `--ez bond true`. */
    private const val MAX_BOND_FAILURES = 3
    private const val OP_TIMEOUT_MS = 35_000L
    private const val NTF_PER_10S = 40

    private fun log(s: String) { android.util.Log.i("RideDi2Ble", s); Recorder.rec("di2ble $s") }
    /** Short name of a characteristic for the log: the 16-bit part, or the whole UUID when it is on neither known base. */
    private fun id(u: UUID): String { val s = u.toString(); return if (s.endsWith(SHIMANO_BASE) || s.endsWith(BLUETOOTH_BASE)) s.substring(4, 8) else s }
    private fun hex(v: ByteArray?) = v?.joinToString("") { "%02x".format(it) } ?: ""

    val logic = Di2BleLogic()
    private val main = Handler(Looper.getMainLooper())
    private var ctx: Context? = null
    private var adapter: android.bluetooth.BluetoothAdapter? = null
    private var scanning = false
    private var scanStartedAt = 0L
    private var lastTickAt = 0L
    private val seen = HashSet<String>()
    private var gatt: BluetoothGatt? = null
    private var receiver: BroadcastReceiver? = null
    private var strayPairingRequests = 0
    private var bondingByUs = false
    private var still = false
    private val refused = HashSet<UUID>()        // characteristics that wanted authentication: not touched again unbonded
    private val dfly = DflyBle()
    private val lastValue = HashMap<UUID, String>()     // per characteristic, on this link
    private val ntfCount = HashMap<UUID, IntArray>()    // per characteristic: [10 s window, lines logged, lines dropped]

    private fun prefs(c: Context) = c.getSharedPreferences("ride", Context.MODE_PRIVATE)
    private fun bonded(g: BluetoothGatt?) = try { g?.device?.bondState == BluetoothDevice.BOND_BONDED } catch (e: Throwable) { false }
    /** Pairing is for the derailleur in Setup.kt only, and not after it has failed repeatedly or been switched off. */
    private fun mayBond(g: BluetoothGatt?): Boolean { val c = ctx ?: return false
        return g?.device?.address == Di2.ADDRESS && prefs(c).getBoolean("di2ble.bond", true) && prefs(c).getInt("di2ble.bondFailures", 0) < MAX_BOND_FAILURES }

    fun start(context: Context) {
        val address = Di2.ADDRESS ?: return          // no Di2 in Setup.kt: [tick] has no context and does nothing
        ctx = context.applicationContext
        adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
        logic.mode = try { Di2BleLogic.Mode.valueOf(prefs(context).getString("di2ble.mode", null) ?: "") } catch (e: Exception) { setup.di2?.mode ?: Di2BleLogic.Mode.OFF }
        logic.pinned = Di2.ADDRESS
        if (receiver == null) try {
            val r = object : BroadcastReceiver() { override fun onReceive(c: Context, i: Intent) {
                val d = i.getParcelableExtra<BluetoothDevice>(BluetoothDevice.EXTRA_DEVICE) ?: return
                if (d.address != Di2.ADDRESS && d.address != gatt?.device?.address) return
                if (i.action == BluetoothDevice.ACTION_PAIRING_REQUEST) {
                    val variant = i.getIntExtra(BluetoothDevice.EXTRA_PAIRING_VARIANT, -1)
                    if (d.address == Di2.ADDRESS && bondingByUs && still) {
                        // Ours, asked for while standing: Android's own dialog (or its notification) is the only thing that can say yes.
                        log("pairing-request ${d.address} variant=$variant: left to Android's dialog, TAP PAIR on the Karoo")
                    } else {
                        strayPairingRequests++
                        log("pairing-request ${d.address} variant=$variant n=$strayPairingRequests (not asked for here: not answered, kept off the screen)")
                        if (isOrderedBroadcast) abortBroadcast()
                    }
                } else {
                    val state = i.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1)
                    log("bond-state ${d.address} $state" + when (state) { BluetoothDevice.BOND_BONDED -> " BONDED"; BluetoothDevice.BOND_BONDING -> " pairing"; else -> " none" })
                    if (bondingByUs && state != BluetoothDevice.BOND_BONDING) {
                        bondingByUs = false
                        val p = prefs(c)
                        if (state == BluetoothDevice.BOND_BONDED) p.edit().putInt("di2ble.bondFailures", 0).apply()
                        else p.edit().putInt("di2ble.bondFailures", p.getInt("di2ble.bondFailures", 0) + 1).apply()
                        main.post { logic.onBondResult() }
                    }
                }
            } }
            context.applicationContext.registerReceiver(r, IntentFilter(BluetoothDevice.ACTION_PAIRING_REQUEST).apply { addAction(BluetoothDevice.ACTION_BOND_STATE_CHANGED); priority = IntentFilter.SYSTEM_HIGH_PRIORITY - 1 })
            receiver = r
        } catch (e: Throwable) { log("receiver error $e") }
        val bond = try { adapter?.getRemoteDevice(address)?.bondState } catch (e: Throwable) { null }
        log("start mode=${logic.mode} address=${Di2.ADDRESS} bonded=${bond == BluetoothDevice.BOND_BONDED} bond-failures=${prefs(context).getInt("di2ble.bondFailures", 0)}")
    }

    private var shimanoHeard = 0
    /** Whether the stack still answers: shared with [Sensors] (set by RideService). */
    @Volatile var health: BleHealth? = null
    /** When this scan runs at all: without pause for five minutes after a start, a wake or a lost link, then 20 s in every five minutes ([ScanCadence]). */
    private val cadence = ScanCadence()
    /** Connections let go of here, closed again for five minutes: see [Sensors]' graveyard. */
    private val graveyard = ArrayList<Pair<Long, BluetoothGatt>>()
    private var ticks = 0
    private fun startScan(now: Long) {
        val scanner = adapter?.bluetoothLeScanner ?: return
        if (scanning) return
        try {
            // Filtered to the one address there is to find. Without a filter every advertisement of every phone and car on
            // the road is handed to the app (500 and more senders in four minutes), on a controller that filters nothing itself.
            val only = listOf(android.bluetooth.le.ScanFilter.Builder().setDeviceAddress(Di2.ADDRESS ?: return).build())
            scanner.startScan(only, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_BALANCED).build(), scanCb)
            scanning = true; scanStartedAt = now; shimanoHeard = 0
        } catch (e: Throwable) { log("scan error $e") }
    }
    private fun stopScan(now: Long = System.currentTimeMillis()) {
        if (!scanning) return
        try { adapter?.bluetoothLeScanner?.stopScan(scanCb) } catch (e: Throwable) {}
        scanning = false
        if (now - scanStartedAt > 3000 && shimanoHeard > 0) log("scan ${(now - scanStartedAt) / 1000} s, derailleur heard $shimanoHeard times")
    }

    /**
     * A ride begins (ten seconds of movement), or goes on after a long stop: the derailleur is searched for in earnest
     * again, as [Sensors] searches for its own from that moment ([Sensors.wantRadar]). It advertises only once a shift
     * lever has woken it, which on a ride is in the first minute; with the Karoo awake for more than five minutes before
     * that, the scan was down to 20 s in every five minutes when the first shift came.
     */
    fun rideBegins(now: Long) { cadence.urgent(now) }

    /** Asleep (or everything is closed to let the stack recover): no scan, no link. */
    fun stop() { stopScan(); drop("asleep"); logic.onDisconnected(System.currentTimeMillis()); cadence.retry(); for ((_, g) in graveyard) try { g.close() } catch (e: Throwable) {} }

    /** The kill switch and its two other positions. Kept across restarts. */
    fun setMode(context: Context, mode: Di2BleLogic.Mode, why: String) {
        prefs(context).edit().putString("di2ble.mode", mode.name).apply()
        if (logic.mode != mode) log("mode ${mode.name} ($why)")
        logic.mode = mode
    }
    /** Whether pairing may be tried at all; allowing it also forgets earlier failures. */
    fun setBondAllowed(context: Context, on: Boolean) { prefs(context).edit().putBoolean("di2ble.bond", on).putInt("di2ble.bondFailures", 0).apply(); log("pairing ${if (on) "allowed" else "not allowed"}") }

    /** Once a second from the ride loop, main thread. [standingStill]: not moving and not pedalling. */
    fun tick(now: Long, standingStill: Boolean, bike: String?) {
        if (ctx == null) return
        still = standingStill
        // Scan only while a link could be made from what it finds; long scans are quietly throttled, so restart them.
        ticks++
        if (now - lastTickAt > 10_000) cadence.urgent(now)          // the first second, or back from sleep
        lastTickAt = now
        if (ticks % 10 == 0 && graveyard.isNotEmpty()) { for ((_, g) in graveyard) try { g.close() } catch (e: Throwable) {}; graveyard.removeAll { now - it.first > 300_000 } }
        // Only on a bike that can have this derailleur: its own, or none known yet.
        val wantScan = adapter?.isEnabled == true && gatt == null && logic.mode != Di2BleLogic.Mode.OFF && setup.wantsDi2(bike) && (logic.mode == Di2BleLogic.Mode.RIDE || still) &&
            cadence.wanted(now) && health?.resting(now) != true
        if (!wantScan || now - scanStartedAt > 240_000) stopScan(now)
        // Android allows an app five scan starts in 30 s and then refuses all of them, the sensors' own scan included:
        // never more than one start here per 30 s, however the standing/moving flag flickers.
        if (wantScan && !scanning && now - scanStartedAt >= 30_000) startScan(now)
        if (scanning && now - scanStartedAt > 5_000) cadence.ok()
        if (busy && now - opStartedAt > OP_TIMEOUT_MS) { log("op timed out"); busy = false; pump() }
        for (act in logic.tick(now, still, bike, bonded(gatt), mayBond(gatt))) when (act) {
            is Di2BleLogic.Do.Connect -> connect(act.address)
            is Di2BleLogic.Do.Disconnect -> drop(act.why)
            Di2BleLogic.Do.Bond -> bond()
            Di2BleLogic.Do.Listen -> gatt?.let { listen(it) }
            Di2BleLogic.Do.Poll -> gatt?.let { g -> if (queue.isEmpty() && !busy) { for (u in WATCHED) find(g, u)?.let { c -> queue.add { g.readCharacteristic(c) } }; pump() } }
            Di2BleLogic.Do.Battery -> gatt?.let { g -> find(g, BATTERY)?.let { c -> queue.add { g.readCharacteristic(c) }; pump() } }
        }
    }

    private val scanCb = object : ScanCallback() {
        override fun onScanResult(type: Int, r: ScanResult) {
            val rec = r.scanRecord
            val name = rec?.deviceName ?: ""
            val looksShimano = r.device.address == Di2.ADDRESS || name.startsWith("RDR") || name.contains("SHIMANO", true) ||
                (rec?.manufacturerSpecificData?.indexOfKey(SHIMANO_MANUFACTURER) ?: -1) >= 0 ||
                rec?.serviceUuids?.any { it.uuid.toString().endsWith(SHIMANO_BASE) } == true
            if (!looksShimano) return
            main.post {
                shimanoHeard++
                if (seen.add(r.device.address)) log("adv ${r.device.address} name='${name.filter { it.isLetterOrDigit() || it == ' ' || it == '-' }.take(24)}' rssi=${r.rssi} connectable=${r.isConnectable}")
                if (r.isConnectable) logic.advert(System.currentTimeMillis(), r.device.address, r.rssi)
            }
        }
        // Not again at once: the try that failed blocked the ride loop for 2 s inside Android ([ScanCadence.failed]).
        override fun onScanFailed(code: Int) { main.post { val now = lastTickAt; scanning = false; cadence.failed(now); if (code == 2) health?.failed(now); log("scan failed $code (${cadence.failures} in a row)") } }
    }

    // ---- the link. Everything below runs on the main thread; GATT callbacks hop onto it. ----

    private val queue = ArrayDeque<() -> Boolean>()
    private var busy = false
    private var opStartedAt = 0L
    private fun pump() { if (busy) return; while (true) { val op = queue.removeFirstOrNull() ?: return; if (try { op() } catch (e: Throwable) { false }) { busy = true; opStartedAt = System.currentTimeMillis(); return } } }
    private fun find(g: BluetoothGatt, u: UUID) = g.services.firstNotNullOfOrNull { it.getCharacteristic(u) }

    private fun connect(address: String) {
        if (address != Di2.ADDRESS) { log("not connecting $address: not the derailleur in Setup.kt"); logic.onDisconnected(System.currentTimeMillis()); return }
        val device = try { adapter?.getRemoteDevice(address) } catch (e: Throwable) { null } ?: return
        log("connecting $address")
        queue.clear(); busy = false; lastValue.clear(); dfly.reset(); bondingByUs = false
        gatt = try { device.connectGatt(ctx, false, gattCb, BluetoothDevice.TRANSPORT_LE) } catch (e: Throwable) { log("connect error $e"); null }
        if (gatt == null) { health?.failed(System.currentTimeMillis()); logic.onDisconnected(System.currentTimeMillis()) }
    }

    /** Lets go of the link on our side. */
    private fun drop(why: String) {
        val g = gatt ?: return
        log("disconnecting ($why)")
        gatt = null; queue.clear(); busy = false; bondingByUs = false; link(false)
        try { g.disconnect() } catch (e: Throwable) {}
        main.postDelayed({ try { g.close() } catch (e: Throwable) {} }, 1500)
        // And again for a while: a close() before the stack has registered the connection does nothing, and the connection then comes up with nobody holding it.
        graveyard.add(lastTickAt to g); cadence.urgent(lastTickAt)
    }

    /** Pairing, started by us, with the one address, while standing. Just Works: no passkey exists to enter. */
    private fun bond() {
        val g = gatt ?: return
        if (g.device.address != Di2.ADDRESS || !still) { logic.onBondResult(); return }
        bondingByUs = true
        val started = try { g.device.createBond() } catch (e: Throwable) { log("createBond error $e"); false }
        log("pairing with ${g.device.address} started=$started (if the Karoo asks, tap Pair)")
        if (!started) { bondingByUs = false; logic.onBondResult() }
    }

    private fun queueSubscribe(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
        queue.add {
            val d = c.getDescriptor(CCCD) ?: return@add false
            g.setCharacteristicNotification(c, true)
            d.value = if (c.properties and 0x10 != 0) BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE else BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
            g.writeDescriptor(d)
        }
    }

    /**
     * Subscribe and read the baseline. Unbonded only 2ac2 is subscribed: that write is accepted without a bond, while
     * touching E-TUBE's service makes Android start a pairing nobody has asked for.
     */
    private fun listen(g: BluetoothGatt) {
        val isBonded = bonded(g)
        log("listen bonded=$isBonded")
        dflySeen = 0; listenAt = System.currentTimeMillis(); link(true)
        for (u in if (isBonded) LISTEN_BONDED else listOf(DFLY)) find(g, u)?.let { c -> if (c.properties and 0x30 != 0) queueSubscribe(g, c) }
        for (u in WATCHED) find(g, u)?.let { c -> queue.add { g.readCharacteristic(c) } }
        val c0 = ctx
        if (isBonded && c0 != null && !prefs(c0).getBoolean("di2ble.protectedRead", false)) {
            for (u in PROTECTED_READS) find(g, u)?.let { c -> queue.add { strayPairingRequests < MAX_STRAY_PAIRING_REQUESTS && u !in refused && g.readCharacteristic(c) } }
            queue.add { prefs(c0).edit().putBoolean("di2ble.protectedRead", true).apply(); false }
        }
        pump()
    }

    /** One value of one characteristic, read or notified: logged when it is the first on this link or differs from the last. */
    private fun value(u: UUID, v: ByteArray, how: String) {
        val now = hex(v); val was = lastValue.put(u, now)
        if (was == null) log("$how ${id(u)} $now")
        // The marker to look for after pressing a shift lever at a standstill: something the derailleur holds has changed.
        else if (was != now) log("CHANGED ${id(u)} $was -> $now ($how)")
    }

    /** A callback for a connection that is not the one held: close it (again). True if so. */
    private fun stranger(g: BluetoothGatt): Boolean { if (gatt === g) return false; try { g.disconnect(); g.close() } catch (e: Throwable) {}; return true }

    private val gattCb = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, state: Int) { main.post {
            // A connection that is not the one held: it was let go of before the stack had made it. End it for good.
            if (gatt !== g) { log("late state=$state status=$status after close: closed again"); try { g.disconnect(); g.close() } catch (e: Throwable) {}; return@post }
            log("state=$state status=$status ${g.device.address}")
            if (state == BluetoothProfile.STATE_CONNECTED) { logic.onConnected(System.currentTimeMillis()); g.discoverServices() }
            if (state == BluetoothProfile.STATE_DISCONNECTED) {
                try { g.close() } catch (e: Throwable) {}
                gatt = null; queue.clear(); busy = false; bondingByUs = false; link(false); logic.onDisconnected(System.currentTimeMillis()); cadence.urgent(lastTickAt)
            }
        } }
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) { main.post { if (gatt === g) { log("services status=$status n=${g.services.size} bonded=${bonded(g)}"); logic.onReady() } } }

        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) { val v = c.value?.clone(); main.post {
            if (stranger(g)) return@post
            if (status in REFUSED) refused.add(c.uuid)
            if (c.uuid == BATTERY && status == 0 && v != null && v.isNotEmpty()) Recorder.rec("bat DI2 ${v[0].toInt() and 0xff}")
            // E-TUBE's own characteristics may hold a key or a challenge (2af4 read as 16 random-looking bytes): never written out.
            else if (status == 0 && v != null && c.uuid in PROTECTED_READS) log("read ${id(c.uuid)} ${v.size} bytes sha256=${sha8(v)}…")
            else if (status == 0 && v != null) value(c.uuid, v, "read")
            else log("read ${id(c.uuid)} status=$status${if (status in REFUSED) " (wants pairing)" else ""}")
            busy = false; pump()
        } }
        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) { main.post {
            if (stranger(g)) return@post
            val u = d.characteristic.uuid
            if (status in REFUSED) refused.add(u)
            log("sub ${id(u)} status=$status${if (status in REFUSED) " (wants pairing)" else ""}")
            busy = false; pump()
        } }
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) { val v = c.value?.clone() ?: return; val u = c.uuid; main.post {
            if (stranger(g)) return@post
            val now = System.currentTimeMillis(); health?.data(now)
            // The state stream (four records a second): the gears, and only the lines that say something new ([Di2BleRecords]).
            if (u == STREAM) {
                for (l in records.feed(now, v)) log(l)
                if (records.gearInLast) try { onGear?.invoke(records.modelRear, records.rearCount, records.modelFront, records.frontCount) } catch (e: Throwable) {}
                return@post
            }
            // Raw, under the log's own millisecond timestamp: what changes with a shift is found from these lines.
            val w = ntfCount.getOrPut(u) { intArrayOf(0, 0, 0) }
            if ((now / 10_000).toInt() != w[0]) { if (w[2] > 0) log("ntf ${id(u)} +${w[2]} not logged (flooding)"); w[0] = (now / 10_000).toInt(); w[1] = 0; w[2] = 0 }
            if (w[1] < NTF_PER_10S) { w[1]++; log("ntf ${id(u)} ${hex(v)}") } else w[2]++
            if (u == DFLY) { dflySeen++
                // The derailleur's two-byte form: every indication is an event. Said in words, and acted on once the table knows the number.
                dfly.two(v)?.let { (kind, n) ->
                    val what = when (kind) { DflyBle.SHORT -> "short press"; DflyBle.LONG -> "long press"; DflyBle.DOUBLE -> "double press"; else -> "no press bit" }
                    val action = if (kind == DflyBle.SHORT) Di2.BLE_SWITCH_ACTION[n] else null
                    log("2ac2 #$dflySeen ${hex(v)}: $what, second byte $n" + (if (action != null) " -> $action" else " (no action mapped)"))
                    if (action != null) try { onSwitch?.invoke(action) } catch (e: Throwable) {}
                    // The derailleur's own notices (synchronized shift mode): second byte 4 arrives on reaching the last cog
                    // before a synchronized front shift, 3 on reaching the lowest or the highest gear.
                    try { onNotice?.invoke(n) } catch (e: Throwable) {}
                }
                for ((ch, kind) in dfly.feed(v, atLinkUp = now - listenAt < DflyBle.LINK_UP_MS)) { log("button ch=$ch ${when (kind) { DflyBle.SHORT -> "short"; DflyBle.LONG -> "long"; else -> "double" }}")
                val times = dfly.presses(kind)
                Di2.DFLY_ACTION[ch]?.let { a -> repeat(if (a == "honk") minOf(times, 1) else times) { try { onSwitch?.invoke(a) } catch (e: Throwable) {} } } } }
            else { val h = hex(v); val was = lastValue.put(u, h); if (was != null && was != h) log("CHANGED ${id(u)} $was -> $h (notified)") }
        } }
    }
}
