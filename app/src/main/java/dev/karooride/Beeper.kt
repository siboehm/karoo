package dev.karooride

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import org.json.JSONArray
import org.json.JSONObject

/**
 * The Karoo has a beeper, not a speaker: Android tones are silent on it. There are two ways to it, chosen at run time
 * ([setVia]; `am broadcast -a dev.karooride.BEEPER --es via appstore|hal`, kept across restarts, default hal).
 *
 * "appstore": the Karoo's system service, documented in SRAM's open karoo-ext library (Apache-2.0,
 * github.com/hammerheadnav/karoo-ext). This is the one call needed from that interface, written out by hand: bind
 * `io.hammerhead.appstore/.service.AppStoreService` with action "KarooSystem", then send `dispatchEffect` (AIDL
 * `IKarooSystem`, third method, one-way) a Bundle holding the effect as JSON.
 *
 * "hal": the vendor app that the Karoo's own services end at, `io.hammerhead.hal/.HIDLTranslationService` (exported,
 * no permission; action "io.hammerhead.hal.IPhoneROMController"). Its `beep(List<BeeperCommand>)` is transaction 14; a
 * BeeperCommand is written as frequency then durationMs, and a rest is frequency 0 in the same list (read from the
 * device's APKs). It is the default because `appstore` was found spinning a whole core on rides; this way neither it
 * nor `activityservice` is asked.
 */
object Beeper {
    private const val DESCRIPTOR = "io.hammerhead.karooext.aidl.IKarooSystem"
    private const val DISPATCH_EFFECT = IBinder.FIRST_CALL_TRANSACTION + 2
    const val HAL_DESCRIPTOR = "io.hammerhead.hal.service.IPhoneROMController"
    const val HAL_BEEP = 14
    private var binder: IBinder? = null
    private var hal: IBinder? = null
    private var pkg = ""
    /** "appstore" or "hal". */
    var via = "hal"; private set

    fun connect(ctx: Context) {
        pkg = ctx.packageName
        via = cleanVia(prefs(ctx).getString("beeper", null))
        try {
            val intent = Intent("KarooSystem").setComponent(ComponentName("io.hammerhead.appstore", "io.hammerhead.appstore.service.AppStoreService")).putExtra("package", pkg)
            val ok = ctx.bindService(intent, object : ServiceConnection {
                override fun onServiceConnected(n: ComponentName, b: IBinder) { binder = b; Recorder.rec("beeper connected") }
                override fun onServiceDisconnected(n: ComponentName) { binder = null; Recorder.rec("beeper disconnected") }
            }, Context.BIND_AUTO_CREATE)
            Recorder.rec("beeper bind=$ok via=$via")
        } catch (e: Throwable) { Recorder.rec("err beeper bind $e") }
        // The direct path is bound only when it is the one in use.
        if (via == "hal") connectHal(ctx)
    }

    private var halAsked = false
    private fun connectHal(ctx: Context) {
        if (halAsked) return
        try {
            val intent = Intent("io.hammerhead.hal.IPhoneROMController").setComponent(ComponentName("io.hammerhead.hal", "io.hammerhead.hal.HIDLTranslationService"))
            halAsked = ctx.applicationContext.bindService(intent, object : ServiceConnection {
                override fun onServiceConnected(n: ComponentName, b: IBinder) { hal = b; Recorder.rec("beeper hal connected") }
                override fun onServiceDisconnected(n: ComponentName) { hal = null; Recorder.rec("beeper hal disconnected") }
            }, Context.BIND_AUTO_CREATE)
            Recorder.rec("beeper hal bind=$halAsked")
        } catch (e: Throwable) { Recorder.rec("err beeper hal bind $e") }
    }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("ride", Context.MODE_PRIVATE)
    fun cleanVia(s: String?) = if (s == "appstore") "appstore" else "hal"

    /** Chooses the path for every sound from now on, and remembers it. */
    fun setVia(ctx: Context, to: String?) {
        via = cleanVia(to)
        prefs(ctx).edit().putString("beeper", via).apply()
        if (via == "hal") connectHal(ctx)
        Recorder.rec("beeper via=$via hal=${if (hal != null) "bound" else if (halAsked) "asked" else "no"} appstore=${if (binder != null) "bound" else "no"}")
    }

    /**
     * Plays tones one after another: (frequency in Hz or null for silence, duration in ms). Returns what the log line
     * says: `via=<path> sent=<true|false>`. With "hal" chosen but not bound the request goes by "appstore" and says so.
     */
    fun play(vararg tones: Pair<Int?, Int>): String {
        if (via == "hal") {
            val h = hal ?: return "via=appstore(hal unbound) sent=${playAppstore(tones)}"
            val data = Parcel.obtain()
            return try {
                writeHalBeep(data, tones)
                // One-way: the vendor service forwards the whole list to the HAL in the caller's turn, and we are on the main thread.
                "via=hal sent=${h.transact(HAL_BEEP, data, null, IBinder.FLAG_ONEWAY)}"
            } catch (e: Throwable) { Recorder.rec("err beeper hal $e"); "via=hal sent=false" } finally { data.recycle() }
        }
        return "via=appstore sent=${playAppstore(tones)}"
    }

    /** What the vendor service's generated `beep` reads: the interface token, then a typed list of (1, frequency, durationMs). */
    fun writeHalBeep(data: Parcel, tones: Array<out Pair<Int?, Int>>) {
        data.writeInterfaceToken(HAL_DESCRIPTOR)
        data.writeInt(tones.size)
        for ((frequency, ms) in tones) { data.writeInt(1); data.writeInt(frequency ?: 0); data.writeInt(ms) }
    }

    private fun playAppstore(tones: Array<out Pair<Int?, Int>>): Boolean {
        val b = binder ?: return false
        val json = JSONObject().put("type", "io.hammerhead.karooext.models.PlayBeepPattern").put("tones", JSONArray().apply {
            for ((frequency, ms) in tones) put(JSONObject().apply { if (frequency != null) put("frequency", frequency); put("durationMs", ms) })
        })
        val data = Parcel.obtain()
        return try {
            data.writeInterfaceToken(DESCRIPTOR)
            data.writeInt(1)
            Bundle().apply { putString("value", json.toString()); putString("package", pkg) }.writeToParcel(data, 0)
            b.transact(DISPATCH_EFFECT, data, null, IBinder.FLAG_ONEWAY)
        } catch (e: Throwable) { Recorder.rec("err beeper $e"); false } finally { data.recycle() }
    }
}
