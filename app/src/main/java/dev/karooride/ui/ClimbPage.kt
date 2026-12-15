package dev.karooride.ui

import android.graphics.Paint
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import dev.karooride.Climb
import dev.karooride.RideState
import dev.karooride.Route
import kotlin.math.roundToInt

/**
 * The colour of a gradient, the app's one scale for it: pale to dark red, one shade per whole percent, with the steps
 * widest between 5 and 11 %, where a climb is paced. Grey under 2 %. Not the power zones' colours: green on this page
 * is power. At night the pale end is the dark one, so that the steepest stands out on black too.
 */
fun gradeColor(pct: Float, night: Boolean = false): Color {
    val p = pct.roundToInt().coerceAtMost(17)
    if (p < 2) return if (night) Color(0xFF2E3436) else Color(0xFFDFE3DE)
    val stops = if (night) NightStops else DayStops
    val k = stops.indexOfLast { it.first <= p }.coerceAtMost(stops.size - 2)
    val (a, from) = stops[k]; val (b, to) = stops[k + 1]
    fun mix(shift: Int): Int { val u = from shr shift and 255; val v = to shr shift and 255; return (u + (v - u) * (p - a) / (b - a).toFloat()).roundToInt() }
    return Color(mix(16), mix(8), mix(0))
}
private val DayStops = listOf(2 to 0xFAE4BE, 5 to 0xF7BE69, 7 to 0xF08C32, 9 to 0xDA5023, 11 to 0xB21E24, 14 to 0x690C1C, 17 to 0x3A0612)
private val NightStops = listOf(2 to 0x38332C, 3 to 0x4A3E2A, 5 to 0x826024, 7 to 0xB8741A, 8 to 0xBC581A, 9 to 0xC4441C, 11 to 0xD0222C, 14 to 0xEA2C4C, 17 to 0xFF6A7C)
/** The number on a bar of that colour. */
private fun gradeInk(fill: Color): Color = if (fill.luminance() > 0.24f) OnLight else OnDark

/**
 * The climbing page. What a number is must never hang on a small label, and nothing moves: every reading has its place,
 * and its sign or word is never smaller than [READ_MIN] (only units are, at 42). Four states that cannot be taken for
 * each other:
 * - before a climb, a band in the page's opposite colour, "CLIMB 2/9 IN 4.2 km";
 * - on a climb, metres still to climb (▲), distance to the top (flag), the next stretches as bars, how far off the wall
 *   is if one waits beyond them ([Climb.wall]), and the whole climb to scale;
 * - after the last climb, that state in words and the measured gradient;
 * - without a route or off it, the same with its own words.
 *
 * Drawn on one canvas in design pixels of the whole screen (480 × 800).
 */
@Composable
fun ClimbPage(state: RideState, palette: Palette, route: Route, pager: Int) = RideScreen(state, palette) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val paint = remember {
        val font = try { androidx.core.content.res.ResourcesCompat.getFont(context, dev.karooride.R.font.barlow_condensed_bold) } catch (e: Exception) { android.graphics.Typeface.DEFAULT_BOLD }
        Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = font; fontFeatureSettings = "tnum" }
    }
    val i = route.place(state.routeIndex)
    val u = LocalU.current
    Box(Modifier.weight(1f).fillMaxWidth()) {
        Canvas(Modifier.fillMaxSize()) {
            val unit = u.toPx()
            withTransform({ scale(unit, unit, Offset.Zero); translate(0f, -PAGE_TOP) }) {
                val pen = Pen(this, paint, palette, size.width / unit)
                pen.power(state.powerReading())
                val here = if (i >= 0) route.dist[i] else 0f
                val climb = if (i >= 0) route.climbs.at(here) else null
                when {
                    climb == null -> pen.noClimb(state, route, i)
                    here < climb.footM - Climb.ON_BEFORE_M -> pen.before(climb, climb.footM - here)
                    else -> {
                        val m = maxOf(here, climb.footM)
                        pen.on(climb, m, climb.topM - here, route.climbs.eleAt(climb.topM) - route.climbs.eleAt(m), if (state.slotTaken()) null else climb.wall(m))
                    }
                }
            }
        }
        // The one place for a turn, a workout or an offer; when it is free the canvas may show the wall ahead there.
        // Nothing else moves for it.
        Box(Modifier.offset(y = px(SLOT_TOP - PAGE_TOP)).fillMaxWidth().height(px(SLOT_H))) { StripSlot(state, slot = true) }
    }
    Pager(pager)
}

