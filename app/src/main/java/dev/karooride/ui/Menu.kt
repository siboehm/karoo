package dev.karooride.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import dev.karooride.RideState
import dev.karooride.Route
import dev.karooride.RouteInfo
import dev.karooride.SyncBlock
import dev.karooride.SyncPhase
import dev.karooride.SyncUp
import dev.karooride.SyncView
import dev.karooride.formatElapsed

/**
 * The ride menu (held bottom-right) and its second screen, the route picker. Both work the same way: the two top
 * buttons move the cursor (left up, right down), bottom-right does what the cursor is on, bottom-left goes back; a
 * tap on anything does it directly. The four marks in the corners of the screen, beside the four buttons, say so.
 */
enum class MenuItem { ROUTE, OTHER_ROUTE, WORKOUT, WORKOUT_AGAIN, WORKOUT_SKIP, SOUND, SYNC, CONTINUE, END }

/**
 * What the cursor can stand on, in the order it moves. The route's switch is always first, so with a route on
 * "hold bottom-right, press bottom-right" turns it off; ending the ride is always last, one press up from the top.
 */
fun menuItems(routeOn: Boolean, previous: Boolean, canEnd: Boolean, workoutOn: Boolean = false, workouts: Boolean = false, sync: Boolean = false): List<MenuItem> = listOfNotNull(
    MenuItem.ROUTE, MenuItem.OTHER_ROUTE.takeIf { routeOn },
    MenuItem.WORKOUT.takeIf { workoutOn || workouts }, MenuItem.WORKOUT_AGAIN.takeIf { workoutOn }, MenuItem.WORKOUT_SKIP.takeIf { workoutOn },
    MenuItem.SOUND, MenuItem.SYNC.takeIf { sync }, MenuItem.CONTINUE.takeIf { previous }, MenuItem.END.takeIf { canEnd })

/** Whether there is a ride to end: the rule of RideService.endRide, which ignores anything under 50 m and 30 s. */
fun canEndRide(state: RideState) = state.distanceKm * 1000 >= 50 || state.elapsedS >= 30

/**
 * The ride menu. Top to bottom: the route being followed (its profile, how far along, what is left) with its
 * switch and the way to the other routes; the workout's switch (off: it leads to the planned workouts, [today]'s
 * named on it; on: with "this step again" and "next step" beside it); the sound switch, and beside it the sync
 * with the server ([SyncCell]; absent on a Karoo that is not provisioned to fetch); the last ride, to be taken
 * up again; this ride, to be ended. [previous] is the last ride as RideService.previousRide gives it
 * ("18.4 km · 1:12"), [routeCount] and [workoutCount] how many are on the Karoo.
 */
@Composable
fun RideMenu(state: RideState, palette: Palette, at: MenuItem, route: Route, previous: String?, routeCount: Int, muted: Boolean, sync: SyncView = SyncView(),
             today: dev.karooride.WorkoutInfo? = null, workoutCount: Int = 0,
             /** Counts up a few times a second while a sync is at work: the arrow of the SYNC cell moves with it. */ beat: Int = 1,
             onTap: (MenuItem) -> Unit = {}, onBack: () -> Unit = {}) = RideScreen(state, palette, goMark = false) {
    val routeOn = route.size > 1
    KeyStrip(Glyph.UP, Glyph.DOWN)
    HRule()
    if (routeOn) { RouteCard(state, route); HRule() }
    Row(Modifier.weight(1f)) {
        MenuCell(MenuItem.ROUTE, at, "Route", Modifier.weight(1.25f), onTap, trailing = { Switch(routeOn) }) { T(if (routeOn) "ON" else "OFF", READ_MIN) }
        if (routeOn) {
            VRule()
            MenuCell(MenuItem.OTHER_ROUTE, at, "Routes", Modifier.weight(1f), onTap, trailing = { GlyphIcon(Glyph.NEXT, 40, LocalPalette.current.ink) }) { T("$routeCount", READ_MIN) }
        }
    }
    HRule()
    val workout = state.workout
    Row(Modifier.weight(1f)) {
        val label = workout?.name?.ifEmpty { null } ?: today?.let { "Workout · today ${it.name}" } ?: "Workout"
        MenuCell(MenuItem.WORKOUT, at, label, Modifier.weight(1.5f), onTap, enabled = workout != null || workoutCount > 0, trailing = { Switch(workout != null) }) { T(if (workout != null) "ON" else if (workoutCount > 0) "OFF" else "–", READ_MIN) }
        if (workout != null) {
            VRule()
            MenuCell(MenuItem.WORKOUT_AGAIN, at, "Step again", Modifier.weight(1f), onTap, trailing = {}) { GlyphIcon(Glyph.AGAIN, 44, LocalPalette.current.ink) }
            VRule()
            MenuCell(MenuItem.WORKOUT_SKIP, at, "Next step", Modifier.weight(1f), onTap, trailing = {}) { GlyphIcon(Glyph.SKIP, 44, LocalPalette.current.ink) }
        }
    }
    HRule()
    Row(Modifier.weight(1f)) {
        MenuCell(MenuItem.SOUND, at, "Sound", Modifier.weight(1f), onTap, trailing = { Switch(!muted) }) { T(if (muted) "OFF" else "ON", READ_MIN) }
        if (sync.ready) { VRule(); SyncCell(sync, state, at, routeCount, workoutCount, beat, Modifier.weight(1.2f), onTap) }
    }
    HRule()
    val last = previous?.split(" km · ")?.takeIf { it.size == 2 }
    MenuCell(MenuItem.CONTINUE, at, "Continue last ride", Modifier.weight(1f), onTap, enabled = last != null, trailing = { GlyphIcon(Glyph.PLAY, 40, LocalPalette.current.ink) }) {
        if (last != null) Totals(last[0], last[1]) else T("–", READ_MIN)
    }
    HRule()
    MenuCell(MenuItem.END, at, "End ride", Modifier.weight(1f), onTap, enabled = canEndRide(state), color = RadarFast, trailing = { GlyphIcon(Glyph.STOP, 40, LocalPalette.current.ink) }) {
        Totals("%.1f".format(state.distanceKm), formatElapsed(state.elapsedS).substringBeforeLast(':'))
    }
    HRule()
    KeyStrip(Glyph.BACK, Glyph.SELECT, onLeft = onBack)
}

