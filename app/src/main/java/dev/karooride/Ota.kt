package dev.karooride

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * App updates without a cable, from the optional server (tools/server/README.md, "App updates").
 *
 * A build arrives like a route: `app.apk` and `app.json` (its version code, commit, sha256 and size) are named by the
 * signed manifest, so only the server can offer one. Android then checks for itself that the APK is signed with the key
 * of the build it replaces.
 *
 * This file's first half is the decision, pure ([OtaPolicy]); the second does what it says ([Ota]).
 *
 *  - Installed only while the Karoo is asleep (fifteen minutes without movement, pedalling or a button), with no ride
 *    open, no workout, not on the trainer, not in the power bench, and with the battery at [OtaPolicy.BATTERY_FLOOR] or
 *    on the charger. Asleep is what keeps it out of the rider's way: a Karoo just switched on or touched is awake.
 *  - Only a version code above the installed one, and each version code is tried once: whatever comes of the attempt,
 *    that build is not installed again by itself. To try again, offer a build with a higher number.
 *  - Never a prompt: if Android were to ask, the attempt is dropped and logged.
 *  - A build that has run for a minute with the ride loop ticking logs `ota ok`.
 */
data class OtaOffer(val versionCode: Long, val commit: String, val sha256: String, val size: Long)

/** What the Karoo is doing at the moment an install is considered. */
data class OtaSituation(val asleep: Boolean, val moving: Boolean, val rideOpen: Boolean, val workout: Boolean, val indoor: Boolean, val bench: Boolean, val batteryPct: Int, val charging: Boolean)

object OtaPolicy {
    const val BATTERY_FLOOR = 30
    /** Asleep on the charger: a look at the server's manifest this often, so that a new build is taken within the hour. */
    const val NAP_MS = 30 * 60_000L
    /** After a ride nobody ended has stood its two hours, this much later: the ROM has its "no ride" back by then and Wi-Fi with it. */
    const val AFTER_STALE_MS = 60_000L
    /** A build is "ok" once it has run this long with the ride loop having ticked [HEALTHY_TICKS] times. */
    const val HEALTHY_AFTER_MS = 60_000L
    const val HEALTHY_TICKS = 50
    const val MAX_APK = 8L shl 20
    private val COMMIT = Regex("""[0-9a-f]{7,40}""")
    private val SHA = Regex("""[0-9a-f]{64}""")

    /** `app.json` as the server writes it (tools/server/ota.py); null for none or anything that is not exactly that. */
    fun parse(text: String?): OtaOffer? {
        text ?: return null
        return try {
            val o = JSONObject(text)
            val offer = OtaOffer(o.getLong("version_code"), o.getString("commit"), o.getString("sha256"), o.getLong("size"))
            if (offer.versionCode !in 1..Int.MAX_VALUE || !COMMIT.matches(offer.commit) || !SHA.matches(offer.sha256) || offer.size !in 1..MAX_APK) null else offer
        } catch (e: Exception) { null }
    }

    /** There is a build to install some time: newer than what runs, and not tried before. */
    fun pending(offer: OtaOffer?, installed: Long, tried: Long): Boolean = offer != null && offer.versionCode > installed && offer.versionCode > tried

    /** Null: install it now. Otherwise why not, in one fixed word. */
    fun refusal(offer: OtaOffer?, installed: Long, tried: Long, s: OtaSituation): String? = when {
        offer == null -> "none"
        offer.versionCode <= installed -> "not-newer"
        offer.versionCode <= tried -> "tried"
        s.moving -> "moving"
        s.rideOpen -> "ride"
        s.workout -> "workout"
        s.indoor -> "indoor"
        s.bench -> "bench"
        !s.asleep -> "awake"
        !s.charging && s.batteryPct < BATTERY_FLOOR -> "battery"
        else -> null
    }

    /**
     * Going to sleep (or still asleep after a look): in how many milliseconds to look at the manifest again, or null
     * for not at all. On the charger every [NAP_MS]. Off it only when a build is waiting for a ride nobody ended to
     * have stood its [openMs]: once, just after that. (Off the charger with no ride open the sync of the sleep has
     * already had its chance, and the ROM powers the Karoo off ten minutes later.)
     */
    fun napIn(now: Long, charging: Boolean, pending: Boolean, lastMovingAt: Long, openMs: Long): Long? = when {
        charging -> NAP_MS
        pending && lastMovingAt != 0L && now - lastMovingAt < openMs -> lastMovingAt + openMs + AFTER_STALE_MS - now
        else -> null
    }

