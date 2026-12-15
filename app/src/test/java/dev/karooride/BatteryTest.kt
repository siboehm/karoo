package dev.karooride

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** What is written less often to save battery, without anything going missing: the log's flushes and the ANT scan's lines. */
class BatteryTest {
    init { useTestSetup() }

    @Test fun theLogCountsItsOwnSizeAndFlushesEveryFiveSeconds() {
        val dir = File(System.getProperty("java.io.tmpdir"), "recorder-" + System.nanoTime())
        Recorder.close(); Recorder.open(dir)
        try {
            val f = Recorder.file!!
            Recorder.rec("sound turn L Harbour Road"); Recorder.rec("route chosen name=Straße über den Berg")       // two bytes a letter in places
            Recorder.flush()
            assertEquals("what Drop may send is exactly what is on disk", f.length(), Recorder.flushed)
            assertTrue(f.length() > 60)
            // The ride loop asks once a second; the file is written every five.
            val t0 = System.currentTimeMillis()
            Recorder.rec("gps 33.3 -116.9 alt=1.0 acc=3.0 spd=5.00"); Recorder.flushIfDue(t0 + 1000); Recorder.flushIfDue(t0 + 4000)
            assertEquals(Recorder.flushed, f.length())                                  // nothing new on disk yet
            val before = f.length()
            Recorder.flushIfDue(t0 + 5100)
            assertTrue(f.length() > before); assertEquals(f.length(), Recorder.flushed)
            // A file that was there before (the app started twice in one second) is appended to, and still counted right.
            Recorder.close(); val again = File(dir, f.name).length()
            Recorder.open(dir)
            if (Recorder.file!!.name == f.name) { Recorder.rec("start version=0.1"); Recorder.flush(); assertEquals(Recorder.file!!.length(), Recorder.flushed); assertTrue(Recorder.flushed > again) }
        } finally { Recorder.close(); dir.deleteRecursively() }
    }

    @Test fun theScansLinesAreThinnedButNotTheDerailleurs() {
        val log = AntScanLog()
        fun page(n: Int) = byteArrayOf(1, 0, n.toByte(), 5, 12, 0, 0, 0)
        // The strap, four broadcasts a second, each different: one line a minute.
        var lines = 0
        for (i in 0 until 240 * 4) if (log.say("50872/120/1", 120, page(i), i * 250L)) lines++
        assertEquals(4, lines)
        // The MTB's derailleur: every change of its page, and no repeat.
        assertTrue(log.say("1034/34/5", 34, page(1), 0)); assertFalse(log.say("1034/34/5", 34, page(1), 250))
        assertTrue(log.say("1034/34/5", 34, page(2), 500)); assertTrue(log.say("1034/34/5", 34, page(1), 750))
        // A stranger's power meter riding past is still on record.
        assertTrue(log.say("59644/11/5", 11, page(9), 1000))
    }
}