/** A time of day as the bar's clock writes it. */
private fun clockText(at: Long): String = java.text.SimpleDateFormat("HH:mm", java.util.Locale.US).format(java.util.Date(at))

/**
 * The sync with the server, and the way to start one now. Numbers and marks, no prose. One big mark says where things
 * stand, and each kind of state has a form of its own, so that "just synced" cannot be taken for "still waiting":
 *
 * - At rest, a disc. Green with a tick: everything ridden is off the Karoo; beside it the time it last was in step
 *   with the server. Amber with an arrow: a ride (or the rest of one) is still on the Karoo; the time is the last
 *   sync's, dimmed.
 * - At work, a bare mark that moves, a number and a bar that fills: the seconds waited for Wi-Fi under the Wi-Fi fan;
 *   the percent of the logs that have gone, under an arrow rising from the Karoo; the objects fetched ("12/51") under
 *   an arrow coming down. Every sync shows itself so, asked for or not; the one after END RIDE from its first second.
 * - Over, for a few seconds: the green disc again, with "+1" for a new route or workout, else the new time. It then
 *   simply stays, as the resting state.
 * - Not possible, in red and struck through, by the link that failed: the Wi-Fi fan (none came back), the cloud
 *   (Wi-Fi, but no answer from the bucket), the speed (not while the bike moves). Then the amber disc, if a ride waits.
 *
 * Choosing the cell always does the same thing: a full sync now (routes and workouts fetched, logs sent).
 * Small in the caption: how many routes and workouts are on the Karoo.
 */
