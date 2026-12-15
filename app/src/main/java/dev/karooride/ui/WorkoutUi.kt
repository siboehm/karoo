package dev.karooride.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import dev.karooride.WorkoutEngine
import dev.karooride.WorkoutEngine.Phase
import dev.karooride.WorkoutSnap
import dev.karooride.WorkoutStep
import dev.karooride.Zones

/**
 * What a workout looks like while it is ridden. There is no workout page: on the data page the power block
 * becomes the [WorkoutBlock]; on the map and climb pages the power cell is coloured by the target and a
 * [WorkoutStrip] takes the turn strip's place (the turn strip has it back when a turn is close).
 *
 * The colour answers one question, "am I on target": blue under, green in, orange over; grey while an interval
 * waits to be started or is on hold. By day it fills the block, as the power zone does; at night it is in the
 * number. The gauge says by how much: the target band on a scale of watts, and a needle.
 */
fun workoutColor(w: WorkoutSnap, indoor: Boolean = false): Color = when {
    w.phase == Phase.READY || w.phase == Phase.HOLD || (indoor && !w.running) -> WorkoutWait
    w.side < 0 -> WorkoutUnder
    w.side > 0 -> WorkoutOver
    else -> WorkoutIn
}

/**
 * Minutes and seconds; from an hour on hours and minutes (a long endurance step), which [hours] says so that a small
 * "h" can follow.
 */
fun stepClock(s: Int): String = if (hours(s)) "%d:%02d".format(s / 3600, s / 60 % 60) else "%d:%02d".format(s / 60, s % 60)
fun hours(s: Int) = s >= 3600
/** A length of time inside a caption: [stepClock], and from an hour on it says so ("1:35 h" must not read as 95 seconds). */
fun stepSpan(s: Int): String = stepClock(s) + if (hours(s)) " h" else ""

private fun kind(step: WorkoutStep): String = when (step.type) {
    "warmup" -> "Warm-up"; "recovery" -> "Recovery"; "cooldown" -> "Cool-down"
    "work" -> step.name.ifEmpty { "Work" }
    else -> step.name.ifEmpty { "Steady" }
}

/**
 * The data page's big block while a workout is on. Top to bottom: what this step is and what comes next; the power
 * (largest) and the time left in the step (second largest); the target in watts and, in a work step, its average so
 * far; the gauge; the whole workout as a profile with the part behind greyed out. READY shows the waiting step's
 * target with the wait counting up, the band filling as the power comes up to it, and the mark of the button that
 * starts it; a tap on the block does the same ([onGo]).
 */
