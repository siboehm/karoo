package dev.karooride

import kotlin.math.roundToInt

/**
 * The climbs of a route, found once per route ([Route.climbs]) and never changed while riding, so that "climb 2/9", its
 * foot and its top stay what they were. Everything is worked out on the route's elevation every [STEP] metres,
 * smoothed over ±[SMOOTH] of those.
 *
 * A climb is found by the drop that ends it ([DROP_ENDS]), then its foot is moved up past a shallow lead-in, to where
 * the stretch that gains most beyond [REAL_PCT] begins: without that the foot of one long mountain climb was 16 km out
 * in the valley. The top is never moved: where the road first goes down for good is where the rider can stop pushing.
 * It counts when that stretch, or all of it to the top, climbs [MIN_GAIN] at [REAL_PCT] or more: a steep climb with a
 * long shallow end is one too.
 */
class Climbs(dist: FloatArray, rawEle: FloatArray) {
    /** Smoothed elevation at 0, [STEP], 2 [STEP] … metres. */
    val ele: FloatArray = smooth(resample(dist, rawEle))
    val list: List<Climb> = find()

    /** The climb the rider is on, or the next one, at [m] metres along the route; null when none is left. */
    fun at(m: Float): Climb? = list.firstOrNull { it.topM > m }

    fun eleAt(m: Float): Float {
        if (ele.isEmpty()) return 0f
        val x = (m / STEP).coerceIn(0f, (ele.size - 1).toFloat()); val i = x.toInt().coerceAtMost(maxOf(ele.size - 2, 0))
        return if (ele.size == 1) ele[0] else ele[i] + (ele[i + 1] - ele[i]) * (x - i)
    }

    private fun find(): List<Climb> {
        val spans = ArrayList<IntArray>()
        for ((low, top) in rises()) {
            val (foot, best) = steepest(low, top)
            fun counts(end: Int) = end > foot && ele[end] - ele[foot] >= MIN_GAIN && (ele[end] - ele[foot]) / ((end - foot) * STEP) >= REAL_PCT / 100
            if (counts(best) || counts(top)) spans.add(intArrayOf(foot, top))
        }
        return spans.mapIndexed { k, s -> Climb(k + 1, spans.size, s[0], s[1], ele) }
    }

    /** Every rise of [RISE_STARTS] metres and more, from foot to top; a fall of [DROP_ENDS] ends it. */
    private fun rises(): List<Pair<Int, Int>> {
        val out = ArrayList<Pair<Int, Int>>(); val n = ele.size
        var i = 0
        while (i < n - 1) {
            var low = i; var j = i + 1
            while (j < n && ele[j] - ele[low] < RISE_STARTS) { if (ele[j] < ele[low]) low = j; j++ }
            if (j >= n) break
            var top = j
            while (j < n && ele[top] - ele[j] < DROP_ENDS) { if (ele[j] > ele[top]) top = j; j++ }
            out.add(low to top); i = j
        }
        return out
    }

    /** The stretch between [low] and [top] with the largest gain beyond [REAL_PCT] of its length. */
    private fun steepest(low: Int, top: Int): Pair<Int, Int> {
        var min = low; var foot = low; var end = low; var best = -1f
        fun s(i: Int) = ele[i] - ele[low] - REAL_PCT / 100 * STEP * (i - low)
        for (j in low..top) { if (s(j) < s(min)) min = j; if (s(j) - s(min) > best) { best = s(j) - s(min); foot = min; end = j } }
        return foot to end
    }

    companion object {
        const val STEP = 25f
        const val SMOOTH = 3
        const val RISE_STARTS = 8f
        const val DROP_ENDS = 20f
        const val MIN_GAIN = 50f
        const val REAL_PCT = 3f

        private fun resample(dist: FloatArray, ele: FloatArray): FloatArray {
            if (dist.size < 2) return FloatArray(0)
            var i = 0
            return FloatArray((dist.last() / STEP).toInt() + 1) { k ->
                val m = k * STEP
                while (i < dist.size - 2 && dist[i + 1] < m) i++
                val span = dist[i + 1] - dist[i]
                if (span <= 0f) ele[i] else ele[i] + (ele[i + 1] - ele[i]) * (m - dist[i]) / span
            }
        }
        private fun smooth(e: FloatArray) = FloatArray(e.size) { i -> val a = maxOf(0, i - SMOOTH); val b = minOf(e.size - 1, i + SMOOTH); var s = 0f; for (k in a..b) s += e[k]; s / (b - a + 1) }
    }
}

/** One climb, [number] of [count]: from grid point [foot] to [top] of the route's smoothed elevation [ele] ([Climbs]). */
class Climb(val number: Int, val count: Int, val foot: Int, val top: Int, private val ele: FloatArray) {
    val footM = foot * Climbs.STEP
    val topM = top * Climbs.STEP
    val lengthM = topM - footM
    val gainM = ele[top] - ele[foot]
    val avgPct = gainM / lengthM * 100