/** Where the page begins, under the top bar and its rule. */
private const val PAGE_TOP = BAR + 1f
private const val SLOT_TOP = 352f
private const val LEFT = 10f
private const val WIDE = 432f
private const val RIGHT = 440f
/** From the flag's pole to the number behind it. */
private const val FLAG = 50f
private const val UNIT = 42f
private val NightBand = Color(0xFF70777B)

/** Draws in design pixels of the whole screen; text stands on its baseline. */
private class Pen(val scope: DrawScope, val paint: Paint, val palette: Palette, val pageWidth: Float) {
    fun wide(text: String, size: Float): Float { paint.textSize = size; return paint.measureText(text) }
    fun text(text: String, x: Float, y: Float, size: Float, color: Color = palette.ink) {
        paint.textSize = size; paint.color = color.toArgb(); scope.drawContext.canvas.nativeCanvas.drawText(text, x, y, paint)
    }
    fun box(x: Float, y: Float, w: Float, h: Float, color: Color) = scope.drawRect(color, Offset(x, y), Size(w, h))

    fun pairWide(n: String, unit: String, size: Float, unitSize: Float = UNIT) = wide(n, size) + if (unit.isEmpty()) 0f else 5 + wide(unit, unitSize)
    /** A number and its unit, from [x] on, or up to it with [end]. Returns where it begins. */
    fun pair(x: Float, y: Float, size: Float, n: String, unit: String, unitSize: Float = UNIT, end: Boolean = false, color: Color = palette.ink, unitColor: Color = palette.dim): Float {
        val from = if (end) x - pairWide(n, unit, size, unitSize) else x
        text(n, from, y, size, color); if (unit.isNotEmpty()) text(unit, from + wide(n, size) + 5, y, unitSize, unitColor)
        return from
    }
    /** "Metres up". */
    fun triangle(x: Float, y: Float, side: Float) = scope.drawPath(Path().apply { moveTo(x, y); lineTo(x + side, y); lineTo(x + side / 2, y - side * 0.9f); close() }, palette.ink)
    /** "To the top". */
    fun flag(x: Float, y: Float, h: Float) {
        scope.drawLine(palette.ink, Offset(x, y), Offset(x, y - h), h * 0.11f)
        scope.drawPath(Path().apply { moveTo(x, y - h); lineTo(x + h * 0.75f, y - h * 0.73f); lineTo(x, y - h * 0.46f); close() }, palette.ink)
    }

    /** Power in its zone's colour, or what has its place ([powerReading]). */
    fun power(r: Reading) {
        val tone = palette.tone(r.color)
        box(0f, PAGE_TOP, pageWidth, 130f, tone.fill)
        if (palette.night) box(0f, PAGE_TOP + 129f, pageWidth, 1f, palette.rule)
        val side = r.side.uppercase(); val sideFrom = 438 - wide(side, 56f)
        text(side, sideFrom, 110f, 56f, tone.ink)
        var size = 136f
        while (size > 100f && 14 + wide(r.value, size) + 8 + wide(r.unit, 52f) > sideFrom - 8) size -= 4f
        text(r.value, 14f, 168f, size, tone.ink)
        text(r.unit, 14 + wide(r.value, size) + 8, 168f, 52f, tone.label)
    }

