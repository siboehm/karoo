package dev.karooride.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.em
import dev.karooride.FAST_CLOSING_KMH
import dev.karooride.RADAR_RANGE_M
import dev.karooride.RideState
import dev.karooride.Vehicle
import dev.karooride.Zones

/** Design pixels (of the 480 × 800 layout) to dp. */
@Composable
fun px(n: Number): Dp = LocalU.current * n.toFloat()

@Composable
fun T(
    text: String,
    size: Int,
    modifier: Modifier = Modifier,
    weight: FontWeight = FontWeight.Bold,
    color: Color = LocalPalette.current.ink,
    spacing: Float = 0f,
    /** A text too long for its place ends in "…" instead of being cut through a letter. For names; a number must never lose digits quietly. */
    ellipsis: Boolean = false,
) {
    val fontSize = with(LocalDensity.current) { px(size).toSp() }
    BasicText(
        text,
        modifier,
        style = TextStyle(
            color = color,
            fontSize = fontSize,
            fontWeight = weight,
            fontFamily = Barlow,
            letterSpacing = spacing.em,
            // Barlow Condensed is 1.2 em tall (1.0 ascent, 0.2 descent) with 0.7 em capitals. Trim the box to
            // the digits plus a little air, taking more from the empty ascent than from the descent.
            lineHeight = fontSize * 0.8f,
            fontFeatureSettings = "tnum",
            platformStyle = PlatformTextStyle(includeFontPadding = false),
            lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment(0.65f), LineHeightStyle.Trim.None),
        ),
        maxLines = 1,
        softWrap = false,
        overflow = if (ellipsis) androidx.compose.ui.text.style.TextOverflow.Ellipsis else androidx.compose.ui.text.style.TextOverflow.Clip,
    )
}

/**
 * A number that takes only the room its digits take. [T]'s box is the font's full height, 1.2 em, of which digits
 * fill the 0.76 em above the baseline: a quarter of it is empty above them and a fifth below. In a tight block of
 * several numbers that empty space costs as much as a whole gauge. The box here is 0.8 em and the digits stand on
 * its bottom edge, so numbers of any size line up by aligning to the bottom.
 */
@Composable
fun Digits(text: String, size: Int, modifier: Modifier = Modifier, color: Color = LocalPalette.current.ink, weight: FontWeight = FontWeight.Bold) {
    val top = px(size * 0.22f); val height = px(size * 0.80f)
    T(text, size, modifier.layout { measurable, constraints ->
        val placeable = measurable.measure(constraints.copy(minHeight = 0, maxHeight = androidx.compose.ui.unit.Constraints.Infinity))
        layout(placeable.width, height.roundToPx()) { placeable.place(0, -top.roundToPx()) }
    }, weight, color)
}

/**
 * The first of [options] that fits the width there is; the last of them, ending in "…", if none does. For a line made
 * of several parts of which the lesser give way: nothing is cut through a letter.
 */
@Composable
fun Fitting(options: List<String>, size: Int, modifier: Modifier = Modifier, weight: FontWeight = FontWeight.Bold, color: Color = LocalPalette.current.ink) =
    androidx.compose.ui.layout.Layout({ for (option in options) T(option, size, weight = weight, color = color, ellipsis = true) }, modifier) { texts, constraints ->
        val pick = texts.indexOfFirst { it.maxIntrinsicWidth(constraints.maxHeight) <= constraints.maxWidth }.let { if (it < 0) texts.lastIndex else it }
        val text = texts[pick].measure(constraints.copy(minWidth = 0, minHeight = 0))
        layout(text.width, text.height) { text.place(0, 0) }
    }

/** Kilometres ridden, for a cell cut for "999.9": with a decimal up to there, whole kilometres beyond. */
fun kmText(km: Double): String = if (km < 999.95) "%.1f".format(km) else "%.0f".format(km)

/** [x] to the nearest whole number. Not "%.0f", which writes a slight descent as "-0". */
fun whole(x: Number): String = Math.round(x.toDouble()).toString()

