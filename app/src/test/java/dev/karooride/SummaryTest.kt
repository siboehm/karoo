package dev.karooride

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SummaryTest {
    init { useTestSetup() }

    @Test fun fromACheckpoint() {
        // 2 h at a steady 200 W (7200 one-second samples, NP over 30 s windows the same), 140 bpm, 60 km, 800 m up, 790 down.
        val cp = listOf(60_000.0, 7200, 800.0, 200.0 * 7200, 7200, Math_pow4(200.0) * 7171, 7171, 790.0, 140.0 * 7200, 7200).joinToString(",")
        val s = RideSummary.of(cp, 0L, 250)!!
        assertEquals(200, s.avgW); assertEquals(200, s.npW); assertEquals(1440, s.kJ); assertEquals(1440, s.kcal)
        assertEquals(140, s.avgHr); assertEquals(800, s.ascentM); assertEquals(790, s.descentM)
        assertEquals(30.0, s.avgKmh, 1e-9)
        assertEquals(0.8, s.intensity!!, 1e-9); assertEquals(128, s.tss)       // 2 h × 0.64 × 100
    }

    @Test fun withoutPowerOrStrapNoNumbersAreMadeUp() {
        val s = RideSummary.of("8000.0,1800,90.0,0.0,0,0.0,0,95.0,0.0,0", 0L, 300)!!
        assertNull(s.avgW); assertNull(s.npW); assertNull(s.kcal); assertNull(s.tss); assertNull(s.avgHr)
    }

    @Test fun anOldCheckpointStillRestoresAndSums() {
        // A checkpoint of an older version has seven fields: no descent, no heart rate.
        val old = "6000.0,1200,50.0,240000.0,1200,0.0,0"
        val e = RideEngine(); e.restore(old)
        assertEquals(6000.0, e.distanceM, 0.0); assertEquals(0.0, e.descentM, 0.0); assertEquals(0, e.hrSamples)
        e.add(old); assertEquals(2400, e.movingS)
        assertEquals(10, e.checkpoint().split(",").size)
        assertEquals(200, RideSummary.of(old, 0L, 300)!!.avgW)
    }

    private fun Math_pow4(x: Double) = x * x * x * x
}