@Composable
private fun RowScope.SyncCell(sync: SyncView, state: RideState, at: MenuItem, routes: Int, workouts: Int, beat: Int, modifier: Modifier, onTap: (MenuItem) -> Unit) {
    val chosen = at == MenuItem.SYNC
    Selected(chosen, modifier.fillMaxHeight().pointerInput(Unit) { detectTapGestures { onTap(MenuItem.SYNC) } }, LocalPalette.current.ink) {
        val palette = LocalPalette.current
        // Colours as type on a dark ground (night, or under the day cursor's black block) are the lifted ones.
        val dark = palette.night || chosen
        fun hue(c: Color) = if (dark) Night.accent(c) else c
        val green = hue(RadarClear); val red = hue(RadarFast); val amber = hue(if (dark) RadarWarn else ZoneColors[4])
        val time = if (sync.syncedAt > 0) clockText(sync.syncedAt) else "–"
        // For what is not there: an arc of the Wi-Fi mark not yet reached, the cloud behind a Wi-Fi that did not come.
        val faint = if (palette.night) androidx.compose.ui.graphics.lerp(palette.bg, palette.dim, 0.45f) else palette.rule
        val sending = sync.phase == SyncPhase.FETCHING && sync.sending
        Box(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize().padding(start = px(14), end = px(12), top = px(12), bottom = px(10)), verticalArrangement = Arrangement.SpaceBetween) {
                // The caption lines up with its neighbours' captions; the small numbers beside it are a little taller
                // and hang from the same line.
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.Top) {
                    Label("Sync")
                    Row(Modifier.offset(y = -px(2)), horizontalArrangement = Arrangement.spacedBy(px(10)), verticalAlignment = Alignment.CenterVertically) {
                        Count(Glyph.ROUTES, "$routes", palette.dim, palette.ink)
                        Count(Glyph.WORKOUTS, "$workouts", palette.dim, palette.ink)
                    }
                }
                Row(Modifier.fillMaxWidth().height(px(READ_MIN * 1.2f)), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    when (sync.phase) {
                        SyncPhase.IDLE -> when {
                            sync.delivered -> { T(time, READ_MIN); Disc(Glyph.CHECK, green, palette.bg, 50) }
                            sync.up == SyncUp.WAITING -> { T(time, READ_MIN, color = palette.dim); Disc(Glyph.SEND, amber, palette.bg, 50) }
                            else -> { T(time, READ_MIN); GlyphIcon(Glyph.SYNC, 44, palette.ink) }       // never synced yet: only what choosing does
                        }
                        SyncPhase.CONNECTING -> {
                            Row(horizontalArrangement = Arrangement.spacedBy(px(3))) { T("${sync.waitedMs / 1000}", READ_MIN, Modifier.alignByBaseline()); T("s", 15, Modifier.alignByBaseline(), FontWeight.SemiBold, palette.dim, 0.04f) }
                            WifiMark(1 + (sync.waitedMs / 500 % 3).toInt(), palette.ink, faint, null, 48)
                        }
                        SyncPhase.FETCHING -> {
                            if (sending && sync.toSend > 0) Row(horizontalArrangement = Arrangement.spacedBy(px(3))) {
                                T("${(sync.sent * 100 / sync.toSend).coerceIn(0, 100)}", READ_MIN, Modifier.alignByBaseline()); T("%", 22, Modifier.alignByBaseline(), FontWeight.SemiBold, palette.dim) }
                            else if (!sending && sync.total > 0) Fitting(listOf("${sync.done}/${sync.total}", "${sync.done}"), READ_MIN, Modifier.weight(1f, fill = false))
                            else T(time, READ_MIN, color = palette.dim)
                            Moving(up = sending, beat, palette.ink, 48)
                        }
                        SyncPhase.DONE -> { if (sync.added > 0) T("+${sync.added}", READ_MIN, color = green) else T(time, READ_MIN); Disc(Glyph.CHECK, green, palette.bg, 50) }
                        SyncPhase.CANNOT -> when (sync.block) {
                            SyncBlock.MOVING -> {
                                Row(horizontalArrangement = Arrangement.spacedBy(px(3))) { T(whole(state.speedKmh), READ_MIN, Modifier.alignByBaseline(), color = red); T("km/h", 15, Modifier.alignByBaseline(), FontWeight.SemiBold, red, 0.04f) }
                                Struck(red, palette.bg, 44) { GlyphIcon(Glyph.SYNC, 44, palette.dim) }
                            }
                            SyncBlock.NO_ANSWER -> { WifiMark(3, green, faint, null, 48); Struck(red, palette.bg, 56) { GlyphIcon(Glyph.CLOUD, 56, palette.dim) } }
                            else -> { WifiMark(0, palette.dim, palette.dim, red to palette.bg, 56); GlyphIcon(Glyph.CLOUD, 48, faint) }
                        }
                    }
                }
            }
            // How far it is: of the wait for a network, of the logs' bytes, of the objects to fetch. Inside the night cursor's frame.
            val part = when {
                sync.phase == SyncPhase.CONNECTING -> if (sync.waitMs > 0) sync.waitedMs.toFloat() / sync.waitMs else 0f
                sending -> if (sync.toSend > 0) sync.sent.toFloat() / sync.toSend else 0f
                sync.phase == SyncPhase.FETCHING -> if (sync.total > 0) sync.done.toFloat() / sync.total else 0f
                else -> -1f
            }
            if (part >= 0f) Box(Modifier.align(Alignment.BottomStart).padding(px(4)).fillMaxWidth().height(px(8)).background(if (palette.night) faint else palette.rule)) {
                Box(Modifier.fillMaxWidth(part.coerceIn(0f, 1f)).fillMaxHeight().background(if (sync.phase == SyncPhase.FETCHING) green else palette.ink))
            }
        }
    }
}

/** A state at rest: a disc of [color] with [glyph] cut out of it in the [ground]'s colour. */
@Composable
private fun Disc(glyph: Glyph, color: Color, ground: Color, sizePx: Int) = Box(Modifier.size(px(sizePx)), contentAlignment = Alignment.Center) {
    Canvas(Modifier.fillMaxSize()) { drawCircle(color) }
    GlyphIcon(glyph, sizePx * 27 / 50, ground)
}

/**
 * Something on its way, and moving: an arrow that rises from a line ([up]: the logs leaving the Karoo) or comes down
 * onto one (what the server sends), a step with every [beat] (three steps, then again from the start; when nothing
 * counts the beat it stands in the middle). No animation clock: the screen is drawn from state here, as everywhere.
 */
@Composable
private fun Moving(up: Boolean, beat: Int, color: Color, sizePx: Int) = Canvas(Modifier.size(px(sizePx))) {
    val s = size.width
    val step = Math.floorMod(beat, 3)                      // 0: setting out, 1: on its way, 2: arriving
    val stroke = s * 0.15f
    // The line it leaves or lands on.
    drawLine(color, Offset(0.14f * s, 0.92f * s), Offset(0.86f * s, 0.92f * s), stroke, StrokeCap.Round)
    val shift = (step - 1) * 0.11f * s * if (up) -1 else 1
    val ink = if (step == 1) color else color.copy(alpha = color.alpha * 0.45f)
    val top = 0.16f * s + shift; val bottom = 0.68f * s + shift
    drawLine(ink, Offset(0.5f * s, top), Offset(0.5f * s, bottom), stroke, StrokeCap.Round)
    val head = Path().apply {
        if (up) { moveTo(0.22f * s, top + 0.28f * s); lineTo(0.5f * s, top); lineTo(0.78f * s, top + 0.28f * s) }
        else { moveTo(0.22f * s, bottom - 0.28f * s); lineTo(0.5f * s, bottom); lineTo(0.78f * s, bottom - 0.28f * s) }
    }
    drawPath(head, ink, style = Stroke(stroke, cap = StrokeCap.Round, join = StrokeJoin.Round))
}