    /** PackageInstaller's status as a fixed word for the log. */
    fun statusWord(status: Int): String = when (status) {
        0 -> "success"; -1 -> "needs-user"; 1 -> "failure"; 2 -> "blocked"; 3 -> "aborted"; 4 -> "invalid"; 5 -> "conflict"; 6 -> "storage"; 7 -> "incompatible"
        else -> "unknown"
    }
}

/**
 * The Android half. Log lines, all `ota …` with fixed words and numbers only:
 * `ota installed vc= from= how=<ota|cable>` (first start of a build) · `ota unconfirmed vc= starts=` (a start of a
 * build that has not said ok yet, from the second on: a build that keeps dying) · `ota ok vc= from= starts= ticks=` ·
 * `ota wait <word> vc=` (a newer build is here and not installed yet; once per reason) · `ota install vc= from=
 * commit= size= bat= charging=` (handed to Android now) · `ota result vc= status= <word> legacy=` ·
 * `ota refused <missing|hash|package|version> vc=` · `ota failed vc= <word>`.
 */
object Ota {
    const val RESULT = "dev.karooride.OTA_RESULT"
    private const val INSTALL_WAKE_MS = 3 * 60_000L
    val installed: Long get() = BuildConfig.VERSION_CODE.toLong()
    private var said = ""
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("ota", Context.MODE_PRIVATE)
    private fun say(line: String) { if (line != said) { said = line; if (line.isNotEmpty()) Recorder.rec(line) } }

    fun offer(): OtaOffer? = try { OtaPolicy.parse(Routes.inbox?.text("app.json")) } catch (e: Exception) { null }
    /** A newer build that has not been tried is on the Karoo, waiting for its moment. */
    fun pending(ctx: Context): Boolean = try { OtaPolicy.pending(offer(), installed, prefs(ctx).getLong("tried", 0L)) } catch (e: Exception) { false }

    /** The service has started. Says which build this is when it is new here, and counts the starts of a build that has not said ok. */
    fun started(ctx: Context) {
        try {
            val p = prefs(ctx); val vc = installed
            val seen = p.getLong("seen", 0L)
            if (seen != vc) {
                Recorder.rec("ota installed vc=$vc from=$seen how=${if (p.getLong("tried", 0L) == vc) "ota" else "cable"}")
                p.edit().putLong("seen", vc).putLong("from", seen).putInt("starts", 0).commit()
            }
            if (p.getLong("confirmed", 0L) != vc) {
                val n = p.getInt("starts", 0) + 1
                p.edit().putInt("starts", n).commit()
                if (n > 1) Recorder.rec("ota unconfirmed vc=$vc starts=$n")
            }
            // What an attempt left behind (a session Android never finished) is given back.
            ctx.packageManager.packageInstaller.let { pi -> pi.mySessions.forEach { try { pi.abandonSession(it.sessionId) } catch (e: Exception) {} } }
        } catch (e: Exception) { Recorder.rec("err ota start ${e.javaClass.simpleName}") }
    }

    /** [OtaPolicy.HEALTHY_AFTER_MS] after the start, with the ride loop's count: true once this build has said ok (now or before). */
    fun healthy(ctx: Context, ticks: Long): Boolean {
        try {
            val p = prefs(ctx); val vc = installed
            if (p.getLong("confirmed", 0L) == vc) return true
            if (ticks < OtaPolicy.HEALTHY_TICKS) { Recorder.rec("ota slow vc=$vc ticks=$ticks"); return false }
            Recorder.rec("ota ok vc=$vc from=${p.getLong("from", 0L)} starts=${p.getInt("starts", 0)} ticks=$ticks")
            p.edit().putLong("confirmed", vc).commit()
        } catch (e: Exception) { Recorder.rec("err ota ok ${e.javaClass.simpleName}") }
        return true
    }

