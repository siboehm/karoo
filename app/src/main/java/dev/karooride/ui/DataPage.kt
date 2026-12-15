package dev.karooride.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.width
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import dev.karooride.RideState
import dev.karooride.Zones
import dev.karooride.formatElapsed

/** The main ride page: power as the hero, then heart rate and the climbing done, ride time and distance, gear, cadence and speed. */
@Composable
fun DataPage(state: RideState, palette: Palette, pager: Int = 0, /** A tap on the workout block: the start button. */ onGo: () -> Unit = {}) = RideScreen(state, palette) {
    CueStrip(state)
    // Without a power meter the heart rate takes the big block. Only while no power has been seen at all this ride:
    // a pedal that drops out for a moment must not swap the page. And not while the trainer is heard, because that is
    // the power meter about to be used. [powerLink] is the rule; the map and climb pages follow it too.
    val noPower = state.powerLink() == PowerLink.NONE
    // The widths are cut for the widest value each cell has to hold beside the radar lane: "14:32" and "1:42:07".
    if (noPower) {
        HeartHero(state, Modifier.weight(1f))
        Row(Modifier.height(px(150))) {
            // Three digits before the point (a descent, or a GPS glitch on one) fill the cell: the tenth goes.
            Cell("km/h", if (state.speedKmh < 99.95) "%.1f".format(state.speedKmh) else whole(state.speedKmh), null, 100, Modifier.weight(1f))
            VRule()
            ElevationCell(state, Modifier.weight(1.25f))
        }
        HRule()
    } else {
        // A workout takes the power block's place: the same number, against the step's target instead of the zones.
        val workout = state.workout
        if (workout != null) WorkoutBlock(workout, Modifier.weight(1f), onGo) else PowerHero(state, Modifier.weight(1f))
        // In the order they are read on a ride, after power: heart rate, the climbing done, ride time, distance.
        // No clock here: it is in the bar.
        Row(Modifier.height(px(150))) {
            val zone = Zones.heartRate(state.heartRate)
            Cell("Heart rate", "${state.heartRate}", null, 100, Modifier.weight(1f)) { Chip("Z$zone", heartRateZoneColor(zone)) }
            VRule()
            ElevationCell(state, Modifier.weight(1.25f))
        }
        HRule()
    }
    Row(Modifier.height(px(128))) {
        // From ten hours on there is a digit more: set smaller, it keeps its seconds.
        Cell("Ride time", formatElapsed(state.elapsedS), null, if (state.elapsedS < 36000) 76 else 64, Modifier.weight(1.3f))
        VRule()
        // From 100 km on the digits need the room the unit had.
        Cell("Dist", kmText(state.distanceKm), if (state.distanceKm < 99.95) "km" else null, 76, Modifier.weight(1f))
    }
    HRule()
    Row(Modifier.height(px(104))) {
        GearCell(state, Modifier.weight(1f))
        VRule()
        Cell("Cadence", "${state.cadence}", null, READ_MIN, Modifier.weight(0.9f))
        VRule()
        // Without a power meter the speed already has a big cell above, so this one shows the altitude.
        if (noPower) Cell("Alt", whole(state.altitudeM), "m", READ_MIN, Modifier.weight(1.1f))
        else Cell("km/h", "%.1f".format(state.speedKmh), null, READ_MIN, Modifier.weight(1.1f))
    }
    Pager(pager)
}

/** Heart rate as the main reading, in its zone colour. */
@Composable
private fun HeartHero(state: RideState, modifier: Modifier) = androidx.compose.foundation.layout.BoxWithConstraints(modifier) {
    // The turn strip takes height from this block when it shows; then the digits shrink and the footnote goes.
    val tight = maxHeight < px(320)
    val zone = Zones.heartRate(state.heartRate)
    val tone = LocalPalette.current.tone(if (state.heartRate == 0) ZoneColors[0] else heartRateZoneColor(zone))
    Row(Modifier.fillMaxSize().background(tone.fill).padding(horizontal = px(16), vertical = px(14))) {
        Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.SpaceBetween) {
            Label(if (state.heartRate == 0 && !state.strapUnworn()) "Heart rate · no signal" else "Heart rate", color = tone.label)
            Row(horizontalArrangement = Arrangement.spacedBy(px(10))) {
                T(if (state.heartRate == 0) "–" else "${state.heartRate}", if (tight) 150 else 176, Modifier.alignByBaseline(), color = tone.ink)
                T("bpm", 44, Modifier.alignByBaseline(), FontWeight.SemiBold, tone.label.copy(alpha = 0.85f))
            }
            if (!tight) Label(if (state.strapUnworn()) "No strap, no power meter" else "No power meter", Modifier.padding(bottom = px(8)), color = tone.label, size = 24) else androidx.compose.foundation.layout.Spacer(Modifier.height(px(2)))
        }
        ZoneLadder(if (state.heartRate == 0) 0 else zone, 5, tone)
    }
}

