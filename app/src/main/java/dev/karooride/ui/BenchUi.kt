package dev.karooride.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import dev.karooride.BenchPage
import dev.karooride.BenchView

/**
 * The screen while the power bench runs ([dev.karooride.PowerBench]): which step, when it will all be done, and how to
 * stop it, so that nobody takes it for a hang. Nothing on it changes within a step: a countdown would add a redraw a
 * second to every measurement. On the plain steps that is the whole screen, black; on the steps that measure a page, it
 * is one line under that page.
 */
@Composable
fun BenchFrame(view: BenchView, onTap: () -> Unit = {}, page: @Composable () -> Unit = {}) =
    BoxWithConstraints(Modifier.fillMaxSize().background(Night.bg).pointerInput(Unit) { detectTapGestures { onTap() } }) {
        CompositionLocalProvider(LocalU provides maxWidth / 480, LocalPalette provides Night) {
            if (view.page == BenchPage.BENCH) Column(Modifier.fillMaxSize().padding(px(28)), verticalArrangement = Arrangement.Center) {
                T("BENCH", 96)
                T("step ${view.n}/${view.of}", 64)
                T(view.name, 44, color = Night.dim)
                T("done ${view.doneAt}", 64)
                T("any button stops it", 34, color = Night.dim)
            } else Column(Modifier.fillMaxSize()) {
                Box(Modifier.weight(1f).fillMaxWidth()) { page() }
                HRule()
                Row(Modifier.fillMaxWidth().height(px(44)).padding(horizontal = px(12)), verticalAlignment = Alignment.CenterVertically) {
                    T("BENCH ${view.n}/${view.of} · ${view.name} · done ${view.doneAt}", 28, ellipsis = true)
                }
            }
        }
    }