@Composable
fun WorkoutBlock(w: WorkoutSnap, modifier: Modifier, onGo: () -> Unit = {}) = BoxWithConstraints(modifier) {
    val tight = maxHeight < px(320)        // the turn strip is showing above
    val palette = LocalPalette.current
    val tone = palette.tone(workoutColor(w))
    val waiting = w.phase == Phase.READY || w.phase == Phase.HOLD
    val stopped = w.phase == Phase.HOLD || !w.running
    Column(Modifier.fillMaxSize().background(tone.fill).pointerInput(Unit) { detectTapGestures { onGo() } }) {
        Column(Modifier.weight(1f).fillMaxWidth().padding(start = px(16), end = px(16), top = px(if (tight) 6 else 10), bottom = px(if (tight) 6 else 10)), verticalArrangement = Arrangement.SpaceBetween) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                val position = if (w.step.work && w.workCount > 0) " ${w.workN}/${w.workCount}" else ""
                // The step's name gives way (a name may be 24 characters long), never the numbers beside it.
                Label(when (w.phase) { Phase.READY -> "Ready$position"; Phase.HOLD -> "Hold$position"; else -> kind(w.step) + position }, Modifier.weight(1f, fill = false).padding(end = px(10)), color = tone.quiet, size = 22, ellipsis = true)
                Label(when { w.phase == Phase.READY -> stepSpan(w.step.s); w.nextS == 0 -> "last"; else -> "next ${if (w.nextHi == 0) "free" else "${w.nextLo}–${w.nextHi}"} · ${stepSpan(w.nextS)}" }, color = tone.label, size = 22)
            }
            // The power, and the clock of the step.
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.Bottom) {
                Digits("${w.live}", if (w.live >= 1000) (if (tight) 84 else 104) else if (tight) 104 else 132, color = tone.ink)
                Row(horizontalArrangement = Arrangement.spacedBy(px(8)), verticalAlignment = Alignment.Bottom) {
                    val size = if (tight) 76 else 92
                    // READY: how long the interval has been waiting; from the second second on the power, the step's own
                    // clock, faint until it is certain.
                    val arming = w.phase == Phase.READY && w.armingS >= 2
                    val left = if (arming) w.step.s - w.armingS else w.leftS
                    if (stopped && !arming) GlyphIcon(Glyph.PAUSE, size * 5 / 12, tone.quiet.copy(alpha = 0.7f), Modifier.padding(bottom = px(size * 0.16f)))
                    Digits(if (w.phase == Phase.READY && !arming) "+" + stepClock(w.waitedS) else stepClock(left), size, color = tone.quiet.copy(alpha = if (arming || w.phase == Phase.HOLD || (!w.running && w.phase == Phase.RUN)) 0.6f else 1f))
                    // Not on a wait of over an hour: beside a three-digit power "+1:06" and an "h" do not fit, and that
                    // wait need not be exact.
                    if (hours(left) && !(w.phase == Phase.READY && !arming)) Digits("h", 30, color = tone.label, weight = FontWeight.SemiBold)
                }
            }
            // The target, in watts; and how the step is going.
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.Bottom) {
                val size = if (tight) 44 else READ_MIN
                Row(horizontalArrangement = Arrangement.spacedBy(px(5)), verticalAlignment = Alignment.Bottom) {
                    // A step without a target (TrainerRoad's free riding) says so, instead of "0–0 W".
                    Digits(if (w.step.free) "FREE" else "${w.lo}–${w.hi}", size, color = tone.quiet)
                    if (!w.step.free) Digits("W", 20, color = tone.label, weight = FontWeight.SemiBold)
                }
                if (w.canGo) GlyphIcon(Glyph.SELECT, size * 3 / 4, tone.quiet)
                else if (w.step.work && w.t >= 5) Row(horizontalArrangement = Arrangement.spacedBy(px(8)), verticalAlignment = Alignment.Bottom) {
                    Digits("AVG", 22, color = tone.label, weight = FontWeight.SemiBold)
                    Digits("${w.stepAvg}", size, color = tone.quiet)
                }
            }
            TargetGauge(w, if (palette.night) GaugeInk.onBlack(palette, workoutColor(w)) else GaugeInk.onFill(tone), Modifier.fillMaxWidth().height(px(if (tight) 50 else 72)))
        }
        if (!tight) WorkoutProfile(w.steps, w.ftp, palette, Modifier.fillMaxWidth().height(px(54)).background(palette.bg), nowS = w.steps.take(w.index).sumOf { it.s } + if (w.phase == Phase.READY) 0 else minOf(w.t, w.step.s))
    }
}

/** The colours a gauge is drawn in: on a block filled with the state's colour (day), or on black or the page's ground. */
class GaugeInk(val track: Color, val band: Color, val needle: Color, val halo: Color, val mark: Color) {
    companion object {
        fun onFill(tone: Tone) = GaugeInk(Color.Black.copy(alpha = 0.30f), OnDark.copy(alpha = 0.92f), OnLight, OnDark, tone.quiet)
        // While an interval waits, the band is where the power has to go: in the colour of being there, not the grey of waiting.
        private fun aim(state: Color) = if (state == WorkoutWait) WorkoutIn else state
        fun onBlack(palette: Palette, state: Color) = GaugeInk(palette.rule, lit(aim(state)).copy(alpha = if (state == WorkoutWait) 0.9f else 0.55f), palette.ink, palette.bg, palette.ink)
        fun onPage(palette: Palette, state: Color) = if (palette.night) onBlack(palette, state) else GaugeInk(palette.rule, aim(state), palette.ink, palette.bg, palette.ink)
    }
}

/**
 * The power against the target: a scale in watts with the target as a band and the power as a needle. The scale
 * is cut around the band (the band is never less than a tenth of it, never more than a third), so that a narrow
 * interval target and a wide endurance range both read; a needle beyond the scale stops at its end as an arrow.
 * In a work step a small mark under the scale is the step's average so far. READY: the scale reaches down to easy
 * riding, the band is an outline that fills, left to right, while the start is being recognised.
 */