    /** The climb is still ahead: a band in the page's opposite colour, so that its kilometres are not read as kilometres to the top. */
    fun before(climb: Climb, inM: Float) {
        // At night a grey one, dimmer than any type: the power stays the brightest thing.
        val band = if (palette.night) NightBand else palette.ink
        box(0f, 185f, pageWidth, 162f, band)
        text("CLIMB ${climb.number}/${climb.count} IN", 16f, 239f, 54f, palette.bg)
        val (d, unit) = distance(inM)
        pair(14f, 335f, 118f, d, unit, 60f, color = palette.bg, unitColor = palette.bg)
        triangle(14f, 490f, 32f)
        pair(50f, 490f, 88f, whole(climb.gainM), "m")
        pair(RIGHT, 490f, 88f, whole(climb.avgPct) + "%", "", end = true)
        profile(climb, climb.footM, 522f, 716f)
        // How long it is, as the dimension of the picture above.
        val (l, lu) = distance(climb.lengthM); val w = pairWide(l, lu, 56f); val mid = LEFT + WIDE / 2
        for ((a, b) in listOf(LEFT to mid - w / 2 - 14, mid + w / 2 + 14 to LEFT + WIDE)) scope.drawLine(palette.ink, Offset(a, 746f), Offset(b, 746f), 3.5f)
        for (x in listOf(LEFT, LEFT + WIDE)) scope.drawLine(palette.ink, Offset(x, 728f), Offset(x, 764f), 3.5f)
        pair(mid - w / 2, 766f, 56f, l, lu)
    }

    fun on(climb: Climb, m: Float, toTopM: Float, upM: Float, wall: Climb.Segment?) {
        text("CLIMB ${climb.number}/${climb.count}", 14f, 246f, 64f)
        // What is left, up and along, at one size; a fourth digit makes both a little smaller.
        val up = whole(upM.coerceAtLeast(0f)); val (d, unit) = distance(toTopM)
        var size = 92f
        while (size > 60f && 50 + pairWide(up, "m", size) + 24 + FLAG + pairWide(d, unit, size) > RIGHT) size -= 2f
        triangle(14f, 336f, 30f); pair(50f, 336f, size, up, "m")
        flag(pair(RIGHT, 336f, size, d, unit, end = true) - FLAG, 336f, 56f)
        if (wall != null) {
            val label = "${wall.percent}%"; val fill = gradeColor(wall.pct, palette.night); val w = wide(label, 60f) + 20
            box(LEFT, SLOT_TOP - 2, w, 58f, fill); text(label, LEFT + 10, SLOT_TOP + 48, 60f, gradeInk(fill))
            val (wd, wu) = distance(wall.fromM - m); text("IN $wd $wu", LEFT + w + 16, SLOT_TOP + 48, 60f)
        }
        bars(climb, m)
        profile(climb, m, 676f, 778f)
        // Where the wall is: a small pointer onto its stretch.
        if (wall != null) {
            val c = x(climb, (wall.fromM + wall.toM) / 2).coerceAtMost(LEFT + WIDE - 9)
            val tip = (0..4).minOf { y(climb, climb.drawnAt(climb.footM + (c - 9 + it * 4.5f - LEFT) / WIDE * climb.lengthM), 676f, 778f) } - 4
            scope.drawPath(Path().apply { moveTo(c, tip); lineTo(c - 9, tip - 15); lineTo(c + 9, tip - 15); close() }, palette.ink)
        }
        // The rider: a ring on the road.
        val at = Offset(x(climb, m).coerceIn(20f, LEFT + WIDE - 8), y(climb, climb.drawnAt(m), 676f, 778f))
        scope.drawCircle(palette.bg, 11f, at); scope.drawCircle(palette.ink, 11f, at, style = Stroke(7f))
    }

    /** The stretch the rider is on and the next ones, each as high as it is steep. */
    private fun bars(climb: Climb, m: Float) {
        val ahead = climb.ahead(m); val gap = 4f; val total = WIDE + gap
        val labels = ahead.map { "${it.percent}%" }
        // As large as fits all of them; four of two digits fit at 56.
        var size = 68f
        while (size > 56f && labels.sumOf { (wide(it, size) + 12 + gap).toDouble() } > total) size -= 1f
        val widths = Climb.widths(ahead.map { it.toM - maxOf(it.fromM, m) }, labels.map { wide(it, size) + 12 + gap }, total)
        var x = LEFT
        for ((k, s) in ahead.withIndex()) {
            val w = widths[k] - gap; val h = Climb.barHeight(s.pct); val fill = gradeColor(s.pct, palette.night)
            box(x, BARS_BASE - h, w, h, fill)
            text(labels[k], x + (w - wide(labels[k], size)) / 2, BARS_BASE - 8, size, gradeInk(fill))
            x += widths[k]
        }
    }