/** A small mark with its number, for the caption line of the sync cell. */
@Composable
private fun Count(glyph: Glyph, text: String, mark: Color, ink: Color) = Row(horizontalArrangement = Arrangement.spacedBy(px(3)), verticalAlignment = Alignment.CenterVertically) {
    GlyphIcon(glyph, 17, mark)
    T(text, 21, weight = FontWeight.SemiBold, color = ink)
}

/**
 * [content] struck through in [color], with a little of the [ground] on either side of the stroke so that it stays a
 * stroke over anything.
 */
@Composable
private fun Struck(color: Color, ground: Color, sizePx: Int, content: @Composable () -> Unit) = Box(Modifier.size(px(sizePx)), contentAlignment = Alignment.Center) {
    content()
    Canvas(Modifier.fillMaxSize()) {
        val s = size.width
        drawLine(ground, Offset(0.12f * s, 0.12f * s), Offset(0.88f * s, 0.88f * s), s * 0.28f, StrokeCap.Round)
        drawLine(color, Offset(0.12f * s, 0.12f * s), Offset(0.88f * s, 0.88f * s), s * 0.13f, StrokeCap.Round)
    }
}

/**
 * The Wi-Fi fan: its dot and the first [lit] of its three arcs in [color], the rest in [quiet]. [strike]: struck
 * through in its first colour over its second.
 */
@Composable
private fun WifiMark(lit: Int, color: Color, quiet: Color, strike: Pair<Color, Color>?, sizePx: Int) = Canvas(Modifier.size(px(sizePx))) {
    val s = size.width
    val centre = Offset(0.5f * s, 0.8f * s)
    drawCircle(if (lit >= 0) color else quiet, 0.085f * s, centre)
    for (k in 1..3) {
        val r = s * (0.02f + 0.22f * k)
        drawArc(if (k <= lit) color else quiet, 225f, 90f, false, Offset(centre.x - r, centre.y - r), Size(2 * r, 2 * r), style = Stroke(s * 0.11f, cap = StrokeCap.Round))
    }
    if (strike != null) {
        drawLine(strike.second, Offset(0.14f * s, 0.14f * s), Offset(0.86f * s, 0.9f * s), s * 0.28f, StrokeCap.Round)
        drawLine(strike.first, Offset(0.14f * s, 0.14f * s), Offset(0.86f * s, 0.9f * s), s * 0.13f, StrokeCap.Round)
    }
}

/** Distance and moving time of a ride, as two readings. */
@Composable
private fun RowScope.Totals(km: String, time: String) {
    T(km, READ_MIN, Modifier.alignByBaseline())
    T("km", 15, Modifier.alignByBaseline().padding(end = px(14)), FontWeight.SemiBold, LocalPalette.current.dim, 0.04f)
    T(time, READ_MIN, Modifier.alignByBaseline())
    T("h", 15, Modifier.alignByBaseline(), FontWeight.SemiBold, LocalPalette.current.dim, 0.04f)
}

/** The route being followed: its name, its profile with the ridden part shaded and the rider on it, and what is left of it. */
@Composable
private fun RouteCard(state: RideState, route: Route) {
    val palette = LocalPalette.current
    val i = route.place(state.routeIndex)
    Column(Modifier.fillMaxWidth().height(px(150)).padding(start = px(14), end = px(10), top = px(12), bottom = px(10)), verticalArrangement = Arrangement.SpaceBetween) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(px(14)), verticalAlignment = Alignment.CenterVertically) {
            Label(route.name, Modifier.weight(1f), color = palette.ink, size = 22, ellipsis = true)
            val from = maxOf(i, 0)
            Label("%.1f km · %.0f m up".format((route.lengthM - route.dist[from]) / 1000, route.ascentAfter(from)), size = 22)
        }
        Profile(route, i, palette, Modifier.fillMaxWidth().height(px(84)))
    }
}

