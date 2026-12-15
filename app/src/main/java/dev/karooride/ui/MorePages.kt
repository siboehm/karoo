package dev.karooride.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.background
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import dev.karooride.RideState
import dev.karooride.offerShown
import dev.karooride.Route
import dev.karooride.formatElapsed

/**
 * The next turn as one line: arrow, distance, the way it leads onto. Only when the turn is close, as a strip of its own
 * that pushes the page down; with [slot] (the climb page) in a place kept free for it, [SLOT_H] tall, from [CLIMB_TURN_SHOWN_M] on.
 */
@Composable
fun CueStrip(state: RideState, slot: Boolean = false) {
    val palette = LocalPalette.current
    if (state.offerShown()) { OfferStrip(state.offer!!, slot); return }
    val near = state.cueDistM in 0..CUE_NEAR_M
    if (!near && !(slot && state.cueDistM in 0..CLIMB_TURN_SHOWN_M)) return
    val urgent = state.cueDistM in 0..CUE_URGENT_M
    // Near a turn the strip is as loud as the radar alert: amber, then red inside the last stretch. At night the
    // colour is in the type and in a bar down the strip's left edge, not in a lit block.
    val alert = if (urgent) RadarFast else RadarWarn
    val fill = if (near) palette.tone(alert).fill else palette.soft
    val ink = if (near) palette.tone(alert).ink else palette.ink
    val u = LocalU.current
    Row(Modifier.fillMaxWidth().height(px(if (slot) SLOT_H else 84)).background(fill)
        .drawBehind { if (near && palette.night) drawRect(ink, size = androidx.compose.ui.geometry.Size(6 * u.toPx(), size.height)) }
        .padding(start = px(12), end = px(12), bottom = px(if (slot) 5 else 0)),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(px(12))) {
        // Near the turn, a small picture of the junction itself (which arm is the route's) instead of a generic arrow; not
        // in the climb page's slot, where it would be too small to tell the arms apart.
        val route = dev.karooride.RideService.route
        val tiles = dev.karooride.MapTiles.instance ?: junctionTilesForTests
        if (!slot && tiles != null && state.cueIndex in 1 until route.size - 1) JunctionView(route, state.cueIndex, tiles, ink, 76)
        else TurnArrow(state.cueKind, ink, if (slot) 50 else 60)
        val distance = if (state.cueDistM >= 1000) "%.1f km".format(state.cueDistM / 1000f) else "${state.cueDistM / 10 * 10} m"
        if (slot) Digits(distance, READ_MIN, color = ink) else T(distance, READ_MIN, color = ink)
        val name = state.cueName.replace(" Fire Road", " FR").replace(" Fr Road", " FR").replace(" Avenue", " Ave").replace(" Boulevard", " Blvd").replace(" Drive", " Dr").ifEmpty { when (state.cueKind) { "L", "SL", "UL" -> "left"; else -> "right" } }
        // Beside the junction picture there is room for about 15 letters at full size; a longer name is set smaller rather than cut.
        T(name, if (slot) (if (name.length > 12) 30 else 38) else if (name.length > 15) 25 else 30, Modifier.weight(1f), FontWeight.SemiBold, ink, ellipsis = true)
    }
    if (!slot) HRule()
}

/** The climb page shows the next turn from this far out. */
const val CLIMB_TURN_SHOWN_M = 2000
/** Height of the place the climb page keeps for a turn, a workout or an offer: none of them moves anything else there. */
const val SLOT_H = 64

/**
 * A route that has just arrived from the server, offered in the strip ([dev.karooride.RouteOffers]): NEW, its name, how
 * long it is and how much it climbs, and the mark of the button that takes it (bottom-right, or the right hood button).
 * Nothing is chosen without a press. While riding, the line under it runs out with the offer's time.
 */
