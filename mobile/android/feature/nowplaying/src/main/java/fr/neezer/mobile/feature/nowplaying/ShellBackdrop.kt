package fr.neezer.mobile.feature.nowplaying

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.Sillon

/**
 * The app's ground: the playing title's sleeve, blurred, behind EVERY screen —
 * `GlobalBackdrop.svelte`, so the shell reads as one room lit by what plays and
 * the glass surfaces (cards at 64 %, popovers at 78 %, sticky bars at 93 %) have
 * something to let through. The native app painted every page on the flat
 * theme ground, so its glass read as grey slabs (reported 2026-12-03: « il
 * manque le fond de l'app adaptatif selon pochette floue et liquid glass comme
 * le web »).
 *
 * The same field as the full-screen player ([PlayerBackdrop]): a 96 px decode
 * per title, blurred off the main thread, a 600 ms dissolve between two
 * sleeves, the title's groove while the sleeve is on its way. ZERO new
 * requests: the cover loader already holds the art the rows and the mini player
 * show. Under the web's own scrim (88 / 86 / 91 %, a vignette), and NOTHING in
 * eco mode (`GlobalBackdrop.svelte`: « ECO MEANS NOTHING ») — the shell's flat
 * ground is the whole backdrop. Nothing playing: the flat ground too.
 */
@Composable
fun ShellBackdrop() {
    if (Sillon.motion.level == NzMotionLevel.Off) return
    val state by NowPlayingSession.model.state.collectAsState()
    val now = state.current ?: return
    PlayerBackdrop(cover = now.cover, seed = now.id, shell = true)
}