    /** On the sync thread, after every sync and every look: is there a build to install, and is this the moment? */
    fun afterSync() {
        val svc = RideService.instance ?: return
        val offer = offer()
        val tried = prefs(svc).getLong("tried", 0L)
        if (!OtaPolicy.pending(offer, installed, tried)) { said = ""; return }
        // The ride's state lives on the main thread. Its answer is waited for here, under the sync's wake lock: the sync
        // before sleep is the usual moment, and the processor would otherwise be let go between question and answer.
        val answer = java.util.concurrent.ArrayBlockingQueue<OtaSituation>(1)
        svc.otaAsk { answer.offer(it) }
        val s = answer.poll(5, java.util.concurrent.TimeUnit.SECONDS) ?: return
        val no = OtaPolicy.refusal(offer, installed, tried, s)
        if (no != null) say("ota wait $no vc=${offer!!.versionCode}") else install(svc, offer!!, s)
    }

    private fun refused(ctx: Context, word: String, offer: OtaOffer) {
        Recorder.rec("ota refused $word vc=${offer.versionCode}")
        if (word != "missing") prefs(ctx).edit().putLong("tried", offer.versionCode).commit()       // never looked at again
    }

    /** On the sync thread, with its wake lock. Checks the file against the signed `app.json`, then hands it to Android. */
    internal fun install(ctx: Context, offer: OtaOffer, s: OtaSituation) {
        val file = Routes.inbox?.file("app.apk") ?: return refused(ctx, "missing", offer)
        if (file.length() != offer.size || sha256(file) != offer.sha256) return refused(ctx, "hash", offer)
        val info = try { ctx.packageManager.getPackageArchiveInfo(file.path, 0) } catch (e: Exception) { null }
        if (info == null || info.packageName != ctx.packageName) return refused(ctx, "package", offer)
        if (info.longVersionCode != offer.versionCode) return refused(ctx, "version", offer)
        // The Karoo may have been touched in the moment since the question was answered.
        if (!Live.asleep.value || Live.state.value.moving) { say("ota wait awake vc=${offer.versionCode}"); return }
        prefs(ctx).edit().putLong("tried", offer.versionCode).commit()          // before the attempt: once per version, whatever comes of it
        Recorder.rec("ota install vc=${offer.versionCode} from=$installed commit=${offer.commit} size=${offer.size} bat=${s.batteryPct} charging=${if (s.charging) 1 else 0}")
        Recorder.flush()
        try {
            // Android installs after this thread has let go: the processor stays awake for it (the lock goes with the
            // process when the new build replaces it). An install frozen half-way would finish at the next button press.
            (ctx.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager).newWakeLock(android.os.PowerManager.PARTIAL_WAKE_LOCK, "ride:ota").acquire(INSTALL_WAKE_MS)
            val pi = ctx.packageManager.packageInstaller
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
            params.setAppPackageName(ctx.packageName)
            params.setSize(offer.size)
            if (android.os.Build.VERSION.SDK_INT >= 31) params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            val id = pi.createSession(params)
            pi.openSession(id).use { session ->
                session.openWrite("base.apk", 0, offer.size).use { out -> file.inputStream().use { it.copyTo(out, 64 * 1024) }; session.fsync(out) }
                val result = Intent(ctx, OtaReceiver::class.java).setAction(RESULT).putExtra("vc", offer.versionCode)
                // Mutable: Android adds the status to it.
                session.commit(PendingIntent.getBroadcast(ctx, id, result, PendingIntent.FLAG_UPDATE_CURRENT or (if (android.os.Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)).intentSender)
            }
        } catch (e: Exception) { Recorder.rec("ota failed vc=${offer.versionCode} session-${e.javaClass.simpleName.take(40)}"); Recorder.flush() }
    }

    private fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input -> val buf = ByteArray(64 * 1024); while (true) { val n = input.read(buf); if (n < 0) break; md.update(buf, 0, n) } }
        return DropInbox.hex(md.digest())
    }
}

/** What Android says of an install ([Ota.install]). On success this process is usually gone before it is said. */
class OtaReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action != Ota.RESULT) return
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, Int.MIN_VALUE)
        Recorder.rec("ota result vc=${intent.getLongExtra("vc", 0L)} status=$status ${OtaPolicy.statusWord(status)} legacy=${intent.getIntExtra("android.content.pm.extra.LEGACY_STATUS", 0)}")
        // Android wants someone to confirm on the screen: nobody is asked, the attempt is over.
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) try { ctx.packageManager.packageInstaller.abandonSession(intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)) } catch (e: Exception) {}
        Recorder.flush()
    }
}