@Composable
fun OfferStrip(offer: dev.karooride.RouteOffer, slot: Boolean = false) {
    val palette = LocalPalette.current
    val u = LocalU.current
    val green = palette.accent(RadarClear)
    Row(Modifier.fillMaxWidth().height(px(if (slot) SLOT_H else 84)).background(palette.soft)
        .drawBehind {
            drawRect(green, size = androidx.compose.ui.geometry.Size(6 * u.toPx(), size.height))
            if (offer.left < 1f) drawRect(green, Offset(6 * u.toPx(), size.height - 5 * u.toPx()), androidx.compose.ui.geometry.Size((size.width - 6 * u.toPx()) * offer.left.coerceIn(0f, 1f), 5 * u.toPx()))
        }.padding(start = px(18), end = px(14)),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(px(12))) {
        if (slot) {
            // One line: the climb page keeps no more room than that.
            Chip("NEW", RadarClear)
            T(offer.name, 36, Modifier.weight(1f), color = palette.ink, ellipsis = true)
            T("%.0f km".format(offer.distanceM / 1000.0), 36, color = palette.ink)
        } else
        // Sat a little high: the line of the offer's time runs along the bottom edge.
        Column(Modifier.weight(1f).padding(bottom = px(7)), verticalArrangement = Arrangement.spacedBy(px(3))) {
            T(offer.name, 32, color = palette.ink, ellipsis = true)
            Row(horizontalArrangement = Arrangement.spacedBy(px(8)), verticalAlignment = Alignment.CenterVertically) {
                Chip("NEW", RadarClear)
                T("%.0f km · +%d m".format(offer.distanceM / 1000.0, offer.climbM), 25, weight = FontWeight.SemiBold, color = palette.dim)
            }
        }
        GlyphIcon(Glyph.SELECT, 38, palette.ink)
    }
    if (!slot) HRule()
}

/**
 * The one strip of the map and climb pages. While a workout is on it is the workout's, and the turn's only when the
 * turn is close enough to be urgent; otherwise it is the turn strip.
 */
@Composable
fun StripSlot(state: RideState, slot: Boolean = false) {
    val workout = state.workout
    if (workout != null && !state.offerShown() && state.cueDistM !in 0..CUE_URGENT_M) WorkoutStrip(workout, slot) else CueStrip(state, slot)
}
/** Whether the climb page's slot is taken ([StripSlot] with slot = true draws something). */
fun RideState.slotTaken() = offerShown() || workout != null || cueDistM in 0..CLIMB_TURN_SHOWN_M

/** Set by the screenshot tests, which have no running app to open the map files. */
var junctionTilesForTests: dev.karooride.MapTiles? = null

/**
 * The junction at route point [index], drawn so that the rider arrives from the bottom: every rideable way that meets
 * there as a thin line, the route's way through it as a bold one with an arrowhead.
 */