@Composable
fun TargetGauge(w: WorkoutSnap, ink: GaugeInk, modifier: Modifier) {
    val u = LocalU.current
    Canvas(modifier) {
        val unit = u.toPx()
        val ready = w.phase == Phase.READY
        val centre = (w.lo + w.hi) / 2f; val band = (w.hi - w.lo).toFloat()
        val half = maxOf(1.5f * band, 0.2f * centre)
        // Without a target there is no band to cut the scale around: it is the watts up to 150 % of FTP, and only the needle.
        val free = w.step.free
        val min = if (free) 0f else if (ready) 0.5f * w.lo else centre - half
        val max = if (free) 1.5f * w.ftp.coerceAtLeast(1) else if (ready) w.hi + 0.15f * w.lo else centre + half
        val top = 8 * unit; val bottom = size.height - 10 * unit; val h = bottom - top
        fun x(v: Float) = size.width * ((v - min) / (max - min)).coerceIn(0f, 1f)
        drawRoundRect(ink.track, Offset(0f, top), Size(size.width, h), CornerRadius(5 * unit))
        val x0 = x(w.lo.toFloat()); val x1 = x(w.hi.toFloat())
        if (ready) {
            val line = 4.5f * unit
            drawRect(ink.band, Offset(x0 + line / 2, top + line / 2), Size(x1 - x0 - line, h - line), style = Stroke(line))
            // The way there: a row of chevrons from the needle towards the band.
            var cx = x(w.live.toFloat()).coerceAtLeast(0f) + 26 * unit
            while (cx < x0 - 14 * unit) {
                drawPath(Path().apply { moveTo(cx - 5 * unit, top + h * 0.3f); lineTo(cx + 5 * unit, top + h / 2); lineTo(cx - 5 * unit, top + h * 0.7f) }, ink.band.copy(alpha = ink.band.alpha * 0.55f),
                    style = Stroke(3.5f * unit, cap = androidx.compose.ui.graphics.StrokeCap.Round, join = androidx.compose.ui.graphics.StrokeJoin.Round))
                cx += 26 * unit
            }
            // Filling while the power is there: full is the moment the step is taken to have started.
            val filled = (w.armingS.toFloat() / WorkoutEngine.ON_S).coerceIn(0f, 1f)
            if (filled > 0f) drawRect(ink.band, Offset(x0, top), Size((x1 - x0) * filled, h))
        } else if (!free) drawRect(ink.band, Offset(x0, top), Size(x1 - x0, h))
        if (w.step.work && w.phase != Phase.READY && w.t >= 5) {
            val xa = x(w.stepAvg.toFloat())
            drawPath(Path().apply { moveTo(xa, bottom + 1 * unit); lineTo(xa - 7 * unit, size.height); lineTo(xa + 7 * unit, size.height); close() }, ink.mark)
        }
        // The needle: where the power is now.
        val v = w.live.toFloat(); val xn = x(v).coerceIn(5 * unit, size.width - 5 * unit)
        // READY: easy riding is off the scale's low end by design; the needle simply waits there. Elsewhere, off the
        // scale is drawn as an arrow.
        if ((v < min && !ready) || v > max) {
            val d = if (v < min) 1f else -1f; val tip = if (v < min) 4 * unit else size.width - 4 * unit
            for (k in 0..1) drawPath(Path().apply { moveTo(tip + d * (k * 12 + 12) * unit, top + 5 * unit); lineTo(tip + d * k * 12 * unit, top + h / 2); lineTo(tip + d * (k * 12 + 12) * unit, bottom - 5 * unit) }, ink.needle,
                style = Stroke(4.5f * unit, cap = androidx.compose.ui.graphics.StrokeCap.Round, join = androidx.compose.ui.graphics.StrokeJoin.Round))
        } else {
            drawRoundRect(ink.halo, Offset(xn - 7 * unit, 0f), Size(14 * unit, size.height - 2 * unit), CornerRadius(7 * unit))
            drawRoundRect(ink.needle, Offset(xn - 4 * unit, 3 * unit), Size(8 * unit, size.height - 8 * unit), CornerRadius(4 * unit))
        }
    }
}

/**
 * The whole workout, drawn the way the climb page draws a climb: time left to right, each step as high as it is
 * hard and in the colour of its power zone, ramps sloping; what is behind greyed out, a line and a dot at now.
 * Without [nowS] it is only the sketch (the picker).
 */