/** The whole route as a small profile, ridden part shaded, rider marked. */
@Composable
private fun Profile(route: Route, index: Int, palette: Palette, modifier: Modifier) = Canvas(modifier) {
    if (route.size < 2) return@Canvas
    val lo = route.ele.min(); val hi = route.ele.max(); val span = (hi - lo).coerceAtLeast(10f)
    val dot = size.width / 60
    fun x(i: Int) = size.width * route.dist[i] / route.lengthM
    fun y(i: Int) = dot + (size.height - dot) * (1 - (route.ele[i] - lo) / span)
    val area = Path().apply { moveTo(0f, size.height); for (i in 0 until route.size) lineTo(x(i), y(i)); lineTo(size.width, size.height); close() }
    drawPath(area, palette.soft)
    if (index > 0) {
        val done = Path().apply { moveTo(0f, size.height); for (i in 0..index) lineTo(x(i), y(i)); lineTo(x(index), size.height); close() }
        drawPath(done, palette.dim.copy(alpha = if (palette.night) 0.35f else 0.45f))
    }
    val line = Path().apply { for (i in 0 until route.size) if (i == 0) moveTo(x(i), y(i)) else lineTo(x(i), y(i)) }
    drawPath(line, palette.ink, style = Stroke(width = size.width / 220, join = StrokeJoin.Round))
    if (index >= 0) { drawCircle(palette.bg, dot * 1.45f, Offset(x(index), y(index))); drawCircle(Color(0xFF1565C0), dot, Offset(x(index), y(index))) }
}

/**
 * One thing in the menu, laid out as the cells of the ride pages are: a small label over a big value, here with a
 * picture of what choosing it does at the right ([trailing]). [color] is the cell's own colour (red for ending the ride).
 */
@Composable
private fun RowScope.MenuCell(item: MenuItem, at: MenuItem, label: String, modifier: Modifier, onTap: (MenuItem) -> Unit, enabled: Boolean = true, color: Color? = null,
                              trailing: @Composable () -> Unit, value: @Composable RowScope.() -> Unit) = MenuCellBody(item, at, label, modifier.fillMaxHeight(), onTap, enabled, color, trailing, value)
@Composable
private fun ColumnScope.MenuCell(item: MenuItem, at: MenuItem, label: String, modifier: Modifier, onTap: (MenuItem) -> Unit, enabled: Boolean = true, color: Color? = null,
                                 trailing: @Composable () -> Unit, value: @Composable RowScope.() -> Unit) = MenuCellBody(item, at, label, modifier.fillMaxWidth(), onTap, enabled, color, trailing, value)

@Composable
private fun MenuCellBody(item: MenuItem, at: MenuItem, label: String, modifier: Modifier, onTap: (MenuItem) -> Unit, enabled: Boolean, color: Color?,
                         trailing: @Composable () -> Unit, value: @Composable RowScope.() -> Unit) {
    val palette = LocalPalette.current
    val own = color?.let { palette.accent(it) }
    // A thing that cannot be chosen now (no earlier ride, nothing ridden yet) keeps its place, dimmed.
    val base = if (!enabled) palette.copy(ink = palette.rule, dim = palette.rule) else if (own != null) palette.copy(ink = own, dim = own) else palette
    Selected(item == at && enabled, modifier.pointerInput(item, enabled) { detectTapGestures { if (enabled) onTap(item) } }, color ?: palette.ink, base) {
        Column(Modifier.fillMaxSize().padding(start = px(14), end = px(14), top = px(12), bottom = px(10)), verticalArrangement = Arrangement.SpaceBetween) {
            Label(label, ellipsis = true)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Row(horizontalArrangement = Arrangement.spacedBy(px(4)), content = value)
                trailing()
            }
        }
    }
}

/**
 * The cursor. By day the chosen thing is a solid block of [color] with its type reversed out, as a zone block is; at
 * night it is a frame of that colour on a barely lifted ground, so that the menu lights up no more than a ride page.
 * Inside, [LocalPalette] carries the colours to draw with.
 */
@Composable
fun Selected(on: Boolean, modifier: Modifier, color: Color, base: Palette = LocalPalette.current, content: @Composable () -> Unit) {
    val palette = LocalPalette.current
    val shown = when {
        !on -> base
        palette.night -> base.copy(bg = palette.soft)
        else -> onFill(color).let { if (color == palette.ink) palette.copy(bg = palette.ink, ink = palette.bg, dim = palette.bg, rule = palette.dim) else palette.copy(bg = color, ink = it, dim = it, rule = it) }
    }
    val frame = if (on && palette.night) Modifier.background(palette.soft).border(px(4), palette.accent(color)) else if (on) Modifier.background(shown.bg) else Modifier
    Box(modifier.then(frame)) { CompositionLocalProvider(LocalPalette provides shown) { content() } }
}

/** An on/off switch, drawn: green with the knob to the right when on, an empty outline with the knob to the left when off. */
@Composable
private fun Switch(on: Boolean) {
    val palette = LocalPalette.current
    val u = LocalU.current
    val green = Night.accent(RadarClear)            // the lifted green: it also has to read on the day cursor's black
    Canvas(Modifier.size(px(84), px(44))) {
        val unit = u.toPx(); val r = size.height / 2; val line = 3.5f * unit
        if (on) {
            drawRoundRect(green, size = size, cornerRadius = CornerRadius(r))
            drawCircle(OnDark, r - 5 * unit, Offset(size.width - r, r))
        } else {
            drawRoundRect(palette.dim, Offset(line / 2, line / 2), Size(size.width - line, size.height - line), CornerRadius(r), style = Stroke(line))
            drawCircle(palette.dim, r - 8 * unit, Offset(r, r))
        }
    }
}

