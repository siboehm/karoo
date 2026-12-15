package dev.karooride

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.PublicKey
import java.security.SecureRandom
import java.security.spec.MGF1ParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.Deflater
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.OAEPParameterSpec
import javax.crypto.spec.PSource
import javax.crypto.spec.SecretKeySpec

/**
 * The format of a piece of log, version 1: a byte range of one log, compressed, encrypted to the server's public key and
 * authenticated. The byte layout is in tools/server/README.md; the server opens it in tools/server/wire.py.
 * Plain JVM code (javax.crypto, java.util.zip), so the unit tests run it without a device.
 */
object DropWire {
    const val VERSION = 1
    private val MAGIC = "KDRP".toByteArray(Charsets.US_ASCII)

    /** An RSA public key from its PEM text ("-----BEGIN PUBLIC KEY-----"). */
    fun publicKey(pem: String): PublicKey {
        val der = java.util.Base64.getMimeDecoder().decode(pem.lines().filterNot { it.startsWith("-----") }.joinToString(""))
        return KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(der))
    }

    /**
     * How many of the first [n] bytes of [buf] to send now: up to and including the last line end. When the bytes
     * reach the end of a log that is no longer written ([atEnd]), or hold no line end at all, all of them.
     */
    fun cut(buf: ByteArray, n: Int, atEnd: Boolean): Int {
        if (atEnd) return n
        var i = n
        while (i > 0 && buf[i - 1] != '\n'.code.toByte()) i--
        return if (i == 0) n else i
    }

    /** An object from `out/` was not accepted; [word] says why in one fixed word. */
    class Refused(val word: String) : Exception(word)

    private val OUT_MAGIC = "KDRO".toByteArray(Charsets.US_ASCII)
    const val MAX_OUT = 8 shl 20

    /**
     * The content of an object the server put under `out/` (layout: tools/server/README.md, "Server to Karoo"). Checked in
     * this order: the server's RSA-PSS signature over everything before it, the role [name] in the header, the MAC, and
     * after decrypting and inflating the exact length. [deviceKey] is the Karoo's own private key (Android Keystore on the
     * device), which is why the keys are wrapped with OAEP SHA-256 and MGF1-SHA-1: Android 12's keystore does no other.
     */
    fun openOut(blob: ByteArray, name: String, serverKey: PublicKey, deviceKey: java.security.PrivateKey): ByteArray {
        try {
            val b = ByteBuffer.wrap(blob)
            val magic = ByteArray(4).also { b.get(it) }
            if (!magic.contentEquals(OUT_MAGIC) || b.get().toInt() != VERSION) throw Refused("format")
            val role = ByteArray(b.get().toInt() and 0xff).also { b.get(it) }
            val length = b.long
            val wrapped = ByteArray(b.short.toInt() and 0xffff).also { b.get(it) }
            val iv = ByteArray(16).also { b.get(it) }
            val bodySize = b.int
            if (bodySize <= 0 || bodySize > b.remaining() || length < 0 || length > MAX_OUT) throw Refused("format")
            val body = ByteArray(bodySize).also { b.get(it) }
            val macAt = b.position()
            val mac = ByteArray(32).also { b.get(it) }
            val signedSize = b.position()
            val signature = ByteArray(b.short.toInt() and 0xffff)
            if (signature.size != b.remaining()) throw Refused("format")
            b.get(signature)
            val pss = java.security.spec.PSSParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, 32, 1)
            // The same algorithm under the name each platform knows it by (the JVM's, then Android's).
            val verifier = try { java.security.Signature.getInstance("RSASSA-PSS") } catch (e: java.security.NoSuchAlgorithmException) { java.security.Signature.getInstance("SHA256withRSA/PSS") }
            verifier.setParameter(pss); verifier.initVerify(serverKey); verifier.update(blob, 0, signedSize)
            if (!verifier.verify(signature)) throw Refused("signature")
            if (String(role, Charsets.US_ASCII) != name) throw Refused("name")
            val keys = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding").run {
                init(Cipher.DECRYPT_MODE, deviceKey, OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA1, PSource.PSpecified.DEFAULT))
                doFinal(wrapped)
            }
            if (keys.size != 64) throw Refused("key")
            val expected = Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(keys, 32, 32, "HmacSHA256")); update(blob, 0, macAt); doFinal() }
            if (!java.security.MessageDigest.isEqual(expected, mac)) throw Refused("mac")
            val packed = Cipher.getInstance("AES/CBC/PKCS5Padding").run { init(Cipher.DECRYPT_MODE, SecretKeySpec(keys, 0, 32, "AES"), IvParameterSpec(iv)); doFinal(body) }
            val out = ByteArray(length.toInt() + 1)
            val inflater = java.util.zip.Inflater()
            inflater.setInput(packed)
            var n = 0
            while (!inflater.finished() && n < out.size) { val r = inflater.inflate(out, n, out.size - n); if (r == 0 && (inflater.needsInput() || inflater.needsDictionary())) break; n += r }
            val whole = inflater.finished() && n == length.toInt()
            inflater.end()
            if (!whole) throw Refused("length")
            return out.copyOf(n)
        } catch (e: Refused) { throw e } catch (e: Exception) { throw Refused("format") }
    }

    /** The chunk object for bytes [start] until [start] + [len] of log [name], whose content is the first [len] bytes of [plain]. */
    fun seal(name: String, start: Long, plain: ByteArray, len: Int, key: PublicKey, random: SecureRandom = SecureRandom()): ByteArray {
        val aesKey = ByteArray(32).also(random::nextBytes)
        val macKey = ByteArray(32).also(random::nextBytes)
        val iv = ByteArray(16).also(random::nextBytes)
        // Both keys travel wrapped with RSA-OAEP (SHA-256 for the hash and for MGF1, empty label).
        val wrapped = Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding").run {
            init(Cipher.ENCRYPT_MODE, key, OAEPParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, PSource.PSpecified.DEFAULT))
            doFinal(aesKey + macKey)
        }
        val packed = ByteArrayOutputStream(len / 4 + 64)
        Deflater().run {
            setInput(plain, 0, len); finish()
            val piece = ByteArray(16 * 1024)
            while (!finished()) packed.write(piece, 0, deflate(piece))
            end()
        }
        val body = Cipher.getInstance("AES/CBC/PKCS5Padding").run {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(aesKey, "AES"), IvParameterSpec(iv))
            doFinal(packed.toByteArray())
        }
        val nameBytes = name.toByteArray(Charsets.US_ASCII)
        val out = ByteArrayOutputStream(body.size + wrapped.size + 128)
        out.write(MAGIC); out.write(VERSION); out.write(nameBytes.size); out.write(nameBytes)
        out.write(ByteBuffer.allocate(18).putLong(start).putLong(start + len).putShort(wrapped.size.toShort()).array())
        out.write(wrapped); out.write(iv); out.write(body)
        // Encrypt, then authenticate: the MAC covers every byte before it (header with name and offsets, wrapped keys, IV, ciphertext).
        out.write(Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(macKey, "HmacSHA256")); doFinal(out.toByteArray()) })
        return out.toByteArray()
    }
}

