package dev.karooride.ui

import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.res.ResourcesCompat
import dev.karooride.MapData
import dev.karooride.MapTiles
import dev.karooride.R
import dev.karooride.RideService
import dev.karooride.RideState
import dev.karooride.Route
import kotlin.math.cos
import kotlin.math.sin

/** Width of the map window in metres for each zoom step; NAVIGATE_IN cycles through them. */
val MAP_ZOOMS = intArrayOf(300, 600, 1500, 5000)

private val RouteColor = Color(0xFFC2185B)
private val TrackColor = Color(0xFF8A5A2B)
private val WaterColor = Color(0xFF3B82C4)
private val ContourColor = Color(0xFFB07A4A)

/** Map with the route, the ridden track and the rider. Heading-up while moving unless [northUp]. */
@Composable
fun MapPage(state: RideState, palette: Palette, zoom: Int, northUp: Boolean, map: MapData?, route: Route, pager: Int, tiles: MapTiles? = null, sync: Boolean = false,
            /** Where the map is centred after being dragged (lat, lon), or null to follow the rider. */ pan: DoubleArray? = null) = RideScreen(state, palette) {
    // The map still needs power, then distance covered. Power keeps its zone colour here too.
    Row(Modifier.height(px(128))) {
        // ... or, on a bike without a power meter, the heart rate in its place ([powerReading]).
        ReadingCell(state.powerReading(), 74, Modifier.weight(1.1f))
        VRule()
        Cell("Dist", kmText(state.distanceKm), "km", 74, Modifier.weight(1f))
    }
    HRule()
    StripSlot(state)
    Box(Modifier.weight(1f).fillMaxWidth().clipToBounds()) {
        MapCanvas(state, palette, MAP_ZOOMS[zoom], northUp, map, route, tiles, sync, pan)
        Box(Modifier.fillMaxWidth()) {
            val at = route.place(state.routeIndex)
            val text = when {
                map == null && tiles == null && !MapData.failed -> "LOADING MAP"
                pan != null -> "DRAGGED · BOTTOM-RIGHT TO RECENTRE"
                !state.hasFix -> "NO GPS FIX"
                route.size == 0 -> if (map == null && tiles == null) "NO MAP ON THE KAROO" else ""
                at < 0 -> "OFF ROUTE · ${state.offRouteM} M"
                else -> {
                    val km = (route.lengthM - route.dist[at]) / 1000; val up = route.ascentAfter(at)
                    val time = route.timeToGoS(at, state.elapsedS)
                    if (time >= 0) "%.1f KM · %s TO GO · %.0f M UP".format(km, Route.hm(time), up) else "%.1f KM · %.0f M UP TO GO".format(km, up)
                }
            }
            if (text.isNotEmpty()) Box(Modifier.fillMaxWidth().height(px(40))) { MapBanner(text, at < 0 && state.hasFix && (map != null || tiles != null) && route.size > 0) }
        }
    }
    Pager(pager)
}

@Composable
private fun MapBanner(text: String, warn: Boolean) {
    val palette = LocalPalette.current
    Canvas(Modifier.fillMaxSize()) { drawRect(if (warn) RadarWarn else palette.bg.copy(alpha = 0.85f)) }
    Row(Modifier.fillMaxSize(), horizontalArrangement = androidx.compose.foundation.layout.Arrangement.Center, verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        T(text, 28, color = if (warn) OnLight else palette.ink, spacing = 0.03f)
    }
}

