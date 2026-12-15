package dev.karooride.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import dev.karooride.FeC
import dev.karooride.RideState
import dev.karooride.TrainerControl
import dev.karooride.TrainerSnap
import dev.karooride.Workout
import dev.karooride.WorkoutEngine.Phase
import dev.karooride.WorkoutInfo
import dev.karooride.WorkoutSnap
import dev.karooride.Zones
import dev.karooride.formatElapsed

/**
 * The pages on the trainer. Two, not three: there is no map and no climb indoors. Which pages are up is decided
 * by the hardware ([RideState.indoor]), never by a switch.
 *
 * Buttons indoors (MainActivity): bottom-right starts today's workout, and once one is on pauses and resumes it;
 * held, it opens the ride menu as everywhere (step again, next step, workout off). The two top buttons turn the
 * workout's intensity down and up by a percent while a workout is on and this page is up; otherwise they turn the
 * page, as outdoors. Bottom-left turns to the results and back.
 */
const val INDOOR_PAGES = 2

/**
 * A time left or passed, in a cell: minutes and seconds under an hour, hours and minutes with a small "h" from then on.
 * Hours:minutes:seconds does not fit these cells: "1:29:59" loses its last digit.
 */
@Composable
private fun SpanCell(label: String, s: Int, size: Int, modifier: Modifier) = Cell(label, stepClock(s), if (hours(s)) "h" else null, size, modifier)

/**
 * The trainer page. Until a workout runs: whether the trainer is there, as a picture, and today's workout, one
 * press from started ([today], [todayWorkout]; nothing starts by itself). Then the workout block in its trainer
 * form: the trainer holds the power, so the target is one number and the gauge shows the gap to it. Below, what
 * matters indoors: heart rate with its zone, cadence as large as that, how long the workout has run and has to go,
 * the time of day, the intensity, and what the trainer says it is holding.
 */
@Composable
fun IndoorPage(state: RideState, palette: Palette, today: WorkoutInfo? = null, todayWorkout: Workout? = null, pager: Int = 0, onGo: () -> Unit = {}) =
    RideScreen(state, palette, goMark = state.workout == null && today != null) {
    val w = state.workout
    if (w != null) IndoorBlock(w, state.trainer, Modifier.weight(1f), onGo)
    else IndoorOffer(state, today, todayWorkout, Modifier.weight(1f), onGo)
    Row(Modifier.height(px(150))) {
        val zone = Zones.heartRate(state.heartRate)
        Cell("Heart rate", if (state.heartRate > 0) "${state.heartRate}" else "–", null, 100, Modifier.weight(1f)) { if (state.heartRate > 0) Chip("Z$zone", heartRateZoneColor(zone)) }
        VRule()
        Cell("Cadence", "${state.cadence}", null, 100, Modifier.weight(1f))
    }
    HRule()
    Row(Modifier.height(px(128))) {
        if (w != null) {
            SpanCell("Done", w.elapsedS, 76, Modifier.weight(1f))
            VRule()
            SpanCell("To go", w.remainingS, 76, Modifier.weight(1f))
        } else {
            Cell("Ride time", formatElapsed(state.elapsedS), null, 76, Modifier.weight(1.3f))
            VRule()
            Cell("Avg W", "${state.powerAvg}", null, 76, Modifier.weight(1f))
        }
    }
    HRule()
    Row(Modifier.height(px(104))) {
        Cell("Clock", state.clock, null, READ_MIN, Modifier.weight(1.15f))
        VRule()
        if (w != null) Cell("Intensity", "${Math.round(w.intensity * 100)}", "%", READ_MIN, Modifier.weight(1f))
        else Cell("km/h", "%.1f".format(state.speedKmh), null, READ_MIN, Modifier.weight(1f))
        VRule()
        TrainerCell(state.trainer, Modifier.weight(1.1f))
    }
    Pager(pager, INDOOR_PAGES)
}

/**
 * What the trainer is doing: the watts it has been set to hold, FREE when it is not being steered, a red dash when
 * it is gone. Amber: it says the wheel is too slow (or too fast) for the target; or ERG is OFF because the trainer
 * would not be steered, and the rider has to hold the targets.
 */
