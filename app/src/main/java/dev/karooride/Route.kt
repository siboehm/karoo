package dev.karooride

import org.json.JSONObject

/** A planned route: points with elevation and distance along it, and its turn cues. Chosen in the route picker ([Routes]). */
class Route(val name: String, val lat: DoubleArray, val lon: DoubleArray, val ele: FloatArray, val dist: FloatArray, val cues: List<Cue> = emptyList(),
            /**
             * A time estimate that came with the route: moving seconds for the whole of it, and from the start to each full
             * kilometre ([kmS][k] at k km). 0 / null: none.
             */
            val timeS: Int = 0, val kmS: IntArray? = null) {
    /** Estimated moving seconds from the start to [metres] along the route: between the kilometre marks, and from the last mark to the end, in a straight line. */
    fun estimateAt(metres: Float): Float {
        val marks = kmS ?: return 0f
        if (timeS <= 0 || marks.isEmpty() || lengthM <= 0f) return 0f
        val m = metres.coerceIn(0f, lengthM)
        val k = (m / 1000f).toInt().coerceAtMost(marks.size - 1)
        val from = k * 1000f
        val (to, toS) = if (k + 1 < marks.size && (k + 1) * 1000f <= lengthM) (k + 1) * 1000f to marks[k + 1].toFloat() else lengthM to timeS.toFloat()
        return if (to <= from) marks[k].toFloat() else marks[k] + (toS - marks[k]) * (m - from) / (to - from)
    }

    /**
     * Estimated moving seconds from point [index] to the end, or -1 without an estimate or off the route. Once
     * [PACE_AFTER_M] of the route are behind, the estimate is stretched or shrunk by how today is going: the ride's
     * moving time so far ([movingS]) over the estimate to here, held within [PACE_MIN]..[PACE_MAX].
     */
    fun timeToGoS(index: Int, movingS: Int): Int {
        if (index < 0 || index >= size || timeS <= 0 || kmS == null) return -1
        val here = estimateAt(dist[index])
        val pace = if (dist[index] >= PACE_AFTER_M && here > 0f && movingS > 0) (movingS / here).coerceIn(PACE_MIN, PACE_MAX) else 1f
        return Math.round((timeS - here).coerceAtLeast(0f) * pace)
    }

    /** A place on the route where the rider has to choose: [kind] is S, SL, SR, L, R, UL, UR, TOP or END. */
    class Cue(val index: Int, val kind: String, val name: String) {
        /** Straight-on cues in the data are only street-name changes; they are not worth a prompt. */
        val isTurn get() = kind != "TOP" && kind != "END" && kind != "S"
    }

    /** The first cue ahead of point [from], or null. */
    fun nextCue(from: Int, turnsOnly: Boolean = true): Cue? = cues.firstOrNull { it.index > from && (!turnsOnly || it.isTurn) }

    /** Elevation at [metres] along the route, interpolated. */
    fun eleAt(metres: Float): Float {
        if (size == 0) return 0f
        if (metres <= dist[0]) return ele[0]
        if (metres >= lengthM) return ele[size - 1]
        var lo = 0; var hi = size - 1
        while (hi - lo > 1) { val mid = (lo + hi) / 2; if (dist[mid] <= metres) lo = mid else hi = mid }
        val span = dist[hi] - dist[lo]
        return if (span <= 0f) ele[lo] else ele[lo] + (ele[hi] - ele[lo]) * (metres - dist[lo]) / span
    }

    /** The route's climbs, worked out once (at loading, off the main thread). */
    val climbs: Climbs by lazy { Climbs(dist, ele) }

    val size get() = lat.size
    /**
     * [index] as a place on this route, or -1 if it cannot be one. The pages draw a [RideState] against the route in
     * memory, and for up to a second after another route is chosen the state's place is still one on the route before.
     */
    fun place(index: Int): Int = if (index < size) index else -1
    val lengthM get() = if (size == 0) 0f else dist[size - 1]

    /** Total climbing from point [from] to the end, counting rises only. */
    fun ascentAfter(from: Int): Float { var a = 0f; for (i in maxOf(from, 0) + 1 until size) if (ele[i] > ele[i - 1]) a += ele[i] - ele[i - 1]; return a }

    // --- Where the rider is on the route: what [locate] remembers from one call to the next. [forget] starts afresh. ---
    private var last = -1
    private var riddenAtLast = 0.0
    /** The furthest along the route the rider has been placed, in metres; -1 before the first time. */
    private var furthestM = -1f
    /** The route passes within reach, but at a place well behind [furthestM] and not in the direction of travel: not (yet) back on it. */
    private var unconfirmed = false
    /** The direction of travel, as a unit vector (east, north) over the last [TRAVEL_M] ridden; (0, 0) while it is not known. */
    private var goE = 0.0
    private var goN = 0.0
    private var fromLat = Double.NaN
    private var fromLon = 0.0
    private var fromRidden = 0.0
    private var sounded = -1
    /**
     * Whether, at the last [locate], the rider was travelling along the route in the route's own direction: not
     * across it, not against it, not on a road beside it the other way. Turns are announced only then.
     */
    var advancing = false; private set
    fun forget() { last = -1; furthestM = -1f; unconfirmed = false; goE = 0.0; goN = 0.0; fromLat = Double.NaN; advancing = false; sounded = -1 }

    /** Keeps the direction of travel: from where the rider was [TRAVEL_M] of riding ago to where the rider is now. Standing (nothing ridden) leaves it as it was. */
    private fun travel(latitude: Double, longitude: Double, riddenM: Double) {
        if (fromLat.isNaN() || riddenM < fromRidden) { fromLat = latitude; fromLon = longitude; fromRidden = riddenM; return }
        if (riddenM - fromRidden < TRAVEL_M) return
        val n = (latitude - fromLat) * 110_540.0; val e = (longitude - fromLon) * 111_320.0 * Math.cos(Math.toRadians(latitude))
        val len = Math.hypot(e, n)
        if (len >= TRAVEL_M / 2) { goE = e / len; goN = n / len }
        fromLat = latitude; fromLon = longitude; fromRidden = riddenM
    }

    /** How the direction of travel compares with the route's own at point [i]: 1 along it, -1 against it, 0 across it or while the direction is not known. */
    private fun along(i: Int): Double {
        if (goE == 0.0 && goN == 0.0) return 0.0
        var a = i; while (a > 0 && dist[i] - dist[a] < 15f) a--
        var b = i; while (b < size - 1 && dist[b] - dist[i] < 15f) b++
        val n = (lat[b] - lat[a]) * 110_540.0; val e = (lon[b] - lon[a]) * 111_320.0 * Math.cos(Math.toRadians(lat[i]))
        val len = Math.hypot(e, n)
        return if (len < 1.0) 0.0 else (e * goE + n * goN) / len
    }

    /** The answer of [locate] for point [i]: off the route while the place is [unconfirmed]. */
    private fun placed(i: Int, offM: Double): Pair<Int, Int> {
        advancing = along(i) > AGREE
        if (unconfirmed) return -1 to offM.toInt()
        if (dist[i] > furthestM) furthestM = dist[i]
        return i to offM.toInt()
    }

    /**
     * Index of the route point nearest to the rider, preferring to continue forward from the previous answer so
     * an out-and-back does not snap to the wrong leg. Returns (index, metres off the route); index -1 off the route.
     */
    fun locate(latitude: Double, longitude: Double, riddenM: Double): Pair<Int, Int> {
        if (size == 0) return -1 to 0
        travel(latitude, longitude, riddenM)
        // Before setting off: a recorded route often starts a little way down the road and ends back at the door, so
        // the rider stands nearer its end than its start. Until something has been ridden, that place means the start: the
        // nearest point of the route's first stretch (no further along it than could have been ridden), so that a turn in
        // the first metres is counted down like any other.
        if (riddenM < 300 && metres(latitude, longitude, lat[0], lon[0]) < 150) {
            var bi = 0; var best = Double.MAX_VALUE
            for (i in 0 until size) { if (dist[i] > riddenM + 150) break; val d = metres(latitude, longitude, lat[i], lon[i]); if (d < best) { best = d; bi = i } }
            last = bi; riddenAtLast = riddenM; unconfirmed = false
            return placed(bi, 0.0)
        }
        if (last >= 0 && !unconfirmed) {
            // Where along the route we expect to be: the last match plus what has been ridden since. On a road
            // ridden in both directions the two legs are equally near; the expected progress tells them apart.
            val expected = dist[last] + (riddenM - riddenAtLast)
            var bi = -1; var best = Double.MAX_VALUE; var bd = 0.0
            for (i in maxOf(0, last - 30)..minOf(size - 1, last + 150)) {
                val d = metres(latitude, longitude, lat[i], lon[i])
                if (d >= 60) continue
                val g = dist[i] - expected
                val score = d + if (g >= 0) 0.3 * g else 2.0 * -g
                if (score < best) { best = score; bi = i; bd = d }
            }
            if (bi >= 0) { last = bi; riddenAtLast = riddenM; return placed(bi, bd) }
        }
        // Lost or just started: of all the places the route passes close by (an out-and-back passes twice), those
        // that run the way the rider is going, if any do; and of those the one whose distance along the route best
        // matches how far we have ridden.
        var nearest = Double.MAX_VALUE
        val d = DoubleArray(size) { metres(latitude, longitude, lat[it], lon[it]).also { m -> if (m < nearest) nearest = m } }
        if (nearest >= 60) { last = -1; unconfirmed = false; advancing = false; return -1 to nearest.toInt() }
        val reach = maxOf(nearest + 25, 59.0)
        var sameWay = false
        for (i in 0 until size) if (d[i] <= reach && along(i) > AGREE) { sameWay = true; break }
        var bi = -1; var bestGap = Double.MAX_VALUE
        for (i in 0 until size) if (d[i] <= reach && (!sameWay || along(i) > AGREE)) { val gap = kotlin.math.abs(dist[i] - riddenM); if (gap < bestGap) { bestGap = gap; bi = i } }
        last = bi; riddenAtLast = riddenM
        // Coming within reach of a part of the route that lies well behind what has been ridden (the way out, passed
        // again on the way home) is not being back on it: only riding along it is. Seen on a ride: twelve seconds 57 m
        // beside the outbound leg, the other way, put the rider 30 km back and announced its turn again.
        unconfirmed = dist[bi] < furthestM - REJOIN_BEHIND_M && !sameWay
        return placed(bi, d[bi])
    }

    /**
     * The turn to announce now, or null: the next turn after point [index] once it is within [withinM] metres, once
     * per approach, and only while the rider is [advancing] along the route. Being near a turn is not enough.
     */
    fun cueToSound(index: Int, withinM: Int): Cue? {
        if (index < 0 || index >= size || !advancing) return null
        val cue = nextCue(index) ?: return null
        if (cue.index == sounded || (dist[cue.index] - dist[index]).toInt() > withinM) return null
        sounded = cue.index
        return cue
    }

    companion object {
        const val PACE_AFTER_M = 5000f
        const val PACE_MIN = 0.8f
        const val PACE_MAX = 1.25f
        /** Metres of riding over which the direction of travel is taken. */
        const val TRAVEL_M = 12.0
        /** Cosine of the angle between travel and route (60 degrees) within which the rider counts as riding along it. */
        const val AGREE = 0.5
        /** A place this far behind the furthest point reached is taken only when the rider is riding along it. */
        const val REJOIN_BEHIND_M = 300f
        /** Seconds as "3:10" (hours:minutes), for time to go. */
        fun hm(seconds: Int): String = "%d:%02d".format(seconds / 3600, seconds / 60 % 60)
        val EMPTY = Route("", DoubleArray(0), DoubleArray(0), FloatArray(0), FloatArray(0))
        /** A route from its JSON: `name`, `points` [[lat, lon, ele_m, dist_m], ...] and `cues` [[point index, kind, way name], ...] or null. */
        fun parse(json: String): Route {
            val o = JSONObject(json)
            val p = o.getJSONArray("points")
            val n = p.length()
            val cues = ArrayList<Cue>()
            o.optJSONArray("cues")?.let { c -> for (i in 0 until c.length()) { val q = c.getJSONArray(i); if (q.getInt(0) in 0 until n) cues.add(Cue(q.getInt(0), q.getString(1), q.optString(2))) } }
            val marks = o.optJSONArray("km_s")?.let { k -> IntArray(k.length()) { k.getInt(it) } }
            val r = Route(o.optString("name"), DoubleArray(n), DoubleArray(n), FloatArray(n), FloatArray(n), cues, if (marks == null) 0 else o.optInt("time_s"), marks)
            for (i in 0 until n) { val q = p.getJSONArray(i); r.lat[i] = q.getDouble(0); r.lon[i] = q.getDouble(1); r.ele[i] = q.getDouble(2).toFloat(); r.dist[i] = q.getDouble(3).toFloat() }
            return r
        }
    }
}
