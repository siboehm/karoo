package dev.karooride

import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.PublicKey

/**
 * What the server has sent the Karoo (routes, planned workouts, settings, the acknowledgement of received logs), kept in
 * the app's private storage: `objects/<sha256>` holds each object's plain content and `manifest.json` says which role
 * ("routes.json", "route/<id>.json", "workout/<id>.json", "settings.json", "ack.json") is which object, and lists the
 * workouts. The formats are in tools/server/README.md. A new manifest is taken in only when its signature, its sequence
 * number and every object's hash are right; `manifest.json` is replaced last and in one step, so readers see the old set
 * or the new one, never a mix. Plain files and JSON: no Android classes, so the JVM tests run it.
 */
class DropInbox(private val dir: File) {
    private val objects = File(dir, "objects")
    private val manifestFile = File(dir, "manifest.json")
    private var cached: Map<String, String>? = null      // role name -> sha256, of the manifest in force
    private var cachedSeq = 0L
    private var cachedTime = 0L
    private var cachedWorkouts: List<WorkoutInfo> = emptyList()
    private val taking = Any()                           // one take at a time; readers never wait behind it

    @Synchronized private fun current(): Map<String, String> {
        cached?.let { return it }
        val map = HashMap<String, String>()
        try {
            val m = JSONObject(manifestFile.readText())
            val list = m.getJSONArray("objects")
            for (i in 0 until list.length()) list.getJSONObject(i).let { map[it.getString("name")] = it.getString("sha256") }
            cachedSeq = m.getLong("seq")
            cachedTime = m.optLong("time_ms")
            // The manifest's own list of planned workouts (docs/workouts-format.md); may be absent.
            cachedWorkouts = Workouts.parseList(m.optJSONArray("workouts"), map.keys)
        } catch (e: Exception) { map.clear(); cachedSeq = 0L; cachedTime = 0L; cachedWorkouts = emptyList() }
        cached = map
        return map
    }

    /** Sequence number of the manifest in force; 0 when nothing has been taken in yet. */
    fun seq(): Long { current(); return cachedSeq }

    /** When the server wrote the manifest in force (its `time_ms`, wall-clock milliseconds); 0 when it does not say. */
    fun publishedMs(): Long { current(); return cachedTime }

    /** The planned workouts the manifest in force lists, in its order (by date); only those whose file it also holds. */
    @Synchronized fun workouts(): List<WorkoutInfo> { current(); return cachedWorkouts }

    /** Role names in force that start with [prefix]. */
    fun names(prefix: String): List<String> = current().keys.filter { it.startsWith(prefix) }.sorted()

    /** The stored content for a role name, or null. */
    fun file(name: String): File? = current()[name]?.let { File(objects, it) }?.takeIf { it.isFile }
    fun text(name: String): String? = try { file(name)?.readText() } catch (e: Exception) { null }

    /** The identity of the content behind a role name: changes exactly when the content does. */
    fun version(name: String): String? = current()[name]

    /**
     * Takes in a manifest as downloaded ([blob]). [fetch] downloads one object by its bucket name. Returns how many
     * objects were fetched; 0 when this manifest is the one already in force. Throws [DropWire.Refused] ("signature",
     * "rollback", "hash", ...) and changes nothing in that case, except that objects already fetched and verified
     * stay on disk for the next attempt.
     *
     * Readers (the pages' thread choosing a route or listing workouts) are held up only for the switch itself, never
     * for the downloads: those can take minutes on a poor network. [progress] hears how many of the objects that have
     * to be fetched are here, before the first and after each (on the caller's thread, outside every lock readers take).
     */
    fun take(blob: ByteArray, serverKey: PublicKey, deviceKey: PrivateKey, fetch: (name: String, size: Int) -> ByteArray): Int = take(blob, serverKey, deviceKey, { _, _ -> }, fetch)

    fun take(blob: ByteArray, serverKey: PublicKey, deviceKey: PrivateKey, progress: (done: Int, total: Int) -> Unit, fetch: (name: String, size: Int) -> ByteArray): Int = synchronized(taking) {
        val plain = DropWire.openOut(blob, "manifest", serverKey, deviceKey)
        val wanted = ArrayList<Array<String>>()          // role name, bucket name, sha256, size
        val seq: Long
        try {
            val m = JSONObject(String(plain, Charsets.UTF_8))
            if (m.getInt("format") != DropWire.VERSION) throw DropWire.Refused("format")
            seq = m.getLong("seq")
            val list = m.getJSONArray("objects")
            if (list.length() > MAX_OBJECTS) throw DropWire.Refused("format")
            for (i in 0 until list.length()) {
                val o = list.getJSONObject(i)
                val entry = arrayOf(o.getString("name"), o.getString("object"), o.getString("sha256"), o.getInt("size").toString())
                if (!NAME.matches(entry[0]) || entry[0].contains("..") || !OBJECT.matches(entry[1]) || !SHA.matches(entry[2]) || o.getInt("size") !in 1..DropWire.MAX_OUT) throw DropWire.Refused("format")
                wanted.add(entry)
            }
        } catch (e: org.json.JSONException) { throw DropWire.Refused("format") }
        // An older manifest is a replay: whoever can write to the bucket can put one back, but cannot sign a newer one.
        if (seq < seq()) throw DropWire.Refused("rollback")
        if (seq == seq()) return@synchronized 0
        objects.mkdirs()
        var fetched = 0
        // The same content under two names is one object, fetched once.
        val missing = wanted.map { it[2] }.distinct().count { !File(objects, it).isFile }
        progress(0, missing)
        for ((name, bucketName, sha, size) in wanted) {
            val target = File(objects, sha)
            if (target.isFile) continue
            val sealed = fetch(bucketName, size.toInt())
            if (sealed.size != size.toInt() || hex(MessageDigest.getInstance("SHA-256").digest(sealed)) != sha) throw DropWire.Refused("hash")
            val content = DropWire.openOut(sealed, name, serverKey, deviceKey)
            store(content, File(objects, "$sha.part"), target)
            fetched++
            progress(fetched, missing)
        }
        synchronized(this) {
            store(plain, File(dir, "manifest.json.part"), manifestFile)         // the switch: one rename
            cached = null
        }
        val keep = current().values.toSet()
        objects.listFiles()?.forEach { if (it.name !in keep) it.delete() }
        fetched
    }

    /**
     * Writes [bytes] to [part], waits until they are on the disk, and only then gives the file its name [target]. A
     * name without its content (the Karoo lost power just after a sync) would be kept for good: an object that is
     * there is never fetched again. A full or unwritable disk is a refusal ("storage") like any other.
     */
    private fun store(bytes: ByteArray, part: File, target: File) {
        try {
            java.io.FileOutputStream(part).use { it.write(bytes); it.fd.sync() }
        } catch (e: java.io.IOException) { part.delete(); throw DropWire.Refused("storage") }
        if (!part.renameTo(target)) throw DropWire.Refused("storage")
    }

    companion object {
        const val MAX_OBJECTS = 1000
        private val NAME = Regex("""[a-z0-9_./-]{1,64}""")
        private val OBJECT = Regex("""out/c/[0-9a-f]{40}""")
        private val SHA = Regex("""[0-9a-f]{64}""")
        fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }
    }
}