@Composable
private fun JunctionView(route: Route, index: Int, tiles: dev.karooride.MapTiles, color: Color, sizePx: Int) {
    tiles.version.value
    Canvas(Modifier.size(px(sizePx)).clip(androidx.compose.foundation.shape.RoundedCornerShape(px(6)))) {
        val s = size.width
        val span = 110f                                    // metres across the picture
        val lat0 = route.lat[index]; val lon0 = route.lon[index]
        val kx = 111_320.0 * kotlin.math.cos(Math.toRadians(lat0)); val ky = 110_540.0
        // Approach direction: from about 30 m before the junction.
        var j = index; while (j > 0 && route.dist[index] - route.dist[j] < 30f) j--
        val h = kotlin.math.atan2((route.lon[index] - route.lon[j]) * kx, (route.lat[index] - route.lat[j]) * ky)
        val cosH = kotlin.math.cos(h).toFloat(); val sinH = kotlin.math.sin(h).toFloat()
        val scale = s / span
        fun sx(la: Double, lo: Double): Float { val dx = ((lo - lon0) * kx).toFloat(); val dy = ((la - lat0) * ky).toFloat(); return s / 2 + (dx * cosH - dy * sinH) * scale }
        fun sy(la: Double, lo: Double): Float { val dx = ((lo - lon0) * kx).toFloat(); val dy = ((la - lat0) * ky).toFloat(); return s * 0.58f - (dx * sinH + dy * cosH) * scale }
        drawRect(color.copy(alpha = 0.10f))
        val dLat = span / ky; val dLon = span / kx
        val others = Path()
        val sources = if (junctionTilesForTests != null) tiles.tilesNow(lat0 - dLat, lat0 + dLat, lon0 - dLon, lon0 + dLon, 14) else tiles.tiles(lat0 - dLat, lat0 + dLat, lon0 - dLon, lon0 + dLon, 14)
        for (map in sources) for (w in 0 until map.ways) {
            if (map.cls[w].toInt() !in 0..5) continue      // only what a bike can take
            val a = map.start[w]; val b = map.start[w + 1]
            var near = false
            for (i in a until b) if (kotlin.math.abs(map.lat[i] / 1e6 - lat0) < dLat && kotlin.math.abs(map.lon[i] / 1e6 - lon0) < dLon) { near = true; break }
            if (!near) continue
            for (i in a until b) { val la = map.lat[i] / 1e6; val lo = map.lon[i] / 1e6; if (i == a) others.moveTo(sx(la, lo), sy(la, lo)) else others.lineTo(sx(la, lo), sy(la, lo)) }
        }
        val round = Stroke(width = s * 0.085f, cap = androidx.compose.ui.graphics.StrokeCap.Round, join = androidx.compose.ui.graphics.StrokeJoin.Round)
        drawPath(others, color.copy(alpha = 0.38f), style = round)
        // The route's way through: 50 m in, 45 m out.
        var a = index; while (a > 0 && route.dist[index] - route.dist[a] < 50f) a--
        var z = index; while (z < route.size - 1 && route.dist[z] - route.dist[index] < 45f) z++
        val ours = Path(); for (i in a..z) { val x = sx(route.lat[i], route.lon[i]); val y = sy(route.lat[i], route.lon[i]); if (i == a) ours.moveTo(x, y) else ours.lineTo(x, y) }
        drawPath(ours, color, style = Stroke(width = s * 0.14f, cap = androidx.compose.ui.graphics.StrokeCap.Round, join = androidx.compose.ui.graphics.StrokeJoin.Round))
        val ex = sx(route.lat[z], route.lon[z]); val ey = sy(route.lat[z], route.lon[z])
        val px0 = sx(route.lat[z - 1], route.lon[z - 1]); val py0 = sy(route.lat[z - 1], route.lon[z - 1])
        val len = kotlin.math.hypot((ex - px0).toDouble(), (ey - py0).toDouble()).toFloat().coerceAtLeast(0.01f)
        val ux = (ex - px0) / len; val uy = (ey - py0) / len; val l = s * 0.26f
        drawPath(Path().apply { moveTo(ex + ux * l * 0.6f, ey + uy * l * 0.6f); lineTo(ex - uy * l * 0.6f, ey + ux * l * 0.6f); lineTo(ex + uy * l * 0.6f, ey - ux * l * 0.6f); close() }, color)
    }
}

const val CUE_NEAR_M = 400
const val CUE_URGENT_M = 120

/** Drawn, not typed: the font has no arrows. */
@Composable
private fun TurnArrow(kind: String, color: Color, sizePx: Int = 34) = Canvas(Modifier.size(px(sizePx))) {
    val s = size.width
    val right = kind.endsWith("R")
    fun px(x: Float) = (if (right) 1 - x else x) * s
    val stroke = Stroke(width = s * 0.13f, cap = androidx.compose.ui.graphics.StrokeCap.Round, join = androidx.compose.ui.graphics.StrokeJoin.Round)
    val body = Path(); val head = Path()
    fun headAt(x: Float, y: Float, dx: Float, dy: Float) {   // arrowhead at (x, y) pointing along (dx, dy)
        val l = 0.26f; val nx = -dy; val ny = dx
        head.moveTo(px(x - dx * l + nx * l * 0.7f), (y - dy * l + ny * l * 0.7f) * s); head.lineTo(px(x), y * s); head.lineTo(px(x - dx * l - nx * l * 0.7f), (y - dy * l - ny * l * 0.7f) * s)
    }
    when (kind.removeSuffix("L").removeSuffix("R").ifEmpty { "T" }) {
        "T" -> { body.moveTo(px(0.7f), 0.92f * s); body.lineTo(px(0.7f), 0.42f * s); body.lineTo(px(0.16f), 0.42f * s); headAt(0.14f, 0.42f, -1f, 0f) }                 // L / R
        "S" -> if (kind == "S") { body.moveTo(0.5f * s, 0.92f * s); body.lineTo(0.5f * s, 0.14f * s); head.moveTo(0.3f * s, 0.34f * s); head.lineTo(0.5f * s, 0.1f * s); head.lineTo(0.7f * s, 0.34f * s) }
               else { body.moveTo(px(0.68f), 0.92f * s); body.lineTo(px(0.68f), 0.58f * s); body.lineTo(px(0.26f), 0.16f * s); headAt(0.24f, 0.14f, -0.707f, -0.707f) }   // SL / SR
        else -> { body.moveTo(px(0.74f), 0.92f * s); body.lineTo(px(0.74f), 0.3f * s); body.lineTo(px(0.3f), 0.3f * s); body.lineTo(px(0.3f), 0.8f * s); headAt(0.3f, 0.84f, 0f, 1f) }   // UL / UR
    }
    drawPath(body, color, style = stroke); drawPath(head, color, style = stroke)
}