enum class Glyph { UP, DOWN, BACK, SELECT, NEXT, PLAY, STOP, PAUSE, AGAIN, SKIP, SYNC, CHECK, FETCH, SEND, ROUTES, WORKOUTS, CLOUD }

/** The marks of the menu, drawn (the font has none of them). */
@Composable
fun GlyphIcon(glyph: Glyph, sizePx: Int, color: Color, modifier: Modifier = Modifier) = Canvas(modifier.size(px(sizePx))) {
    val s = size.width
    val stroke = Stroke(width = s * 0.16f, cap = StrokeCap.Round, join = StrokeJoin.Round)
    fun chevron(x0: Float, y0: Float, x1: Float, y1: Float, x2: Float, y2: Float) = drawPath(Path().apply { moveTo(x0 * s, y0 * s); lineTo(x1 * s, y1 * s); lineTo(x2 * s, y2 * s) }, color, style = stroke)
    when (glyph) {
        Glyph.UP -> chevron(0.14f, 0.68f, 0.5f, 0.3f, 0.86f, 0.68f)
        Glyph.DOWN -> chevron(0.14f, 0.32f, 0.5f, 0.7f, 0.86f, 0.32f)
        Glyph.BACK -> chevron(0.66f, 0.14f, 0.3f, 0.5f, 0.66f, 0.86f)
        Glyph.NEXT -> chevron(0.34f, 0.14f, 0.7f, 0.5f, 0.34f, 0.86f)
        Glyph.SELECT -> { drawCircle(color, s * 0.42f, style = Stroke(s * 0.12f)); drawCircle(color, s * 0.2f) }
        Glyph.PLAY -> drawPath(Path().apply { moveTo(0.2f * s, 0.1f * s); lineTo(0.9f * s, 0.5f * s); lineTo(0.2f * s, 0.9f * s); close() }, color)
        Glyph.STOP -> drawRoundRect(color, Offset(0.12f * s, 0.12f * s), Size(0.76f * s, 0.76f * s), CornerRadius(0.1f * s))
        Glyph.PAUSE -> for (x in listOf(0.18f, 0.58f)) drawRoundRect(color, Offset(x * s, 0.12f * s), Size(0.24f * s, 0.76f * s), CornerRadius(0.06f * s))
        // Back to the start of the step: a bar with a triangle pointing at it. On to the next: the mirror image.
        Glyph.AGAIN -> { drawRoundRect(color, Offset(0.1f * s, 0.14f * s), Size(0.16f * s, 0.72f * s), CornerRadius(0.05f * s))
            drawPath(Path().apply { moveTo(0.92f * s, 0.12f * s); lineTo(0.32f * s, 0.5f * s); lineTo(0.92f * s, 0.88f * s); close() }, color) }
        Glyph.SKIP -> { drawRoundRect(color, Offset(0.74f * s, 0.14f * s), Size(0.16f * s, 0.72f * s), CornerRadius(0.05f * s))
            drawPath(Path().apply { moveTo(0.08f * s, 0.12f * s); lineTo(0.68f * s, 0.5f * s); lineTo(0.08f * s, 0.88f * s); close() }, color) }
        // Two arrows chasing each other round a circle: fetch and send.
        Glyph.SYNC -> for (from in listOf(200f, 20f)) {
            val r = 0.36f * s; val sweep = 118f
            drawArc(color, from, sweep, false, Offset(0.5f * s - r, 0.5f * s - r), Size(2 * r, 2 * r), style = Stroke(s * 0.13f, cap = StrokeCap.Round))
            val e = Math.toRadians((from + sweep).toDouble()); val cos = Math.cos(e).toFloat(); val sin = Math.sin(e).toFloat()
            val px = 0.5f * s + r * cos; val py = 0.5f * s + r * sin
            drawPath(Path().apply { moveTo(px - sin * 0.26f * s, py + cos * 0.26f * s); lineTo(px + cos * 0.19f * s, py + sin * 0.19f * s); lineTo(px - cos * 0.19f * s, py - sin * 0.19f * s); close() }, color)
        }
        Glyph.CHECK -> chevron(0.12f, 0.54f, 0.4f, 0.8f, 0.88f, 0.22f)
        // Down onto a line: coming in. Up and away: going out.
        Glyph.FETCH -> { drawLine(color, Offset(0.5f * s, 0.1f * s), Offset(0.5f * s, 0.62f * s), s * 0.14f, StrokeCap.Round); chevron(0.24f, 0.4f, 0.5f, 0.66f, 0.76f, 0.4f)
            drawLine(color, Offset(0.14f * s, 0.9f * s), Offset(0.86f * s, 0.9f * s), s * 0.14f, StrokeCap.Round) }
        Glyph.SEND -> { drawLine(color, Offset(0.5f * s, 0.9f * s), Offset(0.5f * s, 0.2f * s), s * 0.16f, StrokeCap.Round); chevron(0.2f, 0.46f, 0.5f, 0.14f, 0.8f, 0.46f) }
        // A road with a place at either end.
        Glyph.ROUTES -> { drawPath(Path().apply { moveTo(0.2f * s, 0.84f * s); cubicTo(0.2f * s, 0.3f * s, 0.8f * s, 0.7f * s, 0.8f * s, 0.16f * s) }, color, style = Stroke(s * 0.15f, cap = StrokeCap.Round))
            drawCircle(color, 0.15f * s, Offset(0.2f * s, 0.84f * s)); drawCircle(color, 0.15f * s, Offset(0.8f * s, 0.16f * s)) }
        // The steps of a workout.
        Glyph.WORKOUTS -> listOf(0.45f, 0.85f, 0.6f).forEachIndexed { i, h -> drawRect(color, Offset((0.08f + 0.3f * i) * s, (0.94f - h) * s), Size(0.24f * s, h * s)) }
        Glyph.CLOUD -> { drawRoundRect(color, Offset(0.06f * s, 0.5f * s), Size(0.88f * s, 0.34f * s), CornerRadius(0.17f * s))
            drawCircle(color, 0.2f * s, Offset(0.34f * s, 0.5f * s)); drawCircle(color, 0.27f * s, Offset(0.6f * s, 0.42f * s)) }
    }
}