/** A caption, in capitals. [caps] = false keeps a name as it is written ("Di2"). */
@Composable
fun Label(text: String, modifier: Modifier = Modifier, color: Color = LocalPalette.current.dim, size: Int = 18, caps: Boolean = true, ellipsis: Boolean = false) =
    T(if (caps) text.uppercase() else text, size, modifier, FontWeight.SemiBold, color, 0.08f, ellipsis)

@Composable
fun Chip(text: String, fill: Color) = Box(
    Modifier.clip(RoundedCornerShape(px(3))).background(fill).padding(horizontal = px(7), vertical = px(3)),
) { T(text, 17, color = onFill(fill), spacing = 0.05f) }

/** A reading on a block of its zone colour, like the big power block: the colour is readable before the number is. */
@Composable
fun ZoneCell(label: String, value: String, unit: String?, size: Int, fill: Color, zoneLabel: String, modifier: Modifier = Modifier) {
    val tone = LocalPalette.current.tone(fill)
    Box(modifier.fillMaxHeight().background(tone.fill)) {
        CompositionLocalProvider(LocalPalette provides LocalPalette.current.copy(ink = tone.ink, dim = tone.label)) {
            Cell(label, value, unit, size, Modifier) { T(zoneLabel, 20, color = tone.ink, spacing = 0.05f) }
        }
    }
}

/** What stands in the power's place: [side] is the zone, the workout's target, or that the signal is gone. */
class Reading(val label: String, val value: String, val unit: String, val color: Color, val side: String)

/**
 * The power's place on the map and climb pages, by the data page's rule ([powerLink]): with a power meter, the power
 * in its zone colour (in a workout, against the target); with none this ride, the heart rate in its zone colour; with
 * one that was there and has dropped out, a dash, so that the page does not rearrange itself for a pedal that is
 * silent for a moment.
 */
fun RideState.powerReading(): Reading {
    val w = workout; val zone = Zones.power(power10s)
    return when {
        w != null -> Reading("Power", "${w.live}", "W", workoutColor(w), if (w.step.free) "FREE" else "${w.lo}–${w.hi}")
        powerLink() == PowerLink.NONE -> heartReading()
        powerLink() == PowerLink.LOST -> Reading("Power", "–", "W", ZoneColors[0], "no signal")
        else -> Reading("Power", "$power10s", "W", powerZoneColor(zone), "Z$zone")
    }
}
/** No strap is set up, or none was heard when it was searched for: nothing is missing, so nothing says so. */
fun RideState.strapUnworn(): Boolean = heartRate <= 0 && sensors.firstOrNull { it.role == "Heart rate" }.let { it == null || it.absent }
/** Heart rate in its zone colour; without a signal a dash on grey, not a zero. */
fun RideState.heartReading(): Reading {
    val zone = Zones.heartRate(heartRate)
    return if (heartRate <= 0) Reading("Heart rate", "–", "bpm", ZoneColors[0], if (strapUnworn()) "" else "no signal") else Reading("Heart rate", "$heartRate", "bpm", heartRateZoneColor(zone), "Z$zone")
}

@Composable
fun ReadingCell(r: Reading, size: Int, modifier: Modifier) = ZoneCell(r.label, r.value, if (r.value == "–") null else r.unit, size, r.color, r.side, modifier)

@Composable
fun HRule() = Box(Modifier.fillMaxWidth().height(px(1)).background(LocalPalette.current.rule))

@Composable
fun VRule() = Box(Modifier.fillMaxHeight().width(px(1)).background(LocalPalette.current.rule))

/**
 * One labelled reading. [chip] is an optional zone marker next to the label; [lead] is drawn in front of the value,
 * standing on its baseline.
 */
