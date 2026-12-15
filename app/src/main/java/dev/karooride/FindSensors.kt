package dev.karooride

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log

/**
 * Finding the numbers for Setup.kt (`./dev sensors`, which sends the broadcast `dev.karooride.FIND`): for [LISTEN_MS]
 * every Bluetooth advertisement in range is noted, whoever sends it, and every device the ANT+ background scan hears
 * ([AntDebug]); then one line each goes to logcat under the tag [TAG]. Nothing is connected to, nothing is kept.
 */
object FindSensors {
    const val TAG = "RideFind"
    const val LISTEN_MS = 30_000L
    private class Ble(var rssi: Int, var name: String, val kinds: MutableSet<String>)
    private val ble = HashMap<String, Ble>()
    private val ant = HashMap<Pair<Int, Int>, Int>()
    @Volatile private var on = false

    /** ANT+ device types (the profiles' own numbers) that are of use here. */
    fun antKind(type: Int) = when (type) {
        11 -> "bicycle power"; 17 -> "fitness equipment (trainer)"; 34 -> "shifting"; 35 -> "bike light"; 40 -> "radar"
        120 -> "heart rate"; 121 -> "speed and cadence"; 122 -> "cadence"; 123 -> "speed"; else -> "type $type"
    }
    /** What a Bluetooth service UUID says about the sender, or null. */
    fun bleKind(uuid: String): String? = when {
        uuid.startsWith("0000180d-") -> "heart rate"; uuid.startsWith("00001818-") -> "power"; uuid.startsWith("00001816-") -> "speed/cadence"
        uuid.startsWith("00001826-") -> "trainer"; uuid.startsWith("6a4e") && uuid.endsWith("-667b-11e3-949a-0800200c9a66") -> "Garmin (radar)"
        uuid.endsWith("-5348-494d-414e-4f5f424c4500") -> "Shimano"; uuid.endsWith("-90aa-4c7c-b036-1e01fb8eb7ee") -> "SRAM"
        else -> null
    }

    /** From the ANT+ scan's own thread. */
    fun heardAnt(number: Int, type: Int, rssi: Int) { if (on) synchronized(ant) { ant[number to type] = maxOf(rssi, ant[number to type] ?: -999) } }

    @SuppressLint("MissingPermission")
    fun start(ctx: Context) {
        if (on) return
        synchronized(ant) { ant.clear() }; ble.clear(); on = true
        Log.i(TAG, "begin")
        val scanner = (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter?.bluetoothLeScanner
        val callback = object : ScanCallback() {
            override fun onScanResult(type: Int, r: ScanResult) {
                val b = ble.getOrPut(r.device.address) { Ble(-999, "", HashSet()) }
                b.rssi = maxOf(b.rssi, r.rssi)
                r.scanRecord?.deviceName?.let { b.name = it }
                r.scanRecord?.serviceUuids?.forEach { u -> bleKind(u.uuid.toString())?.let { b.kinds.add(it) } }
            }
            override fun onScanFailed(code: Int) { Log.i(TAG, "note Bluetooth scan failed ($code): wait a minute and try again") }
        }
        try { scanner?.startScan(null, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), callback) ?: Log.i(TAG, "note Bluetooth is off") }
        catch (e: Exception) { Log.i(TAG, "note Bluetooth scan not possible: $e (./dev grant)") }
        Handler(Looper.getMainLooper()).postDelayed({
            try { scanner?.stopScan(callback) } catch (e: Exception) {}
            on = false
            for (l in lines(ble.map { (a, b) -> Triple(a, b.rssi, b.kinds.sorted().joinToString(", ") to b.name) }, synchronized(ant) { ant.toMap() })) Log.i(TAG, l)
            Log.i(TAG, "end")
        }, LISTEN_MS)
    }

    /** The list as printed: what is recognisably a sensor, then what at least has a name; nameless strangers are only counted. Nearest first. */
    fun lines(ble: List<Triple<String, Int, Pair<String, String>>>, ant: Map<Pair<Int, Int>, Int>): List<String> {
        val (known, rest) = ble.sortedByDescending { it.second }.partition { it.third.first.isNotEmpty() }
        val (named, nameless) = rest.partition { it.third.second.isNotBlank() }
        return (known + named).map { (a, rssi, what) -> "ble  $a  rssi $rssi  ${what.first.ifEmpty { "?" }}  \"${what.second.filter { it.code in 32..126 }}\"" } +
            (if (nameless.isNotEmpty()) listOf("ble  and ${nameless.size} without a name or a known service") else emptyList()) +
            ant.entries.sortedWith(compareBy({ it.key.second }, { -it.value })).map { (k, rssi) -> "ant  ${k.first}  ${antKind(k.second)}" + if (rssi in -120..-1) "  rssi $rssi" else "" } +
            (if (ant.isEmpty()) listOf("note nothing heard over ANT+: is io.hammerhead.phoneservice disabled? (docs/karoo-3.md, Stock services in the way)") else emptyList())
    }
}
