package dev.karooride

/**
 * The Varia's target stream (characteristic 6a4e3204). Pure Kotlin. The framing was worked out from 21,075 recorded
 * notifications and is written up in docs/varia-rearvue-820.md, "V2" (tools/radar/radar.py reads the same stream
 * from a ride's log):
 *
 *  - byte 0: 0x06 a status record; 0x02 the last (or only) part of a scan's target list; 0x00 a part that another
 *    follows. A notification holds 20 bytes, which is two targets: a scan with three or more vehicles comes as
 *    several notifications (28 % of the scans with targets in that recording).
 *  - byte 1: the scan's number, 6 bits ([scanNumber]); every part of a scan carries the same one.
 *  - then 9 bytes a target: id, class, 24 bits little-endian holding x (bits 0-10, signed, 0.1 m to the side) and
 *    y (bits 11-23, signed, 0.1 m behind the bike), length and width (0.25 m), vy (signed, 0.5 m/s; negative is
 *    closing), 0x80.
 */
object RadarV2 {
    const val STATUS = 0x06
    const val LAST = 0x02
    const val MORE = 0x00

    fun scanNumber(b: Int): Int = (b shr 4) or ((b and 0x0c) shl 2)

    /**
     * The vehicles in one notification that are still behind the bike (y > 0: the unit keeps a vehicle until it is a
     * few metres past), or null for a status record and for bytes that are no target list. One notification is not
     * the road: [RadarScans] puts the parts of a scan together.
     */
    fun decode(v: ByteArray): List<Vehicle>? {
        if (v.size < 2) return null
        val kind = v[0].toInt() and 0xff
        if (kind != LAST && kind != MORE) return null
        if ((v.size - 2) % 9 != 0) return null
        val out = ArrayList<Vehicle>()
        for (i in 0 until (v.size - 2) / 9) {
            val o = 2 + 9 * i
            val packed = (v[o + 2].toInt() and 0xff) or ((v[o + 3].toInt() and 0xff) shl 8) or ((v[o + 4].toInt() and 0xff) shl 16)
            var x = packed and 0x7ff; if (x and 0x400 != 0) x -= 0x800
            var y = (packed shr 11) and 0x1fff; if (y and 0x1000 != 0) y -= 0x2000
            val closingMs = -v[o + 7] * 0.5
            if (y > 0) out.add(Vehicle((y * 0.1).toInt(), (closingMs * 3.6).toInt().coerceAtLeast(0), id = v[o].toInt() and 0xff, lateralM = x * 0.1f))
        }
        return out
    }
}

/**
 * Puts the notifications of the target stream together into scans: the whole list of vehicles behind the bike as
 * the radar saw it at one moment. Taking every notification for the whole list is wrong with three or more vehicles:
 * the page then shows the first two or the rest, whichever came last, and "nearest" can be the third car.
 *
 * [feed] returns the list when a notification completes a scan, and null otherwise (a part that is followed by
 * another, a status record). A scan whose last part never arrives is given up when the next scan begins, or after
 * [STALE_MS]: nothing is returned for it, so the list before it stands for one scan longer (a tenth of a second)
 * rather than a list with vehicles missing being shown. A lost *first* part cannot be told from a scan with fewer
 * vehicles; it gives one short list, replaced by the next scan.
 */
class RadarScans {
    companion object { const val STALE_MS = 1000L }
    private val pending = ArrayList<Vehicle>()
    private var pendingScan = -1
    private var pendingAt = 0L
    /** Scans given up because their last part did not come. */
    var incomplete = 0; private set

    fun feed(now: Long, v: ByteArray): List<Vehicle>? {
        val part = RadarV2.decode(v) ?: return null
        val scan = RadarV2.scanNumber(v[1].toInt() and 0xff)
        if (pendingScan != -1 && (scan != pendingScan || now - pendingAt > STALE_MS)) { pending.clear(); pendingScan = -1; incomplete++ }
        if ((v[0].toInt() and 0xff) == RadarV2.MORE) {
            if (pendingScan == -1) { pendingScan = scan; pendingAt = now }
            pending.addAll(part)
            return null
        }
        if (pendingScan == -1) return part
        val whole = pending + part
        pending.clear(); pendingScan = -1
        return whole
    }
}