@Composable
fun Cell(
    label: String,
    value: String,
    unit: String?,
    size: Int,
    modifier: Modifier = Modifier,
    lead: (@Composable androidx.compose.foundation.layout.RowScope.() -> Unit)? = null,
    labelCaps: Boolean = true,
    chip: (@Composable () -> Unit)? = null,
) = Column(
    modifier.fillMaxHeight().padding(start = px(14), end = px(10), top = px(12), bottom = px(10)),
    verticalArrangement = Arrangement.SpaceBetween,
) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(px(8))) {
        Label(label, caps = labelCaps)
        chip?.invoke()
    }
    Row(horizontalArrangement = Arrangement.spacedBy(px(size * 0.06f))) {
        lead?.invoke(this)
        T(value, size, Modifier.alignByBaseline())
        if (unit != null) T(unit, (size * 0.27f).toInt(), Modifier.alignByBaseline(), FontWeight.SemiBold, LocalPalette.current.dim, 0.04f)
    }
}

/**
 * Frame shared by every ride page: the top bar (which takes the radar's colour while anything is behind) across the
 * whole width, and under it the page beside the radar lane. An alert moves nothing: the lane has its width whether or
 * not anything is behind, and the bar only changes colour (ScreenshotTest.radarMovesNothing holds this).
 */
@Composable
fun RideScreen(state: RideState, palette: Palette,
               /** Whether the mark of the bottom-right button stands in its corner: while a press of it would start something. False on the menu's screens, where that button chooses. */
               goMark: Boolean = state.workout?.canGo == true,
               content: @Composable ColumnScope.() -> Unit) =
    BoxWithConstraints(Modifier.fillMaxSize().background(palette.bg)) {
        CompositionLocalProvider(LocalU provides maxWidth / 480, LocalPalette provides palette) {
            Column(Modifier.fillMaxSize()) {
                StatusBar(state)
                Row(Modifier.weight(1f).fillMaxWidth()) {
                    Box(Modifier.weight(1f).fillMaxHeight()) {
                        Column(Modifier.fillMaxSize()) { content() }
                        // While an interval can be started by the bottom-right button, that button's mark stands in its corner.
                        if (goMark) GoMark(Modifier.align(Alignment.BottomEnd))
                    }
                    // On the trainer nothing is behind: the lane's room goes to the page.
                    if (!state.indoor) RadarLane(state)
                }
            }
        }
    }

/**
 * Height of the top bar without its rule: as tall as its two rows of sensor names take. On the map, climb, workout and
 * trainer pages the bar holds the only clock and battery reading, so it has to be readable while riding; caption type
 * in a bar of 38 was not.
 */
const val BAR = 54
/** The clock's size in the bar: a step over the battery's 44, a step under the smallest reading on a page ([READ_MIN]). */
const val BAR_CLOCK = 48

/**
 * What is known of the power meter. THERE: linked (or a state without a sensor list: a mock-up). LOST: it gave
 * power earlier on this ride and is not linked now. NONE: nothing of it this ride (the bike has none, or the pedals
 * have not woken yet). The pages swap power for heart rate only for NONE: a pedal that drops out for a moment must
 * not rearrange the page. For LOST the power's place says "–", not a zero that looks like coasting.
 */
enum class PowerLink { THERE, LOST, NONE }
fun RideState.powerLink(): PowerLink = when {
    // The trainer, once heard, is the power meter of the bike in use or about to be.
    indoor || trainer?.linked == true -> PowerLink.THERE
    sensors.none { it.role == "Power" } || sensors.any { it.role == "Power" && it.connected } -> PowerLink.THERE
    powerAvg == 0 && power10s == 0 -> PowerLink.NONE
    else -> PowerLink.LOST
}

/**
 * The top bar. Left, the clock. Right, the Karoo's battery as a number with a battery beside it (red from 20 % down).
 * Between them the sensors, each a short name with a mark: a green dot while it is linked; a hollow ring when it is
 * simply not there (no gears heard on this bike, a power meter that has not woken), which is no alarm; and the whole
 * name on red when something in use has gone (power meter, strap, GPS fix, trainer), so that a lost sensor is seen
 * without being read.
 *
 * While a vehicle is behind, the bar says so by its colour and by nothing else: amber, red for one closing fast. What
 * it holds does not change or move. A count, metres and closing speed in the bar cannot be read in that moment; the
 * radar lane at the screen's edge is the display, the bar is only the signal. By day the bar is filled with the colour
 * and everything on it is drawn in the ink that reads on that fill; at night nothing big is lit, so only the clock and
 * the rule take the colour.
 */