    /** [fromM]..[toM] along the route, at [pct] on average: one bar, one colour. */
    class Segment(val fromM: Float, val toM: Float, val pct: Float) {
        /** As it is written. */
        val percent = pct.roundToInt()
    }

    /**
     * The climb cut into stretches of 500 m (250 m on a climb up to 2.4 km), counted back from the top, so that the
     * last one always ends there; the first takes up what is left over. Both pictures of the page are drawn from these.
     */
    val segments: List<Segment> = run {
        val piece = if (lengthM > LONG_M) 20 else 10
        val cut = ArrayList<Int>(); cut.add(top)
        while (cut.last() - piece >= foot + piece * 0.6f) cut.add(cut.last() - piece)
        cut.add(foot); cut.reverse()
        cut.zipWithNext { a, b -> Segment(a * Climbs.STEP, b * Climbs.STEP, (ele[b] - ele[a]) / ((b - a) * Climbs.STEP) * 100) }
    }

    /** The stretches to draw as bars at [m]: the one the rider is on (until its last 100 m) and the next, [BARS] at most. */
    fun ahead(m: Float): List<Segment> = segments.filter { it.toM > m + 100f }.ifEmpty { segments.takeLast(1) }.take(BARS)

    /**
     * The wall still to come: the steepest stretch beyond the bars shown at [m], if it is clearly steeper than every one
     * of them ([WALL_OVER] points, and [WALL_PCT] or more); of several within a point of the steepest, the nearest.
     * Judged by the whole percents as they are written, so it agrees with the page, and it changes only when the bars do.
     */
    fun wall(m: Float): Segment? {
        val shown = ahead(m); val most = shown.maxOf { it.percent }
        val steep = segments.filter { it.fromM >= shown.last().toM && it.percent >= maxOf(most + WALL_OVER, WALL_PCT) }
        val steepest = steep.maxOfOrNull { it.percent } ?: return null
        return steep.first { it.percent >= steepest - 1 }
    }

    /**
     * Heights for the picture only, at every grid point from the foot, in the way Garmin draws a climb: 60 % of the
     * climb's average slope is taken off every stretch, so steep parts rear up and easy ones lie flat. A rise is never
     * drawn as a fall, nor a steeper stretch as a flatter one. One shape per climb: it does not change during the ride.
     */
    val drawn: FloatArray = exaggerate(FloatArray(top - foot + 1) { ele[foot + it] })
    val drawnLow = drawn.min()
    val drawnHigh = drawn.max()
    fun drawnAt(m: Float): Float { val x = ((m - footM) / Climbs.STEP).coerceIn(0f, (drawn.size - 1).toFloat()); val i = x.toInt().coerceAtMost(drawn.size - 2); return drawn[i] + (drawn[i + 1] - drawn[i]) * (x - i) }

    companion object {
        const val LONG_M = 2400f
        const val BARS = 4
        const val WALL_OVER = 3
        const val WALL_PCT = 8
        /** The rider counts as on the climb from this far before its foot. */
        const val ON_BEFORE_M = 100f

        fun exaggerate(ele: FloatArray): FloatArray {
            val average = (ele.last() - ele[0]) / (ele.size - 1)
            val out = FloatArray(ele.size)
            for (i in 1 until ele.size) { val d = ele[i] - ele[i - 1]; out[i] = out[i - 1] + if (d <= 0f) d else maxOf(0.15f * d, d - 0.6f * average) }
            return out
        }

        /** Height of a gradient's bar in design px, on one scale in every state: 60 up to 3 %, 20 more per percent, 240 from 12 %. */
        fun barHeight(pct: Float): Float = 60f + 180f * (((pct * 10).roundToInt() / 10f - 3f) / 9f).coerceIn(0f, 1f)

        /**
         * Widths for bars of [lengths] metres in [total] px: to scale, but none narrower than the number in it [needs].
         * When even that is too much, all give way alike.
         */
        fun widths(lengths: List<Float>, needs: List<Float>, total: Float): List<Float> {
            if (needs.sum() >= total) return needs.map { it * total / needs.sum() }
            val held = BooleanArray(lengths.size)
            while (true) {
                val free = total - needs.filterIndexed { i, _ -> held[i] }.sum()
                val metres = lengths.filterIndexed { i, _ -> !held[i] }.sum().coerceAtLeast(1f)
                val short = lengths.indices.firstOrNull { !held[it] && lengths[it] / metres * free < needs[it] }
                if (short == null) return lengths.mapIndexed { i, l -> if (held[i]) needs[i] else l / metres * free }
                held[short] = true
            }
        }
    }
}