/**
 * A strip across the top or the bottom of a menu screen with a mark at each end, beside the physical button it stands
 * for: up and down at the top, back and choose at the bottom. [centre] is free (a position in a list, a status).
 */
@Composable
private fun KeyStrip(left: Glyph, right: Glyph, onLeft: (() -> Unit)? = null, centre: @Composable () -> Unit = {}) {
    val ink = LocalPalette.current.ink
    Row(Modifier.fillMaxWidth().height(px(44)).padding(horizontal = px(14)), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
        // The whole left third takes the tap: the mark alone is too small a target for a gloved finger.
        Box(Modifier.weight(1f).fillMaxHeight().pointerInput(onLeft) { detectTapGestures { onLeft?.invoke() } }, contentAlignment = Alignment.CenterStart) { GlyphIcon(left, 24, ink) }
        centre()
        Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.CenterEnd) { GlyphIcon(right, 24, ink) }
    }
}

/**
 * Where the cursor is in a picker's list ("3 / 51"), and beside it the mark of a fetch while one runs: the list may
 * be about to grow.
 */
@Composable
private fun Place(selected: Int, count: Int, fetching: Boolean) = Row(horizontalArrangement = Arrangement.spacedBy(px(10)), verticalAlignment = Alignment.CenterVertically) {
    val palette = LocalPalette.current
    T("${selected + 1} / $count", 22, weight = FontWeight.SemiBold, color = palette.dim, spacing = 0.03f)
    if (fetching) GlyphIcon(Glyph.FETCH, 20, palette.ink)
}

/** How many routes the picker shows at once. */
const val PICKER_ROWS = 5

/**
 * The route picker, opened from the ride menu and used standing still. [rows] is the list in display order with
 * null for "no route" (first). Buttons as in the menu; by touch a tap on a row chooses it, a drag up or down moves
 * through the list, a tap on the back mark leaves. Each row: the name, then length, climbing, estimated moving time
 * and how far off the start is from [ref] (the rider, when there is a fix).
 */
@Composable
fun RoutePicker(state: RideState, palette: Palette, rows: List<RouteInfo?>, selected: Int, chosenId: String, ref: DoubleArray?,
                /** Ids of the routes the last fetch brought new: marked, so that the one just drawn is found among fifty. */
                fresh: Set<String> = emptySet(), fetching: Boolean = false,
                onTap: (Int) -> Unit = {}, onScroll: (Int) -> Unit = {}, onBack: () -> Unit = {}) = RideScreen(state, palette, goMark = false) {
    val step = with(androidx.compose.ui.platform.LocalDensity.current) { px(70).toPx() }
    Column(Modifier.weight(1f).fillMaxWidth().pointerInput(Unit) {
        var moved = 0f
        detectVerticalDragGestures(onDragStart = { moved = 0f }) { _, d ->
            moved += d
            while (moved <= -step) { onScroll(1); moved += step }
            while (moved >= step) { onScroll(-1); moved -= step }
        }
    }) {
        KeyStrip(Glyph.UP, Glyph.DOWN) { Place(selected, rows.size, fetching) }
        HRule()
        val first = (selected - PICKER_ROWS / 2).coerceIn(0, maxOf(rows.size - PICKER_ROWS, 0))
        for (i in first until first + PICKER_ROWS) {
            Selected(i == selected, Modifier.weight(1f).fillMaxWidth().pointerInput(i, rows.size) { detectTapGestures { if (i < rows.size) onTap(i) } }, palette.ink) {
                val shown = LocalPalette.current
                Column(Modifier.fillMaxSize().padding(horizontal = px(14)), verticalArrangement = Arrangement.spacedBy(px(10), Alignment.CenterVertically)) {
                    if (i < rows.size) {
                        val r = rows[i]
                        val current = (r?.id ?: "") == chosenId
                        T(if (r == null) "NO ROUTE" else r.name, 40, color = shown.ink, ellipsis = true)
                        val away = if (r?.start != null && ref != null) dev.karooride.RouteOrder.distanceKm(r.start[0], r.start[1], ref[0], ref[1]) else null
                        // With both chips in front, or "no turns" behind, the line is full: the distance to the start gives way.
                        val new = r != null && r.id in fresh
                        val off = away?.takeIf { listOf(current, r?.starred == true, new).count { it } < 2 && r?.cues != null }?.let { if (it < 10) "%.1f km off".format(it) else "%.0f km off".format(it) }
                        val noTurns = if (r != null && r.cues == null) "no turns" else null
                        // And where the line is still too long for its place (a chip, 100 km and more, four digits of climbing), the
                        // distance to the start goes first and then the time: what is shown is whole.
                        val detail = if (r == null) listOf("") else "%.0f km".format(r.distanceM / 1000.0).let { km -> listOf(
                            listOfNotNull(km, "+${r.climbM} m", r.timeText, off, noTurns), listOfNotNull(km, "+${r.climbM} m", r.timeText, noTurns), listOfNotNull(km, "+${r.climbM} m", noTurns),
                        ).map { it.joinToString(" · ") }.distinct() }
                        Row(horizontalArrangement = Arrangement.spacedBy(px(8)), verticalAlignment = Alignment.CenterVertically) {
                            if (new) Chip("NEW", RadarClear)
                            if (current) Chip("CHOSEN", ZoneColors[1])
                            if (r?.starred == true) Chip("STAR", RadarWarn)
                            Fitting(detail, 28, weight = FontWeight.SemiBold, color = shown.dim)
                        }
                    }
                }
            }
            HRule()
        }
        KeyStrip(Glyph.BACK, Glyph.SELECT, onLeft = onBack)
    }
}