/**
 * The name plate. Android shows it as the window background while the app's process starts, from the picture
 * `res/drawable-nodpi/splash.png`; that picture is this composable, rendered. After a change: `./dev shots`, then copy
 * `shots/splash.png` there.
 */
@Composable
fun Splash() = Box(Modifier.fillMaxSize().background(Color(0xFF141413)), contentAlignment = Alignment.Center) {
    T("Ride", 150, color = Color(0xFFFAF9F5))
}

/** What is connected, what it last said, and how much battery it has left. */
@Composable
fun SensorsPage(state: RideState, palette: Palette, pager: Int, confirmNewRide: Boolean) = RideScreen(state, palette) {
    Column(Modifier.weight(1f).fillMaxWidth()) {
        for (s in state.sensors) {
            SensorRow(s.role, if (s.connected) s.value.ifEmpty { "connected" } else "searching", s.name, s.connected, s.batteryPct?.let { "$it%" } ?: s.batteryWord ?: "")
            HRule()
        }
        SensorRow("GPS", if (state.hasFix) "±%.0f m".format(state.gpsAccuracyM) else "no fix", "", state.hasFix, "")
        HRule()
        SensorRow("Recording", "${state.logLines} lines", if (state.moving) "moving" else "stopped", state.logLines > 0, "${state.batteryPct}%")
        HRule()
        Row(Modifier.fillMaxWidth().padding(horizontal = px(14), vertical = px(12)), horizontalArrangement = Arrangement.SpaceBetween) {
            Label("Ride time ${formatElapsed(state.elapsedS)} · %.1f km".format(state.distanceKm))
        }
        Box(Modifier.weight(1f))
        Row(Modifier.fillMaxWidth().padding(horizontal = px(14)), horizontalArrangement = Arrangement.Center) { Label("Map data © OpenStreetMap contributors", size = 14) }
        Box(Modifier.fillMaxWidth().padding(px(14)).clip(androidx.compose.foundation.shape.RoundedCornerShape(px(6)))
            .background(if (confirmNewRide) RadarFast else palette.soft).padding(vertical = px(16)), contentAlignment = Alignment.Center) {
            T(if (confirmNewRide) "PRESS AGAIN TO ZERO THE RIDE" else "NEW RIDE · BOTTOM-RIGHT BUTTON", 22, color = if (confirmNewRide) OnDark else palette.ink, spacing = 0.04f)
        }
    }
    Pager(pager)
}

@Composable
private fun SensorRow(title: String, value: String, detail: String, ok: Boolean, right: String) {
    val palette = LocalPalette.current
    Row(Modifier.fillMaxWidth().height(px(76)).padding(horizontal = px(14)), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(px(12))) {
        Box(Modifier.size(px(14)).clip(CircleShape).background(if (ok) RadarClear else palette.rule))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(px(6))) {
            Label(if (detail.isEmpty()) title else "$title · $detail", size = 16)
            T(value, 34, color = if (ok) palette.ink else palette.dim)
        }
        T(right, 30, weight = FontWeight.SemiBold, color = palette.dim)
    }
}