@Composable
private fun TrainerCell(t: TrainerSnap?, modifier: Modifier) {
    val palette = LocalPalette.current
    val gone = t == null || !t.linked
    val struggling = t != null && t.linked && ((t.mode == TrainerControl.Mode.ERG && t.flag != FeC.AT_TARGET) || t.mode == TrainerControl.Mode.NO_ERG)
    val inks = when { gone -> palette.copy(ink = palette.accent(RadarFast), dim = palette.accent(RadarFast)); struggling -> palette.copy(ink = palette.accent(RadarWarn)); else -> palette }
    androidx.compose.runtime.CompositionLocalProvider(LocalPalette provides inks) {
        when {
            gone -> Cell("No trainer", "–", null, READ_MIN, modifier)
            // Steering given up (it did not answer, or said no): the trainer still measures, the rider holds the target.
            t!!.mode == TrainerControl.Mode.NO_ERG -> Cell("Erg", "OFF", null, READ_MIN, modifier)
            t!!.mode == TrainerControl.Mode.ERG && t.toldW >= 0 -> Cell(if (struggling) (if (t.flag == FeC.TOO_SLOW) "Erg · too slow" else "Erg · too fast") else "Erg", "${if (t.heldW >= 0) t.heldW else t.toldW}", "W", READ_MIN, modifier)
            else -> Cell("Trainer", "FREE", null, READ_MIN, modifier)
        }
    }
}

/**
 * The workout block on the trainer. As outdoors: the power and the step's clock on top, the gauge, the profile. The
 * differences: the target is the one number the trainer holds, with the gap to it beside it; the profile fills in
 * with what each finished step was really ridden at; and the two ways it can stand still look different, in grey:
 * paused (no pedalling, or pause was pressed: the trainer is let go meanwhile) and no trainer (the link is gone and
 * being looked for; the count is how long).
 */
@Composable
private fun IndoorBlock(w: WorkoutSnap, trainer: TrainerSnap?, modifier: Modifier, onGo: () -> Unit) {
    val palette = LocalPalette.current
    val lost = trainer != null && !trainer.linked
    val state = if (lost) WorkoutWait else workoutColor(w, indoor = true)
    val tone = palette.tone(state)
    val still = lost || !w.running
    Column(modifier.fillMaxWidth().background(tone.fill).pointerInput(Unit) { detectTapGestures { onGo() } }) {
        Column(Modifier.weight(1f).fillMaxWidth().padding(start = px(16), end = px(16), top = px(10), bottom = px(10)), verticalArrangement = Arrangement.SpaceBetween) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                val position = if (w.step.work && w.workCount > 0) " ${w.workN}/${w.workCount}" else ""
                Row(Modifier.weight(1f, fill = false).padding(end = px(10)), horizontalArrangement = Arrangement.spacedBy(px(10)), verticalAlignment = Alignment.CenterVertically) {
                    if (lost) LinkMark(false, tone.quiet, Modifier.size(px(52), px(22)))
                    Label(when { lost -> "No trainer"; w.paused -> "Paused"; !w.running -> "Pedal"; else -> stepKind(w) + position }, color = tone.quiet, size = 22, ellipsis = true)
                }
                Label(if (w.nextS == 0) "last" else "next ${if (w.nextHi == 0) "free" else "${(w.nextLo + w.nextHi) / 2}"} · ${stepSpan(w.nextS)}", color = tone.label, size = 22)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.Bottom) {
                Digits(if (lost) "–" else "${w.live}", 132, color = tone.ink)
                Row(horizontalArrangement = Arrangement.spacedBy(px(8)), verticalAlignment = Alignment.Bottom) {
                    if (still) GlyphIcon(Glyph.PAUSE, 38, tone.quiet.copy(alpha = 0.7f), Modifier.padding(bottom = px(15)))
                    Digits(stepClock(w.leftS), 92, color = tone.quiet.copy(alpha = if (still) 0.6f else 1f))
                    if (hours(w.leftS)) Digits("h", 30, color = tone.label, weight = FontWeight.SemiBold)
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.Bottom) {
                Row(horizontalArrangement = Arrangement.spacedBy(px(5)), verticalAlignment = Alignment.Bottom) {
                    // A step without a target: the trainer is let go for it, and there is no gap to show.
                    val free = w.step.free
                    Digits(if (free) "FREE" else "${w.ergW}", READ_MIN, color = tone.quiet)
                    if (!free) Digits("W", 20, color = tone.label, weight = FontWeight.SemiBold)
                    // How far off the target, in watts: what the needle says, as a number.
                    if (!still && !free) Digits("%+d".format(w.live - w.ergW).replace("-", "−"), 34, Modifier.padding(start = px(10)), color = tone.label, weight = FontWeight.SemiBold)
                    else if (lost) Digits(stepClock(trainer!!.lostS), 34, Modifier.padding(start = px(10)), color = tone.label, weight = FontWeight.SemiBold)
                }
                if (w.step.work && w.t >= 5) Row(horizontalArrangement = Arrangement.spacedBy(px(8)), verticalAlignment = Alignment.Bottom) {
                    Digits("AVG", 22, color = tone.label, weight = FontWeight.SemiBold)
                    Digits("${w.stepAvg}", READ_MIN, color = tone.quiet)
                }
            }
            TargetGauge(if (lost) w.copy(live = w.ergW) else w, if (palette.night) GaugeInk.onBlack(palette, state) else GaugeInk.onFill(tone), Modifier.fillMaxWidth().height(px(64)))
        }
        WorkoutProfile(w.steps, w.ftp, palette, Modifier.fillMaxWidth().height(px(62)).background(palette.bg), nowS = w.steps.take(w.index).sumOf { it.s } + minOf(w.t, w.step.s), results = w.results)
    }
}