@Composable
private fun MapCanvas(state: RideState, palette: Palette, widthM: Int, northUp: Boolean, map: MapData?, route: Route, tiles: MapTiles?, sync: Boolean, pan: DoubleArray?) {
    tiles?.version?.value   // redraw when a tile finishes loading
    val ctx = LocalContext.current
    val font = remember { try { ResourcesCompat.getFont(ctx, R.font.barlow_condensed_semibold) } catch (e: Exception) { Typeface.DEFAULT_BOLD } }
    val u = LocalU.current
    Canvas(Modifier.fillMaxSize()) {
        val unit = u.toPx()
        val c = drawContext.canvas.nativeCanvas
        val w = size.width; val h = size.height
        // Centre: the rider if there has been a fix, else the route's start, else the place in Setup.kt.
        // The last known position stays the centre when the fix is lost under trees.
        val known = state.lat != 0.0 || state.lon != 0.0
        val lat0 = pan?.get(0) ?: if (known) state.lat else if (route.size > 0) route.lat[0] else dev.karooride.setup.home?.lat ?: 0.0
        val lon0 = pan?.get(1) ?: if (known) state.lon else if (route.size > 0) route.lon[0] else dev.karooride.setup.home?.lon ?: 0.0
        val headingUp = !northUp && !state.headingDeg.isNaN()
        val heading = if (headingUp) Math.toRadians(state.headingDeg) else 0.0
        // The same place on the screen whether following the rider or dragged away: the map must not jump as a drag begins.
        val cx = w / 2; val cy = if (headingUp) h * 0.68f else h / 2
        val scale = w / widthM                                   // pixels per metre
        val kx = 111_320.0 * cos(Math.toRadians(lat0)); val ky = 110_540.0
        val cosH = cos(heading).toFloat(); val sinH = sin(heading).toFloat()
        fun sx(la: Double, lo: Double): Float { val dx = ((lo - lon0) * kx).toFloat(); val dy = ((la - lat0) * ky).toFloat(); return cx + (dx * cosH - dy * sinH) * scale }
        fun sy(la: Double, lo: Double): Float { val dx = ((lo - lon0) * kx).toFloat(); val dy = ((la - lat0) * ky).toFloat(); return cy - (dx * sinH + dy * cosH) * scale }

        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
        val far = widthM >= 5000
        run {
            // Farthest screen corner from the rider, in metres: everything that can be visible is within it.
            val reach = kotlin.math.hypot(maxOf(cx, w - cx).toDouble(), maxOf(cy, h - cy).toDouble()) / scale * 1.05
            val dLatD = reach / ky; val dLonD = reach / kx
            val sources: List<MapData> = if (tiles != null) {
                val z = if (widthM <= 1600) 14 else 13
                if (sync) tiles.tilesNow(lat0 - dLatD, lat0 + dLatD, lon0 - dLonD, lon0 + dLonD, z) else tiles.tiles(lat0 - dLatD, lat0 + dLatD, lon0 - dLonD, lon0 + dLonD, z)
            } else listOfNotNull(map)
            val dLat = (dLatD * 1e6).toInt(); val dLon = (dLonD * 1e6).toInt()
            val la0 = (lat0 * 1e6).toInt(); val lo0 = (lon0 * 1e6).toInt()
            val paths = Array(MapData.CLASSES) { android.graphics.Path() }
            val labelled = ArrayList<Triple<Float, Float, String>>(); val seenNames = HashSet<String>()
            val contourLabels = ArrayList<Triple<Float, Float, String>>()
            val close0 = widthM <= 700
            for (map in sources) map.query(la0 - dLat, la0 + dLat, lo0 - dLon, lo0 + dLon) { way ->
                val k = map.cls[way].toInt()
                if (far && (k == 3 || k == 6 || k == 7 || k == MapData.CONTOUR_MINOR)) return@query
                val p = paths[k]
                val a = map.start[way]; val b = map.start[way + 1]
                for (i in a until b) { val la = map.lat[i] / 1e6; val lo = map.lon[i] / 1e6; if (i == a) p.moveTo(sx(la, lo), sy(la, lo)) else p.lineTo(sx(la, lo), sy(la, lo)) }
                if (k >= MapData.WATER_AREA) p.close()
                val ni = map.nameIndex[way]
                if (ni >= 0 && b - a >= 2) {
                    val m = (a + b) / 2; val x = sx(map.lat[m] / 1e6, map.lon[m] / 1e6); val y = sy(map.lat[m] / 1e6, map.lon[m] / 1e6)
                    val inside = x > 30 * unit && x < w - 30 * unit && y > 40 * unit && y < h - 20 * unit
                    if (k == MapData.CONTOUR_MAJOR) { if (inside && !far && b - a >= 12 && contourLabels.size < 10) contourLabels.add(Triple(x, y, map.names[ni].removeSuffix("m"))) }
                    else if (!far && (k == 4 || k == 5 || k == 1 || (k == 2 && close0)) && inside && seenNames.size < 24 && seenNames.add(map.names[ni])) labelled.add(Triple(x, y, map.names[ni].replace(" Fire Road", " FR").replace(" Fr Road", " FR").replace(" Avenue", " Ave").replace(" Boulevard", " Blvd")))
                }
            }
            paint.style = Paint.Style.FILL
            val waterFill = Color(0xFFBFD9EE).let { if (palette.night) Color(0xFF12283A) else it }
            paint.color = waterFill.toArgb(); c.drawPath(paths[MapData.SEA_AREA], paint)
            paint.color = palette.bg.toArgb(); c.drawPath(paths[MapData.LAND_AREA], paint)
            paint.color = waterFill.toArgb(); c.drawPath(paths[MapData.WATER_AREA], paint)
            paint.style = Paint.Style.STROKE
            fun stroke(k: Int, color: Color, width: Float, dash: FloatArray? = null) {
                paint.color = color.toArgb(); paint.strokeWidth = width * unit
                paint.pathEffect = dash?.let { android.graphics.DashPathEffect(FloatArray(it.size) { i -> it[i] * unit }, 0f) }
                c.drawPath(paths[k], paint)
            }
            // Bold and few: the route and what can be ridden. Streams, service roads and hiking paths only up close.
            val close = widthM <= 700
            if (MapTiles.SHOW_CONTOURS) { stroke(MapData.CONTOUR_MINOR, ContourColor.copy(alpha = 0.35f), 1f); stroke(MapData.CONTOUR_MAJOR, ContourColor.copy(alpha = 0.6f), 1.6f) }
            if (close) stroke(7, WaterColor.copy(alpha = 0.5f), 2f)
            if (close) stroke(6, palette.dim.copy(alpha = 0.7f), 2.5f, floatArrayOf(3f, 7f))          // hiking only
            val road = if (palette.night) Color(0xFF4A5054) else Color(0xFFC4C9C6)
            if (close) stroke(3, road, 4f)
            stroke(2, road, if (far) 3f else 9f); stroke(1, if (palette.night) Color(0xFF6A7074) else Color(0xFF9AA19E), if (far) 5f else 11f); stroke(0, palette.dim, if (far) 6f else 12f)
            stroke(4, TrackColor, if (far) 3.5f else 7f)                                             // fire roads
            stroke(5, palette.ink, if (far) 3f else 6f, floatArrayOf(14f, 8f))                       // bike-legal trails
            paint.pathEffect = null

            // Route under the labels, over the map.
            if (route.size > 1) {
                val rp = android.graphics.Path()
                for (i in 0 until route.size) { val x = sx(route.lat[i], route.lon[i]); val y = sy(route.lat[i], route.lon[i]); if (i == 0) rp.moveTo(x, y) else rp.lineTo(x, y) }
                paint.color = palette.bg.toArgb(); paint.strokeWidth = (if (far) 9 else 18) * unit; c.drawPath(rp, paint)
                paint.color = RouteColor.toArgb(); paint.strokeWidth = (if (far) 6 else 12) * unit; c.drawPath(rp, paint)
            }
            // The ridden track.
            val tp = android.graphics.Path(); var first = true
            synchronized(RideService.track) { for (q in RideService.track) { val x = sx(q[0], q[1]); val y = sy(q[0], q[1]); if (first) { tp.moveTo(x, y); first = false } else tp.lineTo(x, y) } }
            paint.color = Color(0xFF1565C0).toArgb(); paint.strokeWidth = 6 * unit; c.drawPath(tp, paint)

            val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = font; textSize = 28 * unit; textAlign = Paint.Align.CENTER }
            fun label(x: Float, y: Float, s: String, color: Color) {
                val half = text.measureText(s) / 2 + 6 * unit
                val xc = if (2 * half >= w) w / 2 else x.coerceIn(half, w - half)
                text.style = Paint.Style.STROKE; text.strokeWidth = 5 * unit; text.color = palette.bg.toArgb(); c.drawText(s, xc, y, text)
                text.style = Paint.Style.FILL; text.color = color.toArgb(); c.drawText(s, xc, y, text)
            }
            // Keep labels apart: drop any that would sit on top of an earlier one.
            val placed = ArrayList<Pair<Float, Float>>()
            for ((x, y, s) in labelled) { if (placed.size < 7 && placed.none { kotlin.math.abs(it.first - x) < 200 * unit && kotlin.math.abs(it.second - y) < 60 * unit }) { placed.add(x to y); label(x, y, s, palette.ink) } }
            text.textSize = 15 * unit
            for ((x, y, sLabel) in contourLabels) { if (placed.none { kotlin.math.abs(it.first - x) < 60 * unit && kotlin.math.abs(it.second - y) < 20 * unit }) { placed.add(x to y); label(x, y, sLabel, ContourColor) } }
            text.textSize = 30 * unit
            val seenPlaces = HashSet<String>()
            for (map in sources) for (l in map.labels) {
                if (l.kind == 2 && widthM > 2500) continue
                val x = sx(l.lat, l.lon); val y = sy(l.lat, l.lon)
                if (x < 0 || x > w || y < 30 * unit || y > h || !seenPlaces.add(l.name)) continue
                label(x, y, if (l.kind == 0 && l.eleM > 0) "▲ ${l.name} ${l.eleM}" else l.name, palette.ink)
            }
        }
        // The rider: an arrow pointing the way of travel (up, when heading-up).
        val rx = if (known) sx(state.lat, state.lon) else cx; val ry = if (known) sy(state.lat, state.lon) else cy
        val rot = if (headingUp || state.headingDeg.isNaN()) 0f else state.headingDeg.toFloat()
        c.save(); c.rotate(rot, rx, ry)
        val arrow = android.graphics.Path().apply { moveTo(rx, ry - 26 * unit); lineTo(rx + 18 * unit, ry + 20 * unit); lineTo(rx, ry + 10 * unit); lineTo(rx - 18 * unit, ry + 20 * unit); close() }
        paint.style = Paint.Style.FILL; paint.color = Color(0xFF1565C0).toArgb(); c.drawPath(arrow, paint)
        paint.style = Paint.Style.STROKE; paint.color = Color.White.toArgb(); paint.strokeWidth = 4f * unit; c.drawPath(arrow, paint)
        c.restore()
        // Scale bar.
        val barM = when { widthM <= 400 -> 50; widthM <= 800 -> 100; widthM <= 2000 -> 300; else -> 1000 }
        paint.color = palette.ink.toArgb(); paint.strokeWidth = 3 * unit
        c.drawLine(12 * unit, h - 12 * unit, 12 * unit + barM * scale, h - 12 * unit, paint)
        val st = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = font; textSize = 22 * unit; color = palette.ink.toArgb() }
        c.drawText(if (barM >= 1000) "${barM / 1000} km" else "$barM m", 12 * unit, h - 18 * unit, st)
        if (!headingUp) c.drawText("N ↑", w - 44 * unit, h - 14 * unit, st)
    }
}