/**
 * The planned workouts, opened from the ride menu and worked like the route picker. [rows] in display order
 * (today's first): each with its name, how long it is, its training stress and the day it is planned for, and its
 * profile as a sketch. Which variant of a workout is ridden is not chosen here or anywhere: the bike decides.
 */
@Composable
fun WorkoutPicker(state: RideState, palette: Palette, rows: List<Pair<dev.karooride.WorkoutInfo, dev.karooride.Workout?>>, selected: Int, activeId: String, today: String,
                  fresh: Set<String> = emptySet(), fetching: Boolean = false,
                  onTap: (Int) -> Unit = {}, onScroll: (Int) -> Unit = {}, onBack: () -> Unit = {}) = RideScreen(state, palette, goMark = false) {
    val step = with(androidx.compose.ui.platform.LocalDensity.current) { px(70).toPx() }
    Column(Modifier.weight(1f).fillMaxWidth().pointerInput(Unit) {
        var moved = 0f
        detectVerticalDragGestures(onDragStart = { moved = 0f }) { _, d ->
            moved += d
            while (moved <= -step) { onScroll(1); moved += step }
            while (moved >= step) { onScroll(-1); moved -= step }
        }
    }) {
        KeyStrip(Glyph.UP, Glyph.DOWN) { Place(selected, rows.size, fetching) }
        HRule()
        val first = (selected - PICKER_ROWS / 2).coerceIn(0, maxOf(rows.size - PICKER_ROWS, 0))
        for (i in first until first + PICKER_ROWS) {
            Selected(i == selected, Modifier.weight(1f).fillMaxWidth().pointerInput(i, rows.size) { detectTapGestures { if (i < rows.size) onTap(i) } }, palette.ink) {
                val shown = LocalPalette.current
                if (i < rows.size) Row(Modifier.fillMaxSize().padding(horizontal = px(14)), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(px(12))) {
                    val (info, workout) = rows[i]
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(px(10))) {
                        T(info.name, 40, color = shown.ink, ellipsis = true)
                        Row(horizontalArrangement = Arrangement.spacedBy(px(8)), verticalAlignment = Alignment.CenterVertically) {
                            if (info.file in fresh) Chip("NEW", RadarClear)
                            if (info.id == activeId) Chip("ON", WorkoutIn)
                            if (info.plannedDate == today) Chip("TODAY", ZoneColors[1])
                            T(listOfNotNull(Route.hm(info.durationS), "TSS ${info.tss}".takeIf { info.tss > 0 }, weekday(info.plannedDate).takeIf { info.plannedDate != today }).joinToString(" · "), 28, weight = FontWeight.SemiBold, color = shown.dim)
                        }
                    }
                    // The profile of what would be ridden on the road, in the colours of its power zones.
                    if (workout != null) WorkoutProfile(workout.steps(true), dev.karooride.Zones.ftp, shown, Modifier.size(px(128), px(60)))
                }
            }
            HRule()
        }
        KeyStrip(Glyph.BACK, Glyph.SELECT, onLeft = onBack)
    }
}

/** An ISO date as "Sat 14"; the text itself when it does not parse. */
fun weekday(date: String): String = try { java.time.LocalDate.parse(date).let { it.dayOfWeek.getDisplayName(java.time.format.TextStyle.SHORT, java.util.Locale.US) + " " + it.dayOfMonth } } catch (e: Exception) { date }