private fun stepKind(w: WorkoutSnap): String = when (w.step.type) {
    "warmup" -> "Warm-up"; "recovery" -> "Recovery"; "cooldown" -> "Cool-down"
    "work" -> w.step.name.ifEmpty { "Work" }
    else -> w.step.name.ifEmpty { "Steady" }
}

/**
 * The first screen on the trainer: whether the trainer is found, as a picture (the Karoo, the trainer's flywheel, and
 * the line between them: whole and green, or broken); the power being made; and today's workout with its length, its
 * stress and its shape, and the mark of the button that starts it.
 */
@Composable
private fun IndoorOffer(state: RideState, today: WorkoutInfo?, workout: Workout?, modifier: Modifier, onGo: () -> Unit) {
    val palette = LocalPalette.current
    val linked = state.trainer?.linked == true
    Column(modifier.fillMaxWidth().pointerInput(Unit) { detectTapGestures { onGo() } }.padding(start = px(16), end = px(16), top = px(10), bottom = px(10)), verticalArrangement = Arrangement.SpaceBetween) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Label(if (linked) "Trainer" else "No trainer", color = if (linked) palette.dim else palette.accent(RadarFast), size = 22)
            LinkMark(linked, if (linked) palette.accent(RadarClear) else palette.accent(RadarFast), Modifier.size(px(150), px(44)))
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.Bottom) {
            val zone = Zones.power(state.power10s)
            Row(horizontalArrangement = Arrangement.spacedBy(px(8)), verticalAlignment = Alignment.Bottom) {
                Digits(if (linked) "${state.power10s}" else "–", 132, color = if (linked) palette.accent(powerZoneColor(zone)) else palette.dim)
                Digits("W", 40, color = palette.dim, weight = FontWeight.SemiBold)
            }
            if (today != null) GlyphIcon(Glyph.SELECT, 64, palette.ink, Modifier.padding(bottom = px(8)))
        }
        if (today != null) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.Bottom) {
                T(today.name, 44, Modifier.weight(1f), color = palette.ink, ellipsis = true)
                T(listOfNotNull(dev.karooride.Route.hm(today.durationS), "TSS ${today.tss}".takeIf { today.tss > 0 }).joinToString(" · "), 30, weight = FontWeight.SemiBold, color = palette.dim)
            }
            if (workout != null) WorkoutProfile(workout.steps(false), Zones.ftp, palette, Modifier.fillMaxWidth().height(px(78)))
        } else Label("no workout today", size = 22)
    }
    HRule()
}

/** The Karoo and the trainer: a line between a small screen and a flywheel, whole when [linked], broken with a gap when not. */
@Composable
fun LinkMark(linked: Boolean, color: Color, modifier: Modifier) = Canvas(modifier) {
    val h = size.height; val w = size.width; val line = h * 0.11f
    val r = h * 0.42f
    drawRoundRect(color, Offset(line / 2, h * 0.08f), Size(h * 0.52f, h * 0.84f), CornerRadius(h * 0.09f), style = Stroke(line))          // the Karoo
    drawCircle(color, r, Offset(w - r - line / 2, h / 2), style = Stroke(line)); drawCircle(color, h * 0.1f, Offset(w - r - line / 2, h / 2))   // the flywheel
    val x0 = h * 0.52f + line * 2.2f; val x1 = w - 2 * r - line * 2.2f
    if (linked) drawLine(color, Offset(x0, h / 2), Offset(x1, h / 2), line * 1.2f, cap = StrokeCap.Round)
    else {
        val mid = (x0 + x1) / 2; val gap = h * 0.28f
        drawLine(color, Offset(x0, h / 2), Offset(mid - gap, h / 2), line * 1.2f, cap = StrokeCap.Round, pathEffect = PathEffect.dashPathEffect(floatArrayOf(line * 2, line * 2)))
        drawLine(color, Offset(mid + gap, h / 2), Offset(x1, h / 2), line * 1.2f, cap = StrokeCap.Round, pathEffect = PathEffect.dashPathEffect(floatArrayOf(line * 2, line * 2)))
        drawLine(color, Offset(mid - gap * 0.6f, h / 2 - gap * 0.6f), Offset(mid + gap * 0.6f, h / 2 + gap * 0.6f), line * 1.2f, cap = StrokeCap.Round)
        drawLine(color, Offset(mid - gap * 0.6f, h / 2 + gap * 0.6f), Offset(mid + gap * 0.6f, h / 2 - gap * 0.6f), line * 1.2f, cap = StrokeCap.Round)
    }
}