/**
 * The Karoo's side of the sync with the optional server (tools/server/README.md). The two never talk to each other: both
 * talk to a bucket at Backblaze B2.
 *
 * Up: each log's new bytes go up as objects `in/<log>/<start>-<end>` in the [DropWire] format, and how far a log
 * has been sent is remembered only once B2 has confirmed the object.
 * Down: the server's signed manifest under `out/` is fetched and, when it is newer, the routes, settings and the
 * acknowledgement it names are taken into [DropInbox]. The acknowledgement says how many bytes of each log the server
 * really holds; a log that stays short there is sent again from the server's count.
 *
 * Everything runs on one background thread with its own wake lock. It reads the log files from disk and never
 * takes the [Recorder]'s lock while on the network. It sends nothing while riding, and does nothing at all without the
 * file `files/drop.json` (written by `tools/server/server.py setup`). It never deletes a log on the Karoo.
 *
 * A sync happens by itself at start, on waking, with the screen or the cable, every ten minutes awake, at a ride's
 * end and before sleep, and skips when there is no network. One asked for by hand in the ride menu ([request] with
 * `manual`) waits for a network instead, for a bounded time; [flow] is where both kinds stand, for the menu's SYNC cell.
 *
 * Order: once a ride has been ended (or the Karoo goes to sleep) the logs go up first and the manifest is fetched after
 * them, in every sync until they have gone. Over a slow link the manifest and a handful of new objects can take a
 * minute, and the Karoo may be switched off before then. One asked for at the menu, and every sync otherwise, fetches
 * first: before a ride it is the route that is waited for.
 */
object Drop {
    private const val CHUNK = 1 shl 20
    private const val WAKE_MS = 5 * 60_000L          // the longest one request keeps the processor awake
    private const val ATTEMPTS = 4
    /** The server polls every 5 minutes; a log still short in its acknowledgement this long after sending is sent again. */
    private const val RESEND_AFTER_MS = 30 * 60_000L
    private const val MAX_RESENDS = 3
    private const val KEY_ALIAS = "drop-device"
    private val LOG_NAME = Regex("""ride-\d{8}-\d{6}\.log""")

    /** One application key and what B2 handed out for it; the tokens last a day and are dropped when refused. */
    private class Account(val keyId: String, val applicationKey: String) {
        var apiUrl: String? = null; var downloadUrl: String? = null; var token: String? = null; var bucketId: String? = null
    }
    private class Config(val authorizeUrl: String, val bucket: String, val write: Account, val read: Account?, val key: PublicKey)
    /** What went wrong, as a fixed word plus the HTTP status (0 when there was no answer). */
    private class Fail(val word: String, val status: Int = 0, val retryAfterS: Int = 0) : Exception(word)
    private class Todo(val file: File, val from: Long, val until: Long, val open: Boolean)
    /** After a sync at [at], log [name] had been sent up to [offset]. */
    private class Mark(val at: Long, val name: String, val offset: Long)