/** In the colour of the current power zone, so the zone reads without reading the number. */
@Composable
private fun PowerHero(state: RideState, modifier: Modifier) = androidx.compose.foundation.layout.BoxWithConstraints(modifier) {
    // The turn strip takes 85 design pixels from this block when it shows; the digits shrink to make room.
    val tight = maxHeight < px(320)
    val zone = Zones.power(state.power10s)
    // The power meter gave power earlier and is gone now: a dash on grey, as the heart block has for a strap without
    // a signal. Not a zero, which is coasting.
    val lost = state.powerLink() == PowerLink.LOST
    val tone = LocalPalette.current.tone(if (lost) ZoneColors[0] else powerZoneColor(zone))
    Row(Modifier.fillMaxSize().background(tone.fill).padding(horizontal = px(16), vertical = px(if (tight) 8 else 14))) {
        Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.SpaceBetween) {
            Label(if (lost) "Power · no signal" else "Power · 10 s", color = tone.label)
            Row(horizontalArrangement = Arrangement.spacedBy(px(10))) {
                // Four digits (1000 W and up) only fit at a smaller size, and without the unit.
                T(if (lost) "–" else "${state.power10s}", if (tight) 124 else if (state.power10s < 1000) 176 else 150, Modifier.alignByBaseline(), color = tone.ink)
                if (!lost && state.power10s < 1000) T("W", 44, Modifier.alignByBaseline(), FontWeight.SemiBold, tone.label.copy(alpha = 0.85f))
            }
            Row(Modifier.padding(bottom = px(if (tight) 0 else 6)), horizontalArrangement = Arrangement.spacedBy(px(18))) {
                for (text in listOf("AVG ${state.powerAvg}", "NP ${state.powerNp}")) {
                    T(text, 30, weight = FontWeight.SemiBold, color = tone.quiet, spacing = 0.04f)
                }
            }
        }
        ZoneLadder(if (lost) 0 else zone, 7, tone)
    }
}

/**
 * The gears, named after the bike's drivetrain (AXS, Di2). The rear gear is the number; on a 2× the chainrings stand
 * in front of it as bars, the one in use filled. The whole cell turns red at either end of the cassette. While
 * nothing is heard from the gears the cell is quiet: a dimmed dash, no alarm.
 */
@Composable
private fun GearCell(state: RideState, modifier: Modifier, drivetrain: dev.karooride.Drivetrain = dev.karooride.Drivetrain.of(dev.karooride.Live.bike.value)) {
    val palette = LocalPalette.current
    val known = state.gear >= 0 && state.gearCount > 0
    val end = state.gearAtEnd
    val tone = palette.tone(RadarFast)
    androidx.compose.foundation.layout.Box(modifier.background(if (end) tone.fill else Color.Transparent)) {
        val inks = when { end -> palette.copy(ink = tone.ink, dim = tone.ink); !known -> palette.copy(ink = palette.dim); else -> palette }
        androidx.compose.runtime.CompositionLocalProvider(LocalPalette provides inks) {
            val rings = if (known) state.gearFrontCount else 0
            Cell(if (!end) drivetrain.label else if (state.gear == LOWEST_GEAR_INDEX) "Lowest" else "Highest", if (known) "${state.gear + 1}" else "–", if (known) "/${state.gearCount}" else null, READ_MIN, Modifier,
                lead = if (rings < 2) null else { { Chainrings(state.gearFront, rings, inks.ink, Modifier.alignBy { it.measuredHeight }.padding(end = px(4))) } },
                labelCaps = end)
        }
    }
}
/** Index 0 is the big cog. Measured: index 0 gave 1.47 m per crank turn, index 11 gave 7.20. */
const val LOWEST_GEAR_INDEX = 0

