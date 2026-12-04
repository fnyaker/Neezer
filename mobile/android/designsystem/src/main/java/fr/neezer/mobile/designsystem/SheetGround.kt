package fr.neezer.mobile.designsystem

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.IntOffset
import kotlin.math.roundToInt

/**
 * What a sheet's glass lets through, when Compose cannot sample behind a node.
 *
 * The web's sheets are tier 3 (`app.css` 800-830): `--glass-bg-2` (78 %) with
 * `backdrop-filter: blur(22px) saturate(145%)`, over the 60 % veil their own
 * scrim paints. Behind that veil is the page, whose ground is ONE blurred
 * sleeve (`GlobalBackdrop.svelte`); a 22 px blur of the page leaves that ground
 * and soft colour, no readable text. Compose has no `backdrop-filter`, so the
 * native sheet painted the flat theme ground under a 93 % fill (#46, to stop
 * the rows under the veil showing as ghost text) — an opaque slab where the web
 * shows the sleeve through the frost (reported 2026-12-04: « plus transparent,
 * peut-être un peu plus clair »).
 *
 * The shell provides its blurred ground here ([LocalNzSheetGround]); a sheet
 * paints it under its glass, ALIGNED TO THE WINDOW ([NzSheetGround]) so it is
 * the same pixels the page shows around the sheet — the sheet slides over a
 * fixed ground, as a `backdrop-filter` does — and then the veil, then its 78 %
 * fill. No page text is drawn there, so no ghost; no `RenderEffect`, so no
 * first-frame cost. Outside the shell (a test, a preview), `null`: the sheet
 * keeps its opaque ground.
 */
val LocalNzSheetGround = staticCompositionLocalOf<NzSheetGroundSpec?> { null }

/**
 * One ground a sheet can sit on.
 *
 * @param onPhoto `true` for the full-screen player's panes: the web's
 *   `.sheet.on-photo` — they sit on the SLEEVE itself, not on the page's scrim,
 *   so they take the thick step (93 %, `--glass-bg-strong`) and no veil. The
 *   page's sheets take tier 3's 78 % over the 60 % veil.
 * @param paint the ground, drawn as if it covered the whole window.
 */
class NzSheetGroundSpec(val onPhoto: Boolean, val paint: @Composable () -> Unit)

/**
 * Paints [LocalNzSheetGround] inside the caller's box, positioned as if it
 * covered the whole window, then [veil] over it (none on a photo). Returns the
 * ground it painted, or `null` (painting nothing) when none is provided or eco
 * mode is on — eco's surfaces are opaque on the web too — so the caller keeps
 * its opaque fallback.
 */
@Composable
fun BoxScope.NzSheetGround(veil: androidx.compose.ui.graphics.Color): NzSheetGroundSpec? {
    val spec = LocalNzSheetGround.current ?: return null
    if (Sillon.motion.eco) return null
    val view = LocalView.current.rootView
    val density = LocalDensity.current
    var origin by remember { mutableStateOf(Offset.Zero) }
    Box(
        Modifier
            .matchParentSize()
            .clipToBounds()
            .onPlaced { origin = it.positionInWindow() },
    ) {
        with(density) {
            Box(
                Modifier
                    .wrapContentSize(Alignment.TopStart, unbounded = true)
                    .requiredSize(view.width.toDp(), view.height.toDp())
                    .offset { IntOffset(-origin.x.roundToInt(), -origin.y.roundToInt()) },
            ) { spec.paint() }
        }
        if (!spec.onPhoto) Box(Modifier.matchParentSize().drawBehind { drawRect(veil) })
    }
    return spec
}