@Composable
fun StatusBar(state: RideState) {
    val page = LocalPalette.current
    val alert: Color? = if (state.vehicles.isEmpty()) null else if (isFast(state.vehicles)) RadarFast else RadarWarn
    val filled = alert != null && !page.night
    // On the filled bar everything is in one ink (white on red, dark on amber): green dots and a red battery would not read there.
    val on = if (filled) onFill(alert!!) else null
    val palette = if (on != null) page.copy(bg = alert!!, ink = on, dim = on) else page
    CompositionLocalProvider(LocalPalette provides palette) {
    Row(Modifier.fillMaxWidth().height(px(BAR)).background(palette.bg).padding(horizontal = px(14)), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        Digits(state.clock, BAR_CLOCK, color = if (alert != null && page.night) page.accent(alert) else palette.ink)
        // true: linked. false: gone, and it matters. null: not there, which is fine.
        val drivetrain = dev.karooride.Drivetrain.of(dev.karooride.Live.bike.value)
        // A strap never heard after the search at the start is not being worn: a quiet ring, not a red chip ([SensorStatus.absent]).
        val strap = state.sensors.firstOrNull { it.role == "Heart rate" }
        val heart: Boolean? = if (strap == null) (if (state.heartRate > 0) true else null) else if (strap.connected) true else if (strap.absent) null else false
        val power: Boolean? = when (state.powerLink()) { PowerLink.THERE -> true; PowerLink.LOST -> false; PowerLink.NONE -> null }
        val gearsMark = drivetrain.label to (if (drivetrain.linked(state)) true else null)
        // The radar has no mark of its own while all is well (the lane's green line says it is there). One that was
        // linked on this ride and has gone ([dev.karooride.SensorStatus.lost]) must be known at once: its name on red,
        // in the gears' place, for as long as it is gone. Always four marks, so nothing in the bar moves for it; a
        // fifth would make three columns and shift every mark.
        val radarLost = state.sensors.any { it.role == "Radar" && it.lost }
        val gears = if (radarLost) "RADAR" to false else gearsMark
        val marks: List<Pair<String, Boolean?>> =
            // On the trainer, the trainer and the strap are all there is. This holds before the first pedal stroke too: a
            // trainer that is heard, with no power meter awake, is the power source to be, so the bar must not say "no power".
            if (state.indoor) listOf("TRAINER" to (state.trainer?.linked == true), "HR" to heart)
            else if (state.trainer?.linked == true && state.sensors.none { it.role == "Power" && it.connected } && state.sensors.isNotEmpty()) listOf("TRAINER" to true, "HR" to heart, gears, "GPS" to state.hasFix)
            else if (state.sensors.isEmpty()) listOf("PWR" to true, "HR" to true, "RADAR" to true)       // screenshots and mock-ups
            else listOf("PWR" to power, "HR" to heart, gears, "GPS" to state.hasFix)
        // Two rows of two: four names in the width a line of two takes, each at a size that is a word, not a speck.
        Column(verticalArrangement = Arrangement.spacedBy(px(3))) {
            for (pair in marks.chunked(2)) Row(horizontalArrangement = Arrangement.spacedBy(px(10))) {
                // A column's width, so that the second column lines up; a longer name (TRAINER, RADAR) simply takes more.
                for ((name, ok) in pair) SensorMark(name, ok, on, Modifier.widthIn(min = px(66)))
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(px(6)), verticalAlignment = Alignment.CenterVertically) {
            val charging = dev.karooride.Live.charging.value
            val low = state.batteryPct <= 20 && !charging       // on the cable a low battery is being dealt with: no alarm
            val color = if (low && on == null) palette.accent(RadarFast) else palette.ink
            if (dev.karooride.Live.muted.value) MuteMark(palette.dim, Modifier.size(px(26)))
            if (charging) BoltMark(color, Modifier.size(px(20), px(36)))
            BatteryMark(state.batteryPct, color, Modifier.size(px(20), px(36)))
            Row(verticalAlignment = Alignment.Bottom) {
                Digits("${state.batteryPct}", 44, color = color)
                Digits("%", 20, color = if (low) color else palette.dim, weight = FontWeight.SemiBold)
            }
        }
    }
    }
    Box(Modifier.fillMaxWidth().height(px(1)).background(if (alert != null) page.accent(alert) else page.rule))
}

/** One sensor's name and mark. [on]: the single ink of a bar filled with the alert colour, or null on the ordinary bar. */
@Composable
private fun SensorMark(name: String, ok: Boolean?, on: Color?, modifier: Modifier) {
    val palette = LocalPalette.current
    Row(modifier, horizontalArrangement = Arrangement.spacedBy(px(5)), verticalAlignment = Alignment.CenterVertically) {
        // Lost: the name on red. On a bar that is itself amber or red, the name reversed out of the bar's own ink
        // instead, which reads on both.
        if (ok == false) Box(Modifier.clip(RoundedCornerShape(px(4))).background(on ?: palette.accent(RadarFast)).padding(horizontal = px(6))) { T(name, 21, color = if (on != null) palette.bg else if (palette.night) OnLight else OnDark, spacing = 0.03f) }
        else {
            if (ok == null) Box(Modifier.size(px(12)).clip(CircleShape).background(palette.dim).padding(px(2.5f)).clip(CircleShape).background(palette.bg))
            else Box(Modifier.size(px(12)).clip(CircleShape).background(on ?: palette.accent(RadarClear)))
            T(name, 21, weight = FontWeight.SemiBold, color = if (ok == null) palette.dim.copy(alpha = 0.75f) else palette.dim, spacing = 0.03f)
        }
    }
}

/** A battery standing up, filled as far as it is charged. */
@Composable
private fun BatteryMark(percent: Int, color: Color, modifier: Modifier) = androidx.compose.foundation.Canvas(modifier) {
    val w = size.width; val h = size.height; val line = w * 0.13f; val cap = h * 0.08f
    drawRoundRect(color, androidx.compose.ui.geometry.Offset(w * 0.3f, 0f), androidx.compose.ui.geometry.Size(w * 0.4f, cap * 1.6f), androidx.compose.ui.geometry.CornerRadius(line))
    drawRoundRect(color, androidx.compose.ui.geometry.Offset(line / 2, cap + line / 2), androidx.compose.ui.geometry.Size(w - line, h - cap - line), androidx.compose.ui.geometry.CornerRadius(w * 0.16f), style = androidx.compose.ui.graphics.drawscope.Stroke(line))
    val inner = h - cap - 4 * line; val fill = inner * (percent.coerceIn(0, 100) / 100f).coerceAtLeast(0.06f)
    drawRect(color, androidx.compose.ui.geometry.Offset(2 * line, h - 2 * line - fill), androidx.compose.ui.geometry.Size(w - 4 * line, fill))
}

/** Charging: a lightning bolt as tall as the battery it stands beside. */
@Composable
private fun BoltMark(color: Color, modifier: Modifier) = androidx.compose.foundation.Canvas(modifier) {
    val w = size.width; val h = size.height
    drawPath(androidx.compose.ui.graphics.Path().apply {
        moveTo(w * 0.62f, h * 0.04f); lineTo(w * 0.05f, h * 0.56f); lineTo(w * 0.44f, h * 0.56f)
        lineTo(w * 0.34f, h * 0.98f); lineTo(w * 0.95f, h * 0.42f); lineTo(w * 0.56f, h * 0.42f); close()
    }, color)
}

/** Sounds are off: a bell with a stroke through it. */
@Composable
private fun MuteMark(color: Color, modifier: Modifier) = androidx.compose.foundation.Canvas(modifier) {
    val s = size.width; val line = s * 0.1f
    val bell = androidx.compose.ui.graphics.Path().apply { moveTo(s * 0.2f, s * 0.72f); lineTo(s * 0.3f, s * 0.58f); lineTo(s * 0.3f, s * 0.4f); quadraticBezierTo(s * 0.32f, s * 0.16f, s * 0.5f, s * 0.16f); quadraticBezierTo(s * 0.68f, s * 0.16f, s * 0.7f, s * 0.4f); lineTo(s * 0.7f, s * 0.58f); lineTo(s * 0.8f, s * 0.72f); close() }
    drawPath(bell, color, style = androidx.compose.ui.graphics.drawscope.Stroke(line, join = androidx.compose.ui.graphics.StrokeJoin.Round))
    drawCircle(color, s * 0.07f, androidx.compose.ui.geometry.Offset(s * 0.5f, s * 0.84f))
    drawLine(color, androidx.compose.ui.geometry.Offset(s * 0.12f, s * 0.1f), androidx.compose.ui.geometry.Offset(s * 0.88f, s * 0.92f), line * 1.2f, cap = androidx.compose.ui.graphics.StrokeCap.Round)
}

private fun isFast(vehicles: List<Vehicle>) = vehicles.any { it.closingKmh >= FAST_CLOSING_KMH }

/** Width of the radar lane, always kept free at the right edge of every page. */
const val LANE = 28

/**
 * The road behind, down the right edge: nearest at the top. Empty while no radar is linked, a green line while it
 * is and the road is clear, one block per vehicle otherwise. Its width never changes.
 */
@Composable
fun RadarLane(state: RideState) {
    val palette = LocalPalette.current
    val vehicles = state.vehicles
    // No sensor list at all is a mock-up or a screenshot: drawn as if the radar were on.
    val radarOn = state.sensors.isEmpty() || state.sensors.any { it.role == "Radar" && it.connected }
    val color = palette.accent(if (isFast(vehicles)) RadarFast else RadarWarn)
    Row(Modifier.fillMaxHeight().width(px(LANE))) {
        Box(Modifier.fillMaxHeight().width(px(2)).background(if (vehicles.isEmpty()) palette.rule else color))
        BoxWithConstraints(Modifier.fillMaxHeight().weight(1f).background(palette.soft)) {
            if (vehicles.isEmpty()) {
                if (radarOn && dev.karooride.Live.roadSure.value) Box(Modifier.align(Alignment.CenterEnd).fillMaxHeight().width(px(6)).background(palette.accent(RadarClear)))
                return@BoxWithConstraints
            }
            val carHeight = px(40)
            val travel = maxHeight - carHeight - px(12)
            for (vehicle in vehicles) {
                val fraction = (vehicle.distanceM.toFloat() / RADAR_RANGE_M).coerceIn(0f, 1f)
                Box(
                    Modifier
                        .offset(x = px(3), y = px(6) + travel * fraction)
                        .size(px(20), carHeight)
                        .clip(RoundedCornerShape(px(6)))
                        .background(color),
                )
            }
        }
    }
}

/** Which of the three pages this is, as dots: page names are not something to read while riding. */
@Composable
fun Pager(current: Int, count: Int = PAGES) {
    val palette = LocalPalette.current
    Row(Modifier.fillMaxWidth().height(px(16)), horizontalArrangement = Arrangement.spacedBy(px(10), Alignment.CenterHorizontally), verticalAlignment = Alignment.CenterVertically) {
        for (index in 0 until count) Box(Modifier.size(px(if (index == current) 9 else 7)).clip(CircleShape).background(if (index == current) palette.ink else palette.rule))
    }
}
const val PAGES = 3

/**
 * The smallest type for anything that matters while moving, in design pixels. Found on the road: 44 to 54 is the limit
 * of what can be read while riding, and anything smaller cannot be read at all.
 */
const val READ_MIN = 56