    private fun x(climb: Climb, m: Float) = LEFT + WIDE * (m - climb.footM) / climb.lengthM
    private fun y(climb: Climb, v: Float, top: Float, base: Float) = base - 14 - (base - top - 20) * (v - climb.drawnLow) / (climb.drawnHigh - climb.drawnLow).coerceAtLeast(1f)

    /** The whole climb ([Climb.drawn]) between [top] and [base]: coloured from [m] on, the ridden part only its line. */
    private fun profile(climb: Climb, m: Float, top: Float, base: Float) {
        fun line(from: Float, to: Float, path: Path, first: Boolean) {
            val step = dev.karooride.Climbs.STEP
            var a = from; var start = first
            while (true) {
                val px = x(climb, a); val py = y(climb, climb.drawnAt(a), top, base)
                if (start) path.moveTo(px, py) else path.lineTo(px, py); start = false
                if (a >= to) break
                a = minOf(to, (kotlin.math.floor(a / step) + 1) * step)
            }
        }
        for (s in climb.segments) if (s.toM > m) {
            val from = maxOf(s.fromM, m); val color = gradeColor(s.pct, palette.night)
            val area = Path().apply { moveTo(x(climb, from), base); line(from, s.toM, this, false); lineTo(x(climb, s.toM), base); close() }
            scope.drawPath(area, color); scope.drawPath(area, color, style = Stroke(0.7f))      // the stroke closes the seam between two of one colour
        }
        scope.drawPath(Path().apply { line(climb.footM, climb.topM, this, true) }, palette.ink, style = Stroke(3.5f, join = StrokeJoin.Round))
        scope.drawLine(palette.ink, Offset(LEFT, base), Offset(LEFT + WIDE, base), 2f)
    }

    /** No climb to show: which case it is, in words; what is known all the same; and the gradient as the Karoo measures it. */
    fun noClimb(state: RideState, route: Route, i: Int) {
        fun row(y: Float, word: String, n: String, unit: String) { text(word, 14f, y, 56f); pair(RIGHT, y, 88f, n, unit, end = true) }
        when {
            i >= 0 -> {
                text("NO CLIMBS LEFT", 14f, 246f, 56f)
                val (d, unit) = distance((route.lengthM - route.dist[i]).coerceAtLeast(0f)); row(336f, "TO GO", d, unit)
            }
            route.size > 1 -> {
                text(if (state.hasFix) "OFF ROUTE" else "NO GPS", 14f, 246f, 56f)
                if (state.hasFix && state.offRouteM > 0) { val (d, unit) = distance(state.offRouteM.toFloat()); pair(RIGHT, 246f, 72f, d, unit, end = true) }
                row(336f, "ALTITUDE", whole(state.altitudeM), "m")
            }
            else -> { text("NO ROUTE", 14f, 246f, 56f); row(336f, "ALTITUDE", whole(state.altitudeM), "m") }
        }
        row(496f, "CLIMBED", "${state.ascentM}", "m")
        val pct = state.gradePct.toFloat(); val h = Climb.barHeight(pct)
        text("NOW", 14f, 766f, 56f)
        text(whole(pct) + "%", 130f, 766f, 120f)
        box(LEFT + WIDE - 110, 766 - h, 110f, h, gradeColor(pct, palette.night))
    }

    private companion object { const val BARS_BASE = 656f }
}

/** A distance: metres to the nearest 10 below a kilometre, one decimal up to 10 km, whole kilometres beyond. */
fun distance(m: Float): Pair<String, String> = when {
    m >= 9950 -> whole(m / 1000) to "km"
    m >= 995 -> "%.1f".format(java.util.Locale.US, m / 1000) to "km"
    else -> "${(m / 10).roundToInt() * 10}" to "m"
}
