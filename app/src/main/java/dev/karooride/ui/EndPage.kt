package dev.karooride.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import dev.karooride.RideState
import dev.karooride.RideSummary
import dev.karooride.SyncPhase
import dev.karooride.SyncUp
import dev.karooride.SyncView
import dev.karooride.Zones

/**
 * The screen after END RIDE: the ride in its totals, read standing. Distance and moving time on top, then power (NP,
 * average), energy (kcal, TSS), climbing (up, down), and heart rate and speed, two to a row. At the foot, how far the
 * ride's log is on its way to the server. Any button or a tap takes it away; so does the start of the next ride.
 * Without a power meter its rows show a dash, not a zero.
 */
@Composable
fun EndPage(state: RideState, palette: Palette, summary: RideSummary, sync: SyncView, clock: String) = RideScreen(state, palette) {
    val dash = "–"
    // The two headline numbers, in the ink of the page, larger than the rest.
    Column(Modifier.fillMaxWidth().background(palette.soft).padding(start = px(14), end = px(10), top = px(10), bottom = px(10))) {
        Label("Ride ended · $clock", size = 22)
        Row(Modifier.fillMaxWidth().padding(top = px(8)), verticalAlignment = Alignment.Bottom) {
            Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(px(6))) {
                T(kmText(summary.distanceM / 1000), 96, Modifier.alignByBaseline())
                T("km", 28, Modifier.alignByBaseline(), FontWeight.SemiBold, palette.dim)
            }
            T(hms(summary.movingS), 96)
        }
    }
    HRule()
    Pair(Modifier.weight(1f), "NP", summary.npW?.toString() ?: dash, "W", "Avg power", summary.avgW?.toString() ?: dash, "W",
        chip = summary.npW?.let { { Chip("IF %.2f".format(summary.intensity ?: 0.0), powerZoneColor(Zones.power(it))) } })
    HRule()
    Pair(Modifier.weight(1f), "Calories", summary.kcal?.toString() ?: dash, "kcal", "TSS", summary.tss?.toString() ?: dash, null)
    HRule()
    Pair(Modifier.weight(1f), "Ascent", "${summary.ascentM}", "m", "Descent", "${summary.descentM}", "m")
    HRule()
    Pair(Modifier.weight(1f), "Avg heart rate", summary.avgHr?.toString() ?: dash, null, "Avg km/h", "%.1f".format(summary.avgKmh), null)
    HRule()
    if (sync.ready) SyncFoot(sync)
}

/** Moving time as "5:12" (hours and minutes) from an hour on, "47:05" below: the seconds of a long ride are noise. */
private fun hms(s: Int) = if (s >= 3600) "%d:%02d".format(s / 3600, s / 60 % 60) else "%d:%02d".format(s / 60, s % 60)

@Composable
private fun Pair(modifier: Modifier, l1: String, v1: String, u1: String?, l2: String, v2: String, u2: String?,
                 chip: (@Composable () -> Unit)? = null) = Row(modifier.fillMaxWidth()) {
    Cell(l1, v1, u1, END_SIZE, Modifier.weight(1f), chip = chip)
    VRule()
    Cell(l2, v2, u2, END_SIZE, Modifier.weight(1f))
}

/** Where the ride's log stands on its way to the server: a dot (green once it is off the Karoo) and two or three words. */
@Composable
private fun SyncFoot(sync: SyncView) {
    val palette = LocalPalette.current
    val (word, done) = when {
        sync.up == SyncUp.CONFIRMED -> "On server" to true
        sync.up == SyncUp.SENT -> "Uploaded" to true
        sync.phase == SyncPhase.FETCHING && sync.sending && sync.toSend > 0 -> "Uploading · ${(sync.sent * 100 / sync.toSend).coerceIn(0, 99)} %" to false
        sync.phase == SyncPhase.CONNECTING || sync.phase == SyncPhase.FETCHING -> "Uploading" to false
        else -> "Waiting for Wi-Fi" to false
    }
    Row(Modifier.fillMaxWidth().height(px(64)).padding(horizontal = px(14)), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(px(12))) {
        Box(Modifier.size(px(18)).background(if (done) RadarClear else palette.dim, CircleShape))
        T(word, 34, color = if (done) palette.ink else palette.dim, weight = FontWeight.SemiBold)
    }
}

/** The totals' size: a step over [READ_MIN]; read standing, but often with the bike still in hand. */
private const val END_SIZE = 72