/**
 * The chainrings of a 2× (or 3×), seen from the side: one circle inside the other, the ring the chain is on drawn
 * heavy and the others as a hairline. As tall as the digits beside it and standing on their baseline.
 */
@Composable
private fun Chainrings(active: Int, count: Int, ink: Color, modifier: Modifier) {
    val u = LocalU.current
    Canvas(modifier.size(px(39))) {     // 39: the height of a READ_MIN digit
        val unit = u.toPx(); val heavy = 6 * unit; val hair = 2 * unit
        for (i in 0 until count) {
            // The small ring is a little over half the big one, as 34 teeth are to 50.
            val outer = size.width / 2 * (0.58f + 0.42f * i / (count - 1))
            val w = if (i == active) heavy else hair
            drawCircle(if (i == active) ink else ink.copy(alpha = 0.5f), outer - w / 2, style = androidx.compose.ui.graphics.drawscope.Stroke(w))
        }
    }
}

/**
 * The zone without colour: its number, large, over a ladder of one block per zone, filled from the bottom up to the
 * current one. The height reads at a glance and in sunlight, where the block's colour washes out. Zone 0: no signal,
 * an empty ladder and no number.
 */
@Composable
private fun ZoneLadder(zone: Int, count: Int, tone: Tone) {
    val u = LocalU.current
    val palette = LocalPalette.current
    Column(Modifier.width(px(72)).fillMaxHeight(), horizontalAlignment = Alignment.End) {
        Digits(if (zone > 0) "Z$zone" else "", 60, color = tone.ink)
        Canvas(Modifier.fillMaxWidth().weight(1f).padding(top = px(10))) {
            val unit = u.toPx()
            val gap = 5 * unit
            val h = (size.height - gap * (count - 1)) / count
            for (i in 0 until count) {
                val y = size.height - (i + 1) * h - i * gap
                if (i < zone) drawRect(tone.ink, Offset(0f, y), Size(size.width, h))
                else drawRect(if (palette.night) palette.rule else tone.ink.copy(alpha = 0.45f), Offset(1.5f * unit, y + 1.5f * unit), Size(size.width - 3 * unit, h - 3 * unit), style = androidx.compose.ui.graphics.drawscope.Stroke(3 * unit))
            }
        }
    }
}

/**
 * The climbing done this ride, in metres: up and down in one cell, each on its own line behind a triangle. No label:
 * the triangles say what it is, and two lines a step over [READ_MIN] need the cell's whole height.
 */
@Composable
private fun ElevationCell(state: RideState, modifier: Modifier) = androidx.compose.foundation.layout.Column(
    // Barlow's digits stand a little below the box [T] gives them: the lower line needs the room down to the rule.
    modifier.fillMaxHeight().padding(start = px(14), end = px(10), top = px(2), bottom = px(0)),
    verticalArrangement = Arrangement.SpaceEvenly,
) {
    for ((up, metres) in listOf(true to state.ascentM, false to state.descentM)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(px(12))) {
            UpDown(up, Modifier.size(px(26)))
            T("$metres", ELEVATION_SIZE)
        }
    }
}

/** A solid triangle, point up for ascent and down for descent. */
@Composable
private fun UpDown(up: Boolean, modifier: Modifier) {
    val ink = LocalPalette.current.dim
    androidx.compose.foundation.Canvas(modifier) {
        val w = size.width; val h = size.height * 0.8f; val top = (size.height - h) / 2
        val path = androidx.compose.ui.graphics.Path().apply {
            if (up) { moveTo(w / 2, top); lineTo(w, top + h); lineTo(0f, top + h) } else { moveTo(0f, top); lineTo(w, top); lineTo(w / 2, top + h) }
            close()
        }
        drawPath(path, ink)
    }
}

/** Two lines in the 150-pixel cell: a step over [READ_MIN]; five digits ("12345") fit beside the triangle. */
private const val ELEVATION_SIZE = 60
