package dev.karooride

import java.io.File

/**
 * Routes and workouts put on the Karoo from a computer, without any server: `./dev route <file.json>` and `./dev workout
 * <file.json>` copy a file into `files/routes` or `files/workouts` in the app's folder and send the broadcast
 * `dev.karooride.FILES`. A file is listed beside whatever the server has sent ([DropInbox]); its id is "file:<name>".
 * The route format is [Route.parse]'s (`tools/mapdata` makes one from a GPX), the workout format [Workouts.parse]'s.
 */
object LocalFiles {
    /** The app's folder on the shared storage; null in tests that need no files. */
    @Volatile var dir: File? = null
    const val PREFIX = "file:"

    private fun files(kind: String): List<File> = (dir?.let { File(it, kind) }?.listFiles() ?: emptyArray()).filter { it.isFile && it.name.endsWith(".json") }.sortedBy { it.name }
    fun ids(kind: String): List<String> = files(kind).map { PREFIX + it.name }
    private fun file(kind: String, id: String): File? = files(kind).firstOrNull { PREFIX + it.name == id }
    fun text(kind: String, id: String): String? = try { file(kind, id)?.readText() } catch (e: Exception) { null }
    /** Changes when the file is replaced. */
    fun version(kind: String, id: String): String? = file(kind, id)?.let { "${it.length()}-${it.lastModified()}" }
    /** When it was put there, as the ISO time the route list sorts by. */
    fun added(kind: String, id: String): String = file(kind, id)?.let { java.time.Instant.ofEpochMilli(it.lastModified()).toString() } ?: ""
}
