package dev.karooride.ui

import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.karooride.R

/**
 * [night]: nothing big may be lit. Blocks that are filled with a colour by day stay black, and the colour moves into
 * the type ([tone]).
 */
data class Palette(val bg: Color, val ink: Color, val dim: Color, val rule: Color, val soft: Color, val night: Boolean = false)

val Day = Palette(Color(0xFFFAFAF7), Color(0xFF0A0C0D), Color(0xFF586064), Color(0xFFCFD4D0), Color(0xFFECEEE9))
val Night = Palette(Color(0xFF000000), Color(0xFFF2F2EA), Color(0xFF8D9498), Color(0xFF272B2D), Color(0xFF131617), night = true)

/** Power zones 1..7. */
val ZoneColors = listOf(0xFF7D868C, 0xFF2A78D6, 0xFF128A4A, 0xFFD9A400, 0xFFE8641A, 0xFFD32F2F, 0xFF8A3CC2).map { Color(it) }

val RadarClear = Color(0xFF128A4A)
val RadarWarn = Color(0xFFE8A200)
val RadarFast = Color(0xFFD32F2F)
val OnDark = Color(0xFFFFFFFF)
val OnLight = Color(0xFF1A1400)

fun powerZoneColor(zone: Int): Color = ZoneColors[zone - 1]

/** Heart rate has five zones; zone 5 borrows the red of power zone 6. */
fun heartRateZoneColor(zone: Int): Color = if (zone >= 5) ZoneColors[5] else ZoneColors[zone - 1]

/** Text colour that reads on a zone or radar fill. Only the yellows need dark text. */
fun onFill(fill: Color): Color = if (fill == ZoneColors[3] || fill == RadarWarn) OnLight else OnDark

/** The zone and alert colours as type on black: the same hues, lifted until digits in them read at night. */
private val Lit = (ZoneColors + RadarWarn).zip(listOf(0xFF9BA4AA, 0xFF4C9AF5, 0xFF2DBE6C, 0xFFE6B422, 0xFFF5803A, 0xFFFF5A52, 0xFFB872F0, 0xFFF0B020).map { Color(it) }).toMap()
fun lit(color: Color): Color = Lit[color] ?: color

/**
 * How a block of [color] is drawn. By day it is filled and the type on it is white (dark on the yellows). At night a
 * filled block is too bright, so it stays black and the colour is carried by the type: [ink] for the reading, [label]
 * for its caption, [quiet] for lesser numbers on the block.
 */
class Tone(val fill: Color, val ink: Color, val label: Color, val quiet: Color)
fun Palette.tone(color: Color): Tone = if (night) Tone(bg, lit(color), dim, ink) else onFill(color).let { Tone(color, it, it, it) }
/** [color] for something small enough to stay coloured at night (a chip, a line, a car in the radar lane). */
fun Palette.accent(color: Color): Color = if (night) lit(color) else color

val Barlow = FontFamily(
    Font(R.font.barlow_condensed_medium, FontWeight.Medium),
    Font(R.font.barlow_condensed_semibold, FontWeight.SemiBold),
    Font(R.font.barlow_condensed_bold, FontWeight.Bold),
)

/** One design pixel of the 480-wide layout, in dp. Every size in the UI is a multiple of this. */
val LocalU = compositionLocalOf { 0.5.dp }
val LocalPalette = compositionLocalOf { Day }

/**
 * A fill that covers a large area (a gradient band, a workout's profile). At night it is drawn at well under half
 * strength, which still tells the colours apart on black.
 */
fun Color.dimAtNight(palette: Palette): Color = if (palette.night) copy(alpha = alpha * 0.42f) else this

/** A workout's three answers to "am I on target", and its waiting state. Blue, green and orange: none of them the red of an alarm. */
val WorkoutUnder = ZoneColors[1]
val WorkoutIn = ZoneColors[2]
val WorkoutOver = ZoneColors[4]
val WorkoutWait = ZoneColors[0]