    private var config: Config? = null
    /** There is a server: its file was there when the app started. */
    val configured get() = handler != null
    private var dir: File? = null
    private var publicFile: File? = null
    private var handler: Handler? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var connectivity: ConnectivityManager? = null
    private var prefs: android.content.SharedPreferences? = null
    private var deviceKey: java.security.PrivateKey? = null
    private val queued = AtomicBoolean(false)
    private val manualAsked = AtomicBoolean(false)
    private val fullAsked = AtomicBoolean(false)
    @Volatile private var fullWhy = ""
    @Volatile private var manualWhy = "menu"
    /** A ride was ended (or the Karoo went to sleep) and its log has not gone up since: the logs go first. */
    @Volatile private var endPending = false
    /**
     * The bike has been ridden since every log last went up: a ride, or the rest of one, is on the Karoo only. Kept
     * across restarts. This, not "bytes are waiting", is what the SYNC cell calls not delivered: the log grows by
     * itself every second, so a Karoo that was just switched on always has bytes waiting, but no ride.
     */
    @Volatile private var unsent = false

    /** Once a second while the bike is ridden (RideService). */
    fun rode() { if (handler == null) return; if (!unsent) { unsent = true; prefs?.edit()?.putBoolean("unsent", true)?.apply() }; flow.rode() }

    /** A sync could not send (or not everything): the cell's resting state says so only if a ride waits ([unsent]). */
    private fun notGone(why: SyncBlock = SyncBlock.NO_ANSWER) {
        val v = flow.view
        if (unsent) flow.up(SyncUp.WAITING, maxOf(waiting().size, 1), 0L, elapsed(), why) else flow.up(v.up, v.logs, 0L, elapsed(), why, failed = true)
    }
    /** The ROM has been told a ride is on (RideService.hxRide): from then on nothing here uses the network while the bike moves. */
    @Volatile var rideState = false
    /** When the manifest was last read, by whichever sync, on the clock that only runs forward; 0 for not yet. */
    @Volatile var fetchedElapsed = 0L; private set
    /** Where the sync stands, for the ride menu's SYNC cell ([SyncFlow]); every change goes to [Live.sync]. */
    val flow = SyncFlow(publish = { Live.sync.value = it })
    private var uploadUrl: String? = null
    private var uploadToken: String? = null
    private var lastManifest = ""                       // sha256 of the manifest object last looked at
    @Volatile private var ack: Map<String, Long> = emptyMap()
    private val marks = ArrayDeque<Mark>()
    /** Wall-clock time of the last movement (set by RideService): "confirmed" means the server has everything up to after it. */
    @Volatile var movedAt = 0L

