package dev.karooride

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The radar's notifications put together into scans ([RadarScans]). Every frame here was recorded from a Garmin
 * RearVue 820 on a road with traffic.
 */
class RadarScanTest {
    init { useTestSetup() }

    private fun hex(s: String) = hexToBytes(s)
    // Three cars behind (19 m, 52 m, 67 m); the scan needs two notifications. Then the status record of that scan.
    private val three = listOf("000c131affff051007ff80311a0c88101007fe80", "020c331a4630151007fd80")
    private val status = "060c05000025"
    // Scans 61, 62 and 63, a tenth of a second apart. Five targets in 62 and 63: one of them (id 219) already a metre
    // past the bike, four behind (45 m, 70 m, 119 m, 99 m).
    private val scan61 = listOf("00dcdb1af1bfff1007fb80dc109daf0e1007ee80", "02dce01a0ab6161007e980")
    private val scan62 = listOf("00ecdb1af097ff1007fb80dc10a0370e1007ee80", "00ece01a0626161007e980e91a7136250000ed80", "02ecea1aa5f61e0000f080")
    private val scan63 = listOf("00fcdb1af07fff1007fb80dc10a3df0d1007ee80", "00fce01a00c8151007e980e91a71ee240000ed80", "02fcea1aa4ae1e0000f080")

    private fun feed(s: RadarScans, frames: List<String>, t0: Long = 1_704_443_680_000L): List<List<Vehicle>> =
        frames.mapIndexedNotNull { i, f -> s.feed(t0 + i, hex(f)) }

    @Test fun threeCarsAreOneListNotTwo() {
        // Each notification taken as a list of its own is wrong: two cars, then one (19 m and 52 m, then 67 m).
        assertEquals(listOf(listOf(19, 52), listOf(67)), three.map { f -> RadarV2.decode(hex(f))!!.map { it.distanceM } })
        val s = RadarScans()
        assertNull(s.feed(0, hex(three[0])))                                   // the first part: not yet the road behind
        val whole = s.feed(1, hex(three[1]))!!
        assertEquals(listOf(19, 52, 67), whole.map { it.distanceM })
        assertEquals(listOf(19, 49, 51), whole.map { it.id })                   // the radar's own numbers for them
        assertEquals(listOf(1, 3, 5), whole.map { it.closingKmh })               // 0.5, 1.0, 1.5 m/s
        assertEquals(listOf(-0.1f, 1.2f, 7.0f), whole.map { Math.round(it.lateralM * 10) / 10f })
        assertNull(s.feed(2, hex(status)))                                      // a status record is no scan
        assertEquals(0, s.incomplete)
        assertEquals(48, RadarV2.scanNumber(0x0c)); assertEquals(47, RadarV2.scanNumber(0xf8))
    }

    @Test fun fiveTargetsInThreeNotifications() {
        val got = feed(RadarScans(), scan61 + scan62 + scan63)
        // One list per scan. The car that is already level (id 219, a metre past) is not "behind" and is left out.
        assertEquals(listOf(listOf(220, 224), listOf(220, 224, 233, 234), listOf(220, 224, 233, 234)), got.map { l -> l.map { it.id } })
        assertEquals(listOf(45, 70, 119, 99), got[1].map { it.distanceM })
        assertEquals(listOf(32, 41, 34, 28), got[1].map { it.closingKmh })
    }

    @Test fun aStatusRecordBetweenThePartsChangesNothing() {
        val got = feed(RadarScans(), listOf(scan62[0], status, scan62[1], scan62[2]))
        assertEquals(listOf(listOf(220, 224, 233, 234)), got.map { l -> l.map { it.id } })
    }

    @Test fun aLostNotification() {
        // The last part of scan 62 never arrives: nothing is shown for that scan (the list of scan 61 stands a tenth
        // of a second longer), and scan 63 is whole again. Never a list with the far cars missing.
        var s = RadarScans()
        assertEquals(listOf(listOf(220, 224), listOf(220, 224, 233, 234)), feed(s, scan61 + scan62.take(2) + scan63).map { l -> l.map { it.id } })
        assertEquals(1, s.incomplete)
        // Its first part lost: what arrives cannot be told from a scan with fewer vehicles. One short list, then right again.
        s = RadarScans()
        assertEquals(listOf(listOf(220, 224), listOf(224, 233, 234), listOf(220, 224, 233, 234)), feed(s, scan61 + scan62.drop(1) + scan63).map { l -> l.map { it.id } })
        // A first part, and then nothing for over a second (the link stalled): it is not joined to what comes then, whatever its number.
        s = RadarScans()
        assertNull(s.feed(0, hex(scan62[0])))
        assertEquals(listOf(234), s.feed(1500, hex(scan62[2]))!!.map { it.id })
        assertEquals(1, s.incomplete)
        // No vehicles at all: the two bytes the unit sends seven times a second on an empty road.
        assertEquals(emptyList<Vehicle>(), s.feed(1600, hex("02c0")))
        assertNull(s.feed(1700, hex("02")))
    }
}
