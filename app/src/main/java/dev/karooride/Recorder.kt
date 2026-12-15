package dev.karooride

import java.io.BufferedWriter
import java.io.File

/**
 * Append-only raw log: one line per event, `<unix ms> <kind> <rest>`. This file is the ride; everything else
 * can be recomputed from it. Written through a buffer ([flushIfDue]).
 */
object Recorder {
    private var out: BufferedWriter? = null
    private var dir: File? = null
    private var openedAt = 0L
    @Volatile var file: File? = null; private set
    @Volatile var lines = 0L; private set
    /** Size of the file after the last flush: everything before it is whole lines on disk ([Drop] sends no further). */
    @Volatile var flushed = 0L; private set
    /**
     * A file that has been open longer than this is closed, and the line being written begins a new one. A Karoo left
     * on the cable keeps one process for days, and one log file should not cover them all. RideService sets this every
     * second: a day between rides, 40 h in the middle of one.
     */
    @Volatile var rotateAfterMs = Long.MAX_VALUE

    @Synchronized fun open(dir: File) {
        if (out != null) return
        this.dir = dir
        begin(System.currentTimeMillis())
    }

    private fun begin(now: Long) {
        val dir = dir ?: return
        dir.mkdirs()
        val f = File(dir, "ride-" + java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(java.util.Date(now)) + ".log")
        val had = if (f.exists()) f.length() else 0L
        val c = Counting(java.io.FileOutputStream(f, true))            // first: if it cannot be made, the old file stays open
        val w = BufferedWriter(java.io.OutputStreamWriter(c, Charsets.UTF_8), 16 * 1024)
        try { out?.flush() } catch (e: Exception) {}
        try { out?.close() } catch (e: Exception) {}
        namedAt = maxOf(namedAt, now)
        flushed = 0L; file = f; out = w; openedAt = now               // `flushed` before `file`: Drop reads them without the lock
        counting = c; base = had; flushedAt = now
    }

    /**
     * Closes the file and begins another now (the power bench keeps a file to itself). Never a file this process has
     * written before, even within one second.
     */
    @Synchronized fun rotate() {
        if (out == null) return
        val now = maxOf(System.currentTimeMillis(), namedAt + 1000)
        try { begin(now) } catch (e: Exception) {}
    }
    /** The time the newest file is named after. */
    private var namedAt = 0L

    @Synchronized fun rec(line: String) {
        val now = System.currentTimeMillis()
        if (out != null && now - openedAt > rotateAfterMs) try { begin(now) } catch (e: Exception) { openedAt = now - rotateAfterMs + 60_000 }   // again in a minute
        // One event, one line: text from outside (sensor and route names) must not be able to start a line of its own.
        val clean = if (line.indexOf('\n') >= 0 || line.indexOf('\r') >= 0) line.replace('\n', ' ').replace('\r', ' ') else line
        try { out?.apply { write(now.toString()); write(" "); write(clean); write("\n") }; lines++ } catch (e: Exception) {}
    }

    /**
     * The log is on shared storage, where every write and every question about a file is a round trip through
     * Android's storage daemon (FUSE, in the media provider's process). So the size is counted here, not asked for,
     * and the ride loop uses [flushIfDue], which writes every [FLUSH_EVERY_MS]. A crash, a sleep, the end of a ride and
     * the sync flush at once. A process killed without warning loses up to five seconds.
     */
    @Synchronized fun flush() { try { out?.flush(); flushed = base + (counting?.n ?: 0L); flushedAt = System.currentTimeMillis() } catch (e: Exception) {} }

    /** Once a second from the ride loop. */
    fun flushIfDue(now: Long = System.currentTimeMillis()) { if (now - flushedAt >= FLUSH_EVERY_MS || now < flushedAt) flush() }
    const val FLUSH_EVERY_MS = 5_000L
    private var counting: Counting? = null
    private var base = 0L
    @Volatile private var flushedAt = 0L
    private class Counting(private val o: java.io.OutputStream) : java.io.OutputStream() {
        var n = 0L
        override fun write(b: Int) { o.write(b); n++ }
        override fun write(b: ByteArray, off: Int, len: Int) { o.write(b, off, len); n += len }
        override fun flush() = o.flush()
        override fun close() = o.close()
    }

    /** For tests: lets go of the file, so that [open] begins another. */
    @Synchronized internal fun close() { try { out?.close() } catch (e: Exception) {}; out = null; file = null; counting = null; base = 0L; flushed = 0L; lines = 0L; rotateAfterMs = Long.MAX_VALUE }
}