    /** Called once when the service starts. Reads `drop.json` and what the server sent earlier, then syncs. */
    fun start(ctx: Context) {
        if (handler != null) return
        val files = ctx.getExternalFilesDir(null) ?: return
        // Routes and settings from earlier syncs live in the app's internal storage and work without any network.
        Routes.inbox = DropInbox(File(ctx.filesDir, "out"))
        applyStored()
        // Without its file the server does not exist: no thread, no network, no key, nothing on any page.
        if (!File(files, "drop.json").isFile) return
        dir = File(files, "rides")
        publicFile = File(files, "drop_device_public.pem")
        prefs = ctx.getSharedPreferences("drop", Context.MODE_PRIVATE)
        wakeLock = (ctx.getSystemService(Context.POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ride:drop").apply { setReferenceCounted(false) }
        connectivity = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        // A connection is used again only within one run of requests ([http]). Should one be left over (a run that broke
        // off), a sync minutes later must not find it: it may have died with the Wi-Fi, which costs a 30 s timeout and
        // stores a chunk twice. Android's pool reads this once, at its first use. Not verified on the device: that the
        // ROM's HttpURLConnection honours the property.
        try { if (System.getProperty("http.keepAliveDuration") == null) System.setProperty("http.keepAliveDuration", "8000") } catch (e: Exception) {}
        val thread = HandlerThread("drop", android.os.Process.THREAD_PRIORITY_BACKGROUND).apply { start() }
        handler = Handler(thread.looper)
        handler?.post {
            config = try { read(File(files, "drop.json")) } catch (e: Throwable) { null }
            Recorder.rec("drop config " + if (config == null) "none" else if (config?.read == null) "ok up-only" else "ok")
            deviceKey = try { deviceKey() } catch (e: Throwable) { Recorder.rec("drop key failed ${e.javaClass.simpleName.take(40)}"); null }
            unsent = prefs?.getBoolean("unsent", false) == true
            val upAt = prefs?.getLong("upAt", 0L) ?: 0L
            flow.restore(ready = config?.read != null && deviceKey != null && Routes.inbox != null, fetchedAt = prefs?.getLong("fetchedAt", 0L) ?: 0L,
                up = if (unsent) SyncUp.WAITING else if (upAt > 0) SyncUp.SENT else SyncUp.UNKNOWN, upAt = upAt)
        }
        try {
            connectivity?.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) { request("net") }
            })
        } catch (e: Exception) { Recorder.rec("err drop callback") }
        request("start")
    }

    /** Whether there is a network to sync over. Wi-Fi in practice: the Karoo has no other, and the ROM switches it off in its ride state. */
    fun online() = try { connectivity?.activeNetwork != null } catch (e: Exception) { false }

    /** A sync when the routes were last fetched more than [SyncFlow.STALE_MS] ago and there is a network: for a picker that opens. */
    fun requestIfStale(why: String) { if (flow.view.ready && !flow.view.busy && online() && System.currentTimeMillis() - flow.view.fetchedAt > SyncFlow.STALE_MS) request(why) }

    /**
     * Asks for a sync; [why] is a fixed word for the log. Returns at once on any thread. The wake lock is taken
     * here, before the caller can let go of its own, so a sync asked for just before sleep still runs.
     * [manual]: asked for by hand ([SyncFlow.press] has agreed), or the one at a ride's end that the cell shows
     * ([SyncFlow.ended]): it waits for a network instead of skipping.
     */
    fun request(why: String, manual: Boolean = false) {
        if (why == "end" || why == "sleep") endPending = true      // also for a sync that cannot run now: the next one that can sends the ride first
        if (Live.state.value.moving) return                // never during a ride
        if (manual) { manualWhy = why; manualAsked.set(true) }     // whichever sync runs next is the one asked for
        fullWhy = why; fullAsked.set(true)                 // ... and a full one, logs included, even if only a look was queued
        queue(why)
    }

    /**
     * A look at the server's manifest and nothing more ([FetchCadence] says when; [why] is its mode, "ready" or
     * "rolling"): what is new in it is fetched, no log goes up. The one thing here that may happen while the bike
     * moves, and then only until the ROM is told that a ride is on ([FetchCadence.allowed]).
     */
    fun poll(why: String) {
        if (!FetchCadence.allowed(Live.state.value.moving, rideState, fetchOnly = true)) return
        queue(why)
    }

    /**
     * Runs [then] on the sync thread once everything asked for so far is through (at once on this thread when there
     * is no server). The sync's wake lock is held until it has run.
     */
    fun after(then: () -> Unit) {
        val h = handler ?: return then()
        synchronized(queued) { try { wakeLock?.acquire(WAKE_MS) } catch (e: Exception) {} }
        h.post { try { then() } catch (e: Throwable) {}; synchronized(queued) { if (!queued.get()) try { wakeLock?.release() } catch (e: Exception) {} } }
    }

    private fun queue(why: String) {
        val h = handler ?: return
        // Queueing with its wake lock, and letting the lock go when nothing is queued, exclude each other: otherwise a
        // sync that ends in the instant another is asked for (the one before sleep) releases the lock just taken for it.
        synchronized(queued) {
            if (!queued.compareAndSet(false, true)) return     // one is waiting already and will see the same files
            try { wakeLock?.acquire(WAKE_MS) } catch (e: Exception) {}
        }
        h.post {
            queued.set(false)
            val asked = manualAsked.getAndSet(false)
            val full = fullAsked.getAndSet(false)
            try { if (asked || full) sync(if (asked) manualWhy else fullWhy, asked) else look(why) } catch (e: Throwable) { Recorder.rec("drop fail crashed"); flow.failed(android.os.SystemClock.elapsedRealtime(), SyncBlock.NO_ANSWER) }
            try { Ota.afterSync() } catch (e: Throwable) { Recorder.rec("err ota") }      // a newer build of the app, if this is its moment
            synchronized(queued) { if (!queued.get()) try { wakeLock?.release() } catch (e: Exception) {} }
        }
    }

    /** One look ([poll]), and its line in the log: `drop poll why= moving= <same|new|failed|offline> seq= ms=`. What a new manifest brought is in the `drop in` line before it. */
    private fun look(why: String) {
        val c = config ?: return
        val moving = Live.state.value.moving
        if (!FetchCadence.allowed(moving, rideState, fetchOnly = true)) return
        if (!online()) { Recorder.rec("drop poll why=$why moving=${if (moving) 1 else 0} offline"); return }
        val t0 = elapsed(); val before = Routes.inbox?.seq() ?: 0L
        val seen = fetchOut(c)
        val seq = Routes.inbox?.seq() ?: 0L
        Recorder.rec("drop poll why=$why moving=${if (moving) 1 else 0} ${if (!seen) "failed" else if (seq != before) "new" else "same"} seq=$seq ms=${elapsed() - t0}")
    }

    private fun read(file: File): Config? {
        if (!file.isFile) return null
        val j = org.json.JSONObject(file.readText())
        if (j.getInt("format") != DropWire.VERSION || !j.getString("authorizeUrl").startsWith("https://")) return null
        val read = if (j.optString("readKeyId").isNotEmpty()) Account(j.getString("readKeyId"), j.getString("readApplicationKey")) else null
        return Config(j.getString("authorizeUrl"), j.getString("bucket"), Account(j.getString("keyId"), j.getString("applicationKey")), read, DropWire.publicKey(j.getString("publicKey")))
    }

    /**
     * The Karoo's own RSA key, made once inside the Android Keystore (the private half cannot be read out, not even
     * by this app). Its public half is written to `files/drop_device_public.pem` for `tools/server/server.py setup` to
     * collect: the server encrypts everything under `out/` to it.
     */
    private fun deviceKey(): java.security.PrivateKey {
        val store = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (!store.containsAlias(KEY_ALIAS)) {
            java.security.KeyPairGenerator.getInstance(android.security.keystore.KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore").apply {
                initialize(android.security.keystore.KeyGenParameterSpec.Builder(KEY_ALIAS, android.security.keystore.KeyProperties.PURPOSE_DECRYPT)
                    .setKeySize(3072).setDigests(android.security.keystore.KeyProperties.DIGEST_SHA256)
                    .setEncryptionPaddings(android.security.keystore.KeyProperties.ENCRYPTION_PADDING_RSA_OAEP).build())
            }.generateKeyPair()
            Recorder.rec("drop key made")
        }
        val pem = "-----BEGIN PUBLIC KEY-----\n" + android.util.Base64.encodeToString(store.getCertificate(KEY_ALIAS).publicKey.encoded, android.util.Base64.DEFAULT) + "-----END PUBLIC KEY-----\n"
        publicFile?.let { if (!it.isFile || it.readText() != pem) it.writeText(pem) }
        return store.getKey(KEY_ALIAS, null) as java.security.PrivateKey
    }

    /** Puts what the inbox holds into force: the FTP, the acknowledgement, the lists of routes and of planned workouts. */
    private fun applyStored(): Int {
        val inbox = Routes.inbox ?: return 0
        try { inbox.text("settings.json")?.let { val o = org.json.JSONObject(it); val ftp = o.optInt("ftp"); if (ftp > 0 && ftp != Zones.ftp && Zones.setFtp(ftp)) Recorder.rec("drop ftp=$ftp")
            // Optional switch for the Di2 Bluetooth link: "off", "standing" or "ride". Absent: whatever is set on the Karoo stays.
            o.optString("di2ble").takeIf { s -> s.isNotEmpty() }?.let { m -> RideService.instance?.setDi2BleMode(m, "settings.json") } } } catch (e: Exception) {}
        try {
            inbox.text("ack.json")?.let { text ->
                val logs = org.json.JSONObject(text).getJSONObject("logs")
                val map = HashMap<String, Long>()
                for (name in logs.keys()) if (LOG_NAME.matches(name)) map[name] = logs.getLong(name)
                ack = map
            }
        } catch (e: Exception) {}
        RideService.instance?.workoutsChanged()
        return RideService.instance?.routesChanged() ?: 0
    }

    /** Every log with bytes not yet confirmed by B2, oldest first. The open log counts up to its last flushed line. */
    private fun waiting(): List<Todo> {
        val open = Recorder.file?.name
        return logs().mapNotNull {
            val from = prefs?.getLong(it.name, 0L) ?: 0L
            val until = if (it.name == open) Recorder.flushed else it.length()
            if (until > from) Todo(it, from, until, it.name == open) else null
        }
    }

    private fun logs(): List<File> = (dir?.listFiles() ?: emptyArray()).filter { LOG_NAME.matches(it.name) }.sortedBy { it.name }

    private fun elapsed() = android.os.SystemClock.elapsedRealtime()

    /** How long the sync at ride end or before sleep waits for Wi-Fi to come back. */
    private const val END_WAIT_MS = SyncFlow.END_WAIT_MS
    private fun sync(why: String, manual: Boolean = false) {
        val c = config ?: return
        if (manual) {
            // Asked for by hand, or the ride was just ended: Wi-Fi may be on its way back (the ROM's ride state was ended for
            // this). Wait for it, but not for long.
            val t0 = elapsed()
            while (true) {
                val wait = flow.waiting(elapsed(), online(), Live.state.value.moving)
                if (wait == SyncFlow.Wait.GO) break
                if (wait == SyncFlow.Wait.GIVE_UP) {
                    val todo = waiting()
                    Recorder.rec("drop now gave-up ${flow.view.block.name.lowercase()} waited=${elapsed() - t0} logs=${todo.size}")
                    notGone()
                    return
                }
                Thread.sleep(250)
            }
            Recorder.rec(if (why == "end") "drop online after ${elapsed() - t0} ms why=$why" else "drop now online waited=${elapsed() - t0}")
        } else if (!online() && run {
                // The ride was ended (or the Karoo is about to sleep) a moment ago and the ROM is only now switching Wi-Fi
                // back on. Wait for it briefly: giving up at once loses the ride when the Karoo is switched off before the
                // next sync.
                if (why == "end" || why == "sleep") { val t0 = elapsed(); while (!online() && elapsed() - t0 < END_WAIT_MS && !Live.state.value.moving) Thread.sleep(500); if (online()) Recorder.rec("drop online after ${elapsed() - t0} ms why=$why") }
                !online() }) {
            val todo = waiting()
            Recorder.rec("drop skip offline why=$why logs=${todo.size} bytes=${todo.sumOf { it.until - it.from }}")
            notGone()
            return
        }
        if (endPending && why != "menu" && why != "picker") {
            // A ride is over and its log is still here: that first. The server's manifest (routes, settings, the
            // acknowledgement) after it, unseen behind the tick on the cell unless it brings something new.
            sendLogs(c, why, first = true)
            if (Live.state.value.moving) return
            if (fetchOut(c)) { resendUnconfirmed(); confirmedAt().let { if (it > 0 && flow.view.up == SyncUp.SENT) flow.up(SyncUp.CONFIRMED, 0, it) } }
        } else {
            val seen = fetchOut(c, manual)
            if (seen) resendUnconfirmed()
            sendLogs(c, why, first = false)
        }
    }

    /** Every byte of every log that B2 does not have yet, oldest log first. [first]: before the manifest was looked at (`order=up-first` in the log). */
    private fun sendLogs(c: Config, why: String, first: Boolean) {
        val todo = waiting()
        val total = todo.sumOf { it.until - it.from }
        Recorder.rec("drop sync why=$why logs=${todo.size} bytes=$total" + if (first) " order=up-first" else "")
        val t0 = android.os.SystemClock.elapsedRealtime()
        var chunks = 0; var bytes = 0L; var sent = 0L
        flow.sending(elapsed(), 0, total)
        try {
            val buf = ByteArray(CHUNK)
            for (t in todo) {
                var at = t.from
                while (at < t.until) {
                    if (Live.state.value.moving) throw Fail("moving")
                    if (flow.asked()) throw Fail("yield")                  // a sync was asked for at the menu, for its routes: the logs go up after that
                    val want = minOf(CHUNK.toLong(), t.until - at).toInt()
                    val got = RandomAccessFile(t.file, "r").use { it.seek(at); var n = 0; while (n < want) { val r = it.read(buf, n, want - n); if (r <= 0) break; n += r }; n }
                    if (got <= 0) break
                    val n = DropWire.cut(buf, got, atEnd = !t.open && at + got == t.until)
                    val blob = DropWire.seal(t.file.name, at, buf, n, c.key)
                    // The connection is kept for the next chunk when there is one: on a slow link the handshake costs more than the chunk.
                    upload(c, "in/%s/%012d-%012d".format(java.util.Locale.US, t.file.name, at, at + n), blob, more = bytes + n < total)
                    at += n
                    prefs?.edit()?.putLong(t.file.name, at)?.putLong("t:" + t.file.name, System.currentTimeMillis())?.commit()      // only now: B2 has the bytes
                    chunks++; bytes += n; sent += blob.size
                    flow.sending(elapsed(), bytes, total)
                }
            }
            Recorder.rec("drop done chunks=$chunks bytes=$bytes sent=$sent ms=${android.os.SystemClock.elapsedRealtime() - t0}")
            endPending = false; unsent = false
            val now = System.currentTimeMillis()
            prefs?.edit()?.putBoolean("unsent", false)?.putLong("upAt", now)?.apply()
            Recorder.file?.name?.let { open -> marks.addLast(Mark(now, open, prefs?.getLong(open, 0L) ?: 0L)); if (marks.size > 60) marks.removeFirst() }
            val confirmed = confirmedAt()
            if (confirmed > 0) flow.up(SyncUp.CONFIRMED, 0, confirmed, elapsed()) else flow.up(SyncUp.SENT, 0, now, elapsed())
        } catch (f: Fail) {
            Recorder.rec("drop fail ${f.word} http=${f.status} chunks=$chunks bytes=$bytes sent=$sent ms=${android.os.SystemClock.elapsedRealtime() - t0}")
            notGone(if (f.word == "moving") SyncBlock.MOVING else SyncBlock.NO_ANSWER)
        }
    }

    /**
     * The time up to which the server has acknowledged everything, or 0 when it has not: every closed log must be
     * acknowledged in full, and the open log up to what had been sent at some sync after the last movement. (What
     * the app logs after that sync is on its way; it never holds riding.)
     */
    private fun confirmedAt(): Long {
        val known = ack
        val open = Recorder.file?.name
        if (logs().any { it.name != open && !acknowledged(known, it.name, it.length()) }) return 0L
        return marks.lastOrNull { it.name == open && it.at >= movedAt && (known[it.name] ?: -1L) >= it.offset }?.at ?: 0L
    }

    /**
     * Whether the acknowledgement [known] says the server holds all [length] bytes of the closed log [name]. It lists
     * only the newest logs (400), so a log older than every one it names is not judged, as in [resendUnconfirmed];
     * and an empty log is never sent, so it is never listed. Either would otherwise end "confirmed" for good.
     */
    internal fun acknowledged(known: Map<String, Long>, name: String, length: Long): Boolean {
        if (length <= 0L) return true
        known[name]?.let { return it >= length }
        val oldest = known.keys.minOrNull() ?: return false
        return name < oldest
    }

    /**
     * B2 confirmed these bytes, but the server's acknowledgement still shows fewer [RESEND_AFTER_MS] later (a chunk was
     * deleted in the bucket, or the server could not use it): go back to the server's count, at most [MAX_RESENDS] times a log.
     */
    private fun resendUnconfirmed() {
        val known = ack
        val oldest = known.keys.minOrNull() ?: return        // logs older than the acknowledgement covers are not judged
        val p = prefs ?: return
        val now = System.currentTimeMillis()
        var logs = 0; var bytes = 0L
        for (f in logs()) {
            val sent = p.getLong(f.name, 0L)
            val has = known[f.name] ?: if (f.name > oldest) 0L else continue
            val tries = p.getInt("r:" + f.name, 0)
            if (has >= sent || now - p.getLong("t:" + f.name, now) < RESEND_AFTER_MS || tries >= MAX_RESENDS) continue
            p.edit().putLong(f.name, has).putInt("r:" + f.name, tries + 1).putLong("t:" + f.name, now).commit()
            logs++; bytes += sent - has
        }
        if (logs > 0) Recorder.rec("drop resend logs=$logs bytes=$bytes")
    }

    /**
     * Looks at the server's manifest and takes it in if it is newer than what the Karoo has. Returns true when the
     * manifest in the bucket was read and is the one now in force (so the acknowledgement is current).
     * [flow] hears how it goes. A [manual] fetch that gets no answer is tried once more after a pause: the Wi-Fi it
     * waited for may have been up for a moment only.
     */
    private fun fetchOut(c: Config, manual: Boolean = false): Boolean {
        val account = c.read ?: return false
        val key = deviceKey ?: return false
        val inbox = Routes.inbox ?: return false
        flow.fetching(0, 0)
        val rounds = if (manual) 2 else 1
        for (round in 1..rounds) {
            try {
                val manifest = download(c, account, "out/manifest", 1 shl 20)
                val sha = DropInbox.hex(MessageDigest.getInstance("SHA-256").digest(manifest))
                if (sha != lastManifest) {
                    var bytes = manifest.size.toLong()
                    val t0 = elapsed()
                    val before = inbox.names("route/") + inbox.names("workout/")
                    var left = 0
                    val fetched = inbox.take(manifest, c.key, key, progress = { done, total -> left = total - done; flow.fetching(done, total) }) { name, size ->
                        if (!FetchCadence.allowed(Live.state.value.moving, rideState, fetchOnly = true)) throw Fail("moving")
                        // One connection for the run of objects (with a handshake for each, eight small ones, 17.7 KB in all, took 45 s).
                        download(c, account, name, size, more = left > 1).also { bytes += it.size }
                    }
                    lastManifest = sha
                    val routes = applyStored()
                    val added = SyncFlow.added(before.toSet(), (inbox.names("route/") + inbox.names("workout/")).toSet())
                    val now = System.currentTimeMillis()
                    // age: from the server writing this manifest (its `time_ms`) to its being in force here; -1 when it does not say.
                    Recorder.rec("drop in seq=${inbox.seq()} new=$fetched bytes=$bytes routes=$routes added=${added.size} ms=${elapsed() - t0} age=${inbox.publishedMs().let { if (it > 0) (now - it) / 1000 else -1 }}")
                    prefs?.edit()?.putLong("fetchedAt", now)?.apply()
                    flow.fetched(elapsed(), now, added, more = manual)
                    RideService.instance?.routesArrived(added.filter { it.startsWith("route/") }.map { it.removePrefix("route/").removeSuffix(".json") })
                } else {
                    val now = System.currentTimeMillis()
                    prefs?.edit()?.putLong("fetchedAt", now)?.apply()
                    flow.fetched(elapsed(), now, emptySet(), more = manual)
                }
                fetchedElapsed = elapsed()
                return true
            } catch (f: Fail) {
                if (f.status != 404) Recorder.rec("drop in fail ${f.word} http=${f.status}")     // 404: the server has published nothing yet
                if (f.word == "moving") { flow.failed(elapsed(), SyncBlock.MOVING); return false }
                if (f.status == 0 && round < rounds) { Thread.sleep(2000); continue }
            } catch (r: DropWire.Refused) {
                Recorder.rec("drop in refused ${r.word}")
            } catch (e: Exception) {
                Recorder.rec("drop in fail crashed-${e.javaClass.simpleName.take(30)} http=0")     // whatever it was: the logs still go up
            }
            break
        }
        flow.failed(elapsed(), SyncBlock.NO_ANSWER)
        return false
    }

    /**
     * One object from the bucket by name, at most [limit] bytes. A refused token is renewed once; no answer is tried
     * three times. Each try that failed has its line (`drop in retry <word> http= attempt= ms=`), so that the log tells
     * one slow answer from several timeouts.
     */
    private fun download(c: Config, a: Account, name: String, limit: Int, more: Boolean = false): ByteArray {
        var last = Fail("net")
        for (attempt in 0 until 3) {
            val t0 = elapsed()
            try {
                if (a.token == null) authorize(c, a)
                return http("${a.downloadUrl}/file/${c.bucket}/$name", mapOf("Authorization" to a.token!!), null, limit, keep = more)
            } catch (f: Fail) {
                last = f
                if (f.status != 404) Recorder.rec("drop in retry ${f.word} http=${f.status} attempt=${attempt + 1} ms=${elapsed() - t0}")
                if (f.status == 401) a.token = null else if (f.status != 0) throw f
            }
        }
        throw last
    }

    /** Stores one object, retrying what can pass: an expired token (401) at once, a busy or unreachable server after a pause. */
    private fun upload(c: Config, name: String, data: ByteArray, more: Boolean = false) {
        val a = c.write
        val sha1 = DropInbox.hex(MessageDigest.getInstance("SHA-1").digest(data))
        var last = Fail("net")
        for (attempt in 0 until ATTEMPTS) {
            try {
                if (a.token == null) authorize(c, a)
                if (uploadUrl == null) {
                    val u = org.json.JSONObject(String(http("${a.apiUrl}/b2api/v2/b2_get_upload_url", mapOf("Authorization" to a.token!!), """{"bucketId":"${a.bucketId}"}""".toByteArray())))
                    uploadToken = u.getString("authorizationToken"); uploadUrl = u.getString("uploadUrl")
                }
                val answer = String(http(uploadUrl!!, mapOf("Authorization" to uploadToken!!, "X-Bz-File-Name" to name, "Content-Type" to "application/octet-stream", "X-Bz-Content-Sha1" to sha1), data, keep = more))
                if (org.json.JSONObject(answer).optString("contentSha1") != sha1) throw Fail("unconfirmed", 200)
                return
            } catch (f: Fail) {
                last = f
                Recorder.rec("drop retry ${f.word} http=${f.status} attempt=${attempt + 1}")
                when {
                    f.status == 401 -> { a.token = null; uploadUrl = null }
                    f.status == 0 || f.status == 408 || f.status == 429 || f.status >= 500 -> {
                        uploadUrl = null                                   // B2: after a 503, ask for a new upload URL
                        if (attempt < ATTEMPTS - 1) Thread.sleep(if (f.retryAfterS > 0) minOf(f.retryAfterS, 20) * 1000L else 1000L shl attempt)
                    }
                    else -> throw f                                        // refused outright: trying again changes nothing
                }
            } catch (e: org.json.JSONException) { last = Fail("answer"); uploadUrl = null }
        }
        throw last
    }

    private fun authorize(c: Config, a: Account) {
        val basic = android.util.Base64.encodeToString("${a.keyId}:${a.applicationKey}".toByteArray(), android.util.Base64.NO_WRAP)
        try {
            val answer = org.json.JSONObject(String(http(c.authorizeUrl, mapOf("Authorization" to "Basic $basic"), null)))
            val allowed = answer.getJSONObject("allowed")
            if (allowed.optString("bucketName") != c.bucket) throw Fail("bucket", 403)
            if (!answer.getString("apiUrl").startsWith("https://") || !answer.getString("downloadUrl").startsWith("https://")) throw Fail("answer")
            a.apiUrl = answer.getString("apiUrl"); a.downloadUrl = answer.getString("downloadUrl"); a.bucketId = allowed.getString("bucketId"); a.token = answer.getString("authorizationToken")
        } catch (e: org.json.JSONException) { throw Fail("answer") }
    }

    /**
     * One HTTPS request (POST when there is a body). Returns the answer, at most [limit] bytes, or throws [Fail] with the status.
     * [keep]: another request to the same host follows at once (the next object, the next chunk), so the connection stays open for it.
     */
    private fun http(url: String, headers: Map<String, String>, body: ByteArray?, limit: Int = 1 shl 20, keep: Boolean = false): ByteArray {
        if (!url.startsWith("https://")) throw Fail("answer")
        var status = 0; var retryAfter = 0
        try {
            val con = URL(url).openConnection() as HttpURLConnection
            try {
                con.connectTimeout = 10_000; con.readTimeout = 30_000
                // A fresh connection for every run of requests: a kept-alive one that died while the screen was off or the Wi-Fi
                // changed fails only after the read timeout (30 s lost, and the chunk stored twice). Within a run (seconds
                // apart) it is used again: the last request of the run closes it.
                if (!keep) con.setRequestProperty("Connection", "close")
                headers.forEach { (k, v) -> con.setRequestProperty(k, v) }
                if (body != null) { con.requestMethod = "POST"; con.doOutput = true; con.setFixedLengthStreamingMode(body.size); con.outputStream.use { it.write(body) } }
                status = con.responseCode
                if (status == 200) return con.inputStream.use { input ->
                    val out = ByteArrayOutputStream(); val piece = ByteArray(64 * 1024)
                    while (true) { val n = input.read(piece); if (n < 0) break; out.write(piece, 0, n); if (out.size() > limit) throw Fail("too-big", 200) }
                    out.toByteArray()
                }
                retryAfter = con.getHeaderField("Retry-After")?.trim()?.toIntOrNull() ?: 0
            } finally { con.disconnect() }
        } catch (e: java.io.IOException) { throw Fail("net-" + e.javaClass.simpleName.take(30)) }   // the class name only: a fixed word
        throw Fail("http", status, retryAfter)
    }
}