/** How many steps the results page shows at once. */
private const val RESULT_ROWS = 9

/**
 * The second page on the trainer: the workout step by step. Each row is a step: how long, what was asked, what was
 * ridden (in the colour of how it went: green in the band, blue under, orange over), the mean heart rate, and the
 * share of the time in the band. The step under way is marked and fills in as it goes; what is to come is dim.
 * The window follows the workout.
 */
@Composable
fun IndoorResults(state: RideState, palette: Palette, pager: Int = 1) = RideScreen(state, palette, goMark = false) {
    val w = state.workout
    if (w == null) {
        Column(Modifier.weight(1f).fillMaxWidth().padding(px(16)), verticalArrangement = Arrangement.spacedBy(px(10))) {
            Label("no workout", size = 22)
            Cell("Ride time", formatElapsed(state.elapsedS), null, 76, Modifier.height(px(128)))
            Cell("Avg W", "${state.powerAvg}", null, 76, Modifier.height(px(128)))
        }
        Pager(pager, INDOOR_PAGES); return@RideScreen
    }
    Row(Modifier.fillMaxWidth().height(px(44)).padding(horizontal = px(14)), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(0.55f))
        for ((t, wt) in listOf("time" to 1f, "target" to 1.05f, "avg W" to 1.05f, "hr" to 0.9f, "in %" to 0.8f)) Box(Modifier.weight(wt), contentAlignment = Alignment.CenterEnd) { Label(t, size = 20) }
    }
    HRule()
    val first = (w.index - RESULT_ROWS + 3).coerceIn(0, maxOf(w.steps.size - RESULT_ROWS, 0))
    Column(Modifier.weight(1f).fillMaxWidth()) {
        for (i in first until first + RESULT_ROWS) {
            if (i >= w.steps.size) { Box(Modifier.weight(1f)); continue }
            val step = w.steps[i]
            val done = w.results.lastOrNull { it.index == i && it.why != "restart" }
            val now = i == w.index
            val target = Math.round(step.mid * w.intensity * w.ftp).toInt()
            val avg = if (now) w.stepAvg else done?.avg
            val (lo, hi) = step.target(step.s / 2).let { Math.round(it.first * w.intensity * w.ftp) to Math.round(it.second * w.intensity * w.ftp) }
            val went = when { avg == null || (now && w.t < 5) -> palette.dim; step.free -> palette.accent(WorkoutIn); avg > hi -> palette.accent(WorkoutOver); avg < lo && !step.floorless -> palette.accent(WorkoutUnder); else -> palette.accent(WorkoutIn) }
            val ink = if (done != null || now) palette.ink else palette.dim.copy(alpha = 0.6f)
            Row(Modifier.weight(1f).fillMaxWidth().background(if (now) palette.soft else Color.Transparent).padding(horizontal = px(14)), verticalAlignment = Alignment.CenterVertically) {
                // The step's place in the workout, and its zone as a bar of colour: the profile's language.
                Row(Modifier.weight(0.55f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(px(8))) {
                    Box(Modifier.width(px(8)).fillMaxHeight(0.62f).background(powerZoneColor(Zones.power(target)).dimAtNight(palette)))
                    T("${i + 1}", 30, weight = FontWeight.SemiBold, color = if (now) palette.ink else palette.dim)
                }
                for ((t, wt, c) in listOf(
                    Triple(stepClock(if (now) w.t else done?.s ?: step.s), 1f, ink), Triple(if (step.free) "–" else "$target", 1.05f, ink),
                    Triple(if (avg == null || (now && w.t < 5)) "–" else "$avg", 1.05f, went),
                    Triple((if (now) w.stepHr else done?.avgHr)?.takeIf { it > 0 }?.toString() ?: "–", 0.9f, ink),
                    Triple(done?.let { "${it.inRangePct}" } ?: "–", 0.8f, if (done != null) palette.dim else ink.copy(alpha = 0.5f))))
                    Box(Modifier.weight(wt), contentAlignment = Alignment.CenterEnd) { T(t, 40, weight = if (c == went) FontWeight.Bold else FontWeight.SemiBold, color = c) }
            }
            HRule()
        }
    }
    Row(Modifier.height(px(104))) {
        SpanCell("Done", w.elapsedS, READ_MIN, Modifier.weight(1f))
        VRule()
        SpanCell("To go", w.remainingS, READ_MIN, Modifier.weight(1f))
        VRule()
        val work = w.results.filter { it.index < w.steps.size && w.steps[it.index].work && it.s > 0 && it.why != "restart" }
        Cell("Work avg", if (work.isEmpty()) "–" else "${work.sumOf { it.avg.toLong() * it.s } / work.sumOf { it.s }}", if (work.isEmpty()) null else "W", READ_MIN, Modifier.weight(1f))
    }
    Pager(pager, INDOOR_PAGES)
}
