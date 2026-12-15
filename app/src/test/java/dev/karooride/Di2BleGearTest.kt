package dev.karooride

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The Road's gears from the derailleur's Bluetooth stream (2ac1). Every record here was captured (docs/shimano-di2.md). */
class Di2BleGearTest {
    init { useTestSetup() }

    private fun hex(s: String) = hexToBytes(s)
    private val was = "0006030102020c000000fbee12ffffffff"        // the first record of a link
    private val steady = "0006030102010c000000fbee12ffffffff"     // the one that follows it, repeated about four times a second
    private val later = "0006030202060c000000fbee12ffffffff"      // a later link, after some shifts
    private val t04 = "04ffff"; private val t06 = "06111200000f"; private val t01 = "01ffffffffffffff00ffffffffffff"

    @Test fun theRecordsOfALink() {
        val r = Di2BleRecords()
        var t = 1_704_756_330_577L
        val lines = ArrayList<String>()
        fun feed(h: String) { lines += r.feed(t, hex(h)); t += 240 }
        // The order after subscribing: types 04, 06, 00, three times round; one cog's difference between the first 00 and the second.
        for (h in listOf(t04, t06, was, t04, t06, steady, t04, t06, steady)) feed(h)
        assertEquals(listOf("2ac1 new 04ffff", "2ac1 new 06111200000f", "2ac1 00 $was", "gear front=1/2 rear=2/12", "2ac1 00 $was -> $steady", "gear front=1/2 rear=1/12"), lines)
        assertTrue(r.hasGear); assertTrue(r.gearInLast)
        assertEquals(listOf(1, 2, 1, 12), listOf(r.front, r.frontCount, r.rear, r.rearCount))
        // Thirteen minutes of the same record, four a second, with type 01 every thirty seconds: a line a minute, not 2,500.
        lines.clear()
        repeat(13 * 240) { i -> feed(if (i % 120 == 119) t01 else steady) }
        assertEquals(1 + 12, lines.size)
        assertEquals("2ac1 new $t01", lines.first { it.contains("new") })
        assertTrue(lines.filter { it != "2ac1 new $t01" }.all { Regex("2ac1 00 $steady still, x2\\d\\d").matches(it) })
        // The link ends: how often each came. The next link begins without a memory.
        val end = r.end()
        assertEquals("2ac1 00 x${2 + 13 * 240 - 26 + 1}, last $steady", end[0])
        assertEquals(listOf("2ac1 seen 04ffff x3", "2ac1 seen 06111200000f x3", "2ac1 seen $t01 x26"), end.drop(1))
        assertFalse(r.hasGear)
        assertEquals(listOf("2ac1 00 $later", "gear front=2/2 rear=6/12"), r.feed(t, hex(later)))
        // Not a gear: a record too short, another type, positions outside their counts.
        assertEquals(listOf("2ac1 new 0006"), r.feed(t, hex("0006"))); assertFalse(r.gearInLast)
        assertEquals("gear front=3/2 rear=6/12 (not a gear position)", r.feed(t, hex("0006030302060c000000fbee12ffffffff")).last()); assertFalse(r.gearInLast)
    }

    @Test fun whichWayTheNumbersCount() {
        // The assumption, in two lines of Di2BleRecords: 1 is the easiest (the biggest cog, the small ring), as
        // Shimano numbers gears and as its ANT profile sends them. Not settled by the data so far.
        assertTrue(Di2BleRecords.REAR_ONE_IS_BIGGEST_COG); assertTrue(Di2BleRecords.FRONT_ONE_IS_SMALL_RING)
        val r = Di2BleRecords()
        r.feed(0, hex(steady)); assertEquals(listOf(0, 0), listOf(r.modelRear, r.modelFront))            // rear 1 of 12, front 1 of 2: the lowest gear
        r.feed(1, hex(later)); assertEquals(listOf(5, 1), listOf(r.modelRear, r.modelFront))             // rear 6 of 12 on the big ring
        assertTrue(Gear(r.modelRear, r.rearCount, r.modelFront, r.frontCount).twoBy)
    }

    @Test fun theGearCellAndTheSoundsFromTheStream() {
        val g = GearTracker(); val r = Di2BleRecords()
        var t = 100_000L
        fun record(h: String): String? { t += 250; r.feed(t, hex(h)); return if (r.gearInLast) g.report(t, r.modelRear, r.rearCount, r.modelFront, r.frontCount, Di2BleRecords.FRESH_MS) else null }
        g.listening(true, t); assertEquals(GearLink.SEARCHING, g.link)
        assertNull(record(t04)); assertNull(record(was))                                                    // the first report is not a shift
        assertEquals(Gear(1, 12, 0, 2), g.gear); assertEquals(GearLink.LIVE, g.link)
        // One cog down onto the biggest, on the small ring. Under the reading above that is the lowest gear, and its sound.
        assertEquals("lowest", record(steady))
        repeat(40) { assertNull(record(steady)) }
        // Later, big ring: up the cassette to the smallest cog is the highest gear; down to the biggest is "the next shift is a front shift".
        fun at(front: Int, rear: Int) = "000603%02x02%02x0c000000fbee12ffffffff".format(front, rear)
        assertNull(record(at(2, 6))); assertNull(record(at(2, 11)))
        assertEquals("highest", record(at(2, 12)))
        assertNull(record(at(2, 2))); assertEquals("front", record(at(2, 1)))
        // The stream stops (the link is let go when riding off): three seconds later nothing is shown; nothing sounds when it is back.
        g.tick(t + 2900); assertEquals(GearLink.LIVE, g.link)
        g.tick(t + 3100); assertNull(g.gear); assertEquals(GearLink.SEARCHING, g.link)
        t += 60_000; assertNull(record(at(2, 1))); assertEquals(GearLink.LIVE, g.link)
        // A derailleur on ANT keeps its two minutes.
        val a = GearTracker(); a.listening(true, 0); a.report(1000, 3, 12, 0, 1)
        a.tick(1000 + 100_000); assertEquals(Gear(3, 12), a.gear); a.tick(1000 + GearTracker.STALE_MS + 1); assertNull(a.gear)
    }

    @Test fun theOneIndicationOfTheButtonCharacteristic() {
        // 2ac2 right after subscribing: `10 03`, two bytes; the public five-byte layout does not fit it and decodes nothing from it.
        val d = DflyBle()
        assertEquals(emptyList<Pair<Int, Int>>(), d.feed(hex("1003")))
        // What the two bytes say by that layout's bits: a short press, and a 3 nobody can name yet.
        assertEquals(DflyBle.SHORT to 3, d.two(hex("1003")))
        assertEquals(DflyBle.LONG to 1, d.two(hex("2001"))); assertEquals(0 to 3, d.two(hex("0003"))); assertNull(d.two(hex("0010000000")))
        // No number is mapped to an action until each hood button has been pressed once and seen.
        assertTrue(Di2.BLE_SWITCH_ACTION.isEmpty())
    }

    /**
     * One double press arrives as one event and counts as two presses. (Each channel's byte counts its events in the low
     * nibble. The first frame after the subscription can already be a press: do not take it for a baseline.)
     */
    @Test fun aDoublePressIsTwoPresses() {
        val d = DflyBle(); d.feed(hex("24f01af0f0"))
        assertEquals(listOf(2 to DflyBle.DOUBLE), d.feed(hex("26f04bf0f0")))
        assertEquals(listOf(1, 2, 0), listOf(DflyBle.SHORT, DflyBle.DOUBLE, DflyBle.LONG).map { d.presses(it) })
    }
}