@Composable
fun WorkoutProfile(steps: List<WorkoutStep>, ftp: Int, palette: Palette, modifier: Modifier, nowS: Int = -1,
                   /** Finished steps: each gets a line across it at the power it was actually ridden at. */ results: List<dev.karooride.StepDone> = emptyList()) = Canvas(modifier) {
    val total = steps.sumOf { it.s }.coerceAtLeast(1).toFloat()
    val top = maxOf(1.25, steps.maxOf { maxOf(it.lo, it.hi) } + 0.1).toFloat()
    val gap = size.width / 320
    fun y(f: Double) = size.height * (1 - (f / top).toFloat() * 0.94f)
    var at = 0f
    for (s in steps) {
        val x0 = size.width * at / total; val x1 = size.width * (at + s.s) / total
        val a = if (s.ramp) s.lo else s.mid; val b = if (s.ramp) s.hi else s.mid
        val color = powerZoneColor(Zones.power(Math.round(s.mid * ftp).toInt()))
        drawPath(Path().apply { moveTo(x0, size.height); lineTo(x0, y(a)); lineTo(maxOf(x1 - gap, x0 + gap), y(b)); lineTo(maxOf(x1 - gap, x0 + gap), size.height); close() }, color.dimAtNight(palette))
        at += s.s
    }
    if (nowS >= 0) {
        val xn = size.width * nowS / total
        drawRect(palette.bg.copy(alpha = 0.72f), Offset(0f, 0f), Size(xn, size.height))
        // What was ridden, over what was asked: a line at each finished step's average.
        for (r in results) if (r.index < steps.size && r.s > 0 && r.why != "restart") {
            val x0 = size.width * steps.take(r.index).sumOf { it.s } / total; val x1 = x0 + size.width * steps[r.index].s / total
            val yr = y(r.avg.toDouble() / ftp.coerceAtLeast(1)).coerceIn(size.width / 240, size.height)
            drawLine(palette.ink, Offset(x0, yr), Offset(maxOf(x1 - gap, x0 + gap), yr), strokeWidth = size.width / 160)
        }
        drawLine(palette.ink, Offset(xn, 0f), Offset(xn, size.height), strokeWidth = size.width / 200)
        drawCircle(Color(0xFF1565C0), size.width / 80, Offset(xn, size.width / 80 + 1f))
    }
}

/**
 * The workout in one line, where the turn strip goes on the map and climb pages: the time left in the step, the
 * gauge, and which effort this is. The power itself is in the page's power cell, which takes the target's colour.
 */
@Composable
fun WorkoutStrip(w: WorkoutSnap, slot: Boolean = false) {
    val palette = LocalPalette.current
    val state = workoutColor(w)
    val u = LocalU.current
    val arming = w.phase == Phase.READY && w.armingS >= 2
    Row(Modifier.fillMaxWidth().height(px(if (slot) SLOT_H else 84)).background(palette.soft)
        .drawBehind { drawRect(palette.accent(state), size = Size(6 * u.toPx(), size.height)) }.padding(start = px(18), end = px(12)),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(px(12))) {
        if (w.phase == Phase.HOLD || !w.running) GlyphIcon(Glyph.PAUSE, 26, palette.dim)
        val left = if (arming) w.step.s - w.armingS else w.leftS
        val shown = if (w.phase == Phase.READY && !arming) w.waitedS else left
        val text = if (w.phase == Phase.READY && !arming) "+" + stepClock(w.waitedS) else stepClock(left)
        val color = palette.ink.copy(alpha = if (arming || w.phase == Phase.HOLD) 0.6f else 1f)
        val clock: @Composable (Modifier) -> Unit = { m -> if (slot) Digits(text, READ_MIN, m, color) else T(text, READ_MIN, m, color = color) }
        // From an hour on the clock is hours and minutes, and says so: "1:34" alone would be read as a minute and a half.
        if (hours(shown)) Row(horizontalArrangement = Arrangement.spacedBy(px(4))) { clock(Modifier.alignByBaseline()); T("h", 24, Modifier.alignByBaseline(), FontWeight.SemiBold, palette.dim) }
        else clock(Modifier)
        TargetGauge(w, GaugeInk.onPage(palette, state), Modifier.weight(1f).height(px(if (slot) 48 else 52)))
        if (w.canGo) GlyphIcon(Glyph.SELECT, 34, palette.ink)
        else if (w.step.work && w.workCount > 0) T("${w.workN}/${w.workCount}", 30, weight = FontWeight.SemiBold, color = palette.dim)
    }
    if (!slot) HRule()
}

/**
 * The mark of the button that starts the interval, in the bottom-right corner of the page beside that button, in
 * the menu's own sign for "do it". Shown on every page whenever a press would do something ([WorkoutSnap.canGo]).
 */
@Composable
fun GoMark(modifier: Modifier) {
    val palette = LocalPalette.current
    Box(modifier.size(px(46), px(40)).clip(RoundedCornerShape(topStart = px(10))).background(palette.ink), contentAlignment = Alignment.Center) { GlyphIcon(Glyph.SELECT, 26, palette.bg) }
}
