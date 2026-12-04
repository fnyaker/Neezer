package fr.neezer.mobile.feature.nowplaying

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.scale
import fr.neezer.mobile.designsystem.NzCoverColor
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ColorMatrix
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import fr.neezer.mobile.designsystem.LocalNzCoverLoader
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.designsystem.nzBlurBitmap
import fr.neezer.mobile.designsystem.nzGrooveBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The 96 px field the backdrop blurs, and the tag that says it is painted. */
internal const val PLAYER_BACKDROP_TAG = "player-backdrop"

/** The same field once it is the SLEEVE, not the title's groove. */
internal const val PLAYER_BACKDROP_COVER_TAG = "player-backdrop-cover"

/** The app's own ground ([ShellBackdrop]): the groove, then the sleeve. */
const val SHELL_BACKDROP_TAG = "shell-backdrop"
const val SHELL_BACKDROP_COVER_TAG = "shell-backdrop-cover"

/**
 * La pochette floutée derrière le verre — PORTÉE depuis le code du web, pas
 * calée sur une capture (reported 2026-12-04: « plus transparent, peut-être un
 * peu plus clair… il y a un système qui éclaircit la pochette si elle est trop
 * sombre, l'assombrit si trop claire »). Two grounds, two web sources:
 *
 * **The full-screen player** (`shell = false`) — `MobileNowPlaying.svelte`'s
 * `.bg` + `.scrim` (lines 1411-1446) and `lib/backdrop.js`:
 * `blur(60px) saturate(1.25) brightness(level)`, `scale(1.3)`, under
 * `linear-gradient(bg 68 % → bg 92 %)`; a new sleeve fades in OVER the previous
 * one in 600 ms (`bg-in`, `cubic-bezier(.4,0,.2,1)`), at most two layers.
 * `level` is `sampleOfImage`'s factor ([NzCoverColor.sample]): the 24 px
 * average's luma, pulled into the 64…120 band (×1.5 at most, ×0.65 at least).
 * The title's groove paints while its sleeve is on the way (C3: never the bare
 * ground behind a title).
 *
 * **The app's ground** (`shell = true`) — `GlobalBackdrop.svelte`:
 * `blur(44px) saturate(1.3) brightness(level)`, `scale(1.14)`; over it the
 * sleeve's DOMINANT colour at 32 % in an ellipse 90 % × 70 % from the top
 * centre (`.gb-art::after`); `level` from `coverpalette.analyse`'s average
 * ([NzCoverColor.palette], 64 px). Under a scrim that never moves: an ellipse
 * 125 % × 100 % at (50 %, 40 %), clear to 32 % then `bg` 65 %, over
 * 88 / 86 / 91 % down the page. A track change fades the art OUT (220 ms),
 * swaps it at the invisible point and fades it back IN (420 ms), newest wins;
 * the first ground fades in over 600 ms. A title without art fades to the
 * theme's flat ground; a sleeve that fails keeps the previous ground.
 *
 * **Une seule voie, sur tous les niveaux d'API.** `Modifier.blur` is ignored
 * under Android 12 and a full-screen `RenderEffect` cost the player's first
 * frame p95 775 ms on the emulator (MQ2): the cover is decoded at 96 px ONCE per
 * title and blurred in Kotlin ([nzBlurBitmap]) off the main thread. The box
 * radii give the web's blur on a phone: σ = √(3·((2r+1)²−1)/12) px, × ≈ 9.5 dp
 * per px once the 96 px field covers a 915 dp-high window — r = 6 → 62 dp for
 * the player's 60, r = 4 → 42 dp for the shell's 44.
 */
@Composable
internal fun PlayerBackdrop(cover: String?, seed: String?, shell: Boolean = false) {
    if (shell) ShellGround(cover) else PlayerGround(cover, seed)
}

/** One painted field: the blurred pixels, which art they are, the level, the tint. */
internal class BackdropLayer(
    val bitmap: ImageBitmap,
    val sleeve: Boolean,
    val bright: Float = 1f,
    val tint: Color? = null,
)

@Composable
private fun PlayerGround(cover: String?, seed: String?) {
    val loader = LocalNzCoverLoader.current
    val field by produceState<BackdropLayer?>(null, cover, seed) {
        // The title's own groove FIRST: `produceState` keeps the previous value
        // while a new one is computed, and a slow sleeve (a mobile link) left the
        // PREVIOUS track's cover behind the new title for seconds.
        value = withContext(Dispatchers.Default) {
            BackdropLayer(nzBlurBitmap(nzGrooveBitmap(seed, BACKDROP_PX), radius = PLAYER_BLUR_RADIUS), sleeve = false)
        }
        if (cover != null) {
            val layer = withContext(Dispatchers.Default) {
                val source = loader?.bitmap(cover, BACKDROP_PX) ?: return@withContext null
                val level = NzCoverColor.sample(NzCoverColor.pixels(source, NzCoverColor.SAMPLE_PX)).factor
                BackdropLayer(nzBlurBitmap(source, radius = PLAYER_BLUR_RADIUS), sleeve = true, bright = level)
            }
            if (layer != null) value = layer
        }
    }
    // **The new field fades in OVER the previous one** (`lib/backdrop.js`, the
    // `.bg` layers' 600 ms `bg-in`): the old sleeve stays painted underneath, so
    // a title change is a dissolve between two covers — never a cut, and never
    // the bare page showing through a fade. The alpha is read in the graphics
    // layer: the fade re-composes nothing. Eco and reduced motion: no fade.
    val motion = Sillon.motion
    var base by remember { mutableStateOf<BackdropLayer?>(null) }
    var top by remember { mutableStateOf<BackdropLayer?>(null) }
    val fade = remember { Animatable(1f) }
    LaunchedEffect(field) {
        val next = field ?: return@LaunchedEffect
        if (base == null || !motion.moves) {
            base = next
            top = null
            fade.snapTo(1f)
            return@LaunchedEffect
        }
        // A field that lands while a fade runs: what was fading in is the base.
        top?.let { base = it }
        top = next
        fade.snapTo(0f)
        try {
            fade.animateTo(1f, tween(BACKDROP_FADE_MS, easing = FastOutSlowInEasing))
        } finally {
            if (top === next) {
                base = next
                top = null
            }
        }
    }
    DisposableEffect(Unit) {
        onDispose {
            PlayerGroundState.base = null
            PlayerGroundState.top = null
        }
    }
    SideEffect {
        PlayerGroundState.base = base
        PlayerGroundState.top = top
        PlayerGroundState.fade = { fade.value }
    }
    PlayerGroundLayers(base, top, { fade.value }, tagged = true)
}

/** What the player's ground paints, for a pane's glass to show ([PlayerGroundUnderlay]). */
private object PlayerGroundState {
    var base by mutableStateOf<BackdropLayer?>(null)
    var top by mutableStateOf<BackdropLayer?>(null)
    var fade: () -> Float = { 1f }
}

@Composable
private fun PlayerGroundLayers(base: BackdropLayer?, top: BackdropLayer?, fade: () -> Float, tagged: Boolean) {
    val bg = Sillon.colors.bg
    Box(Modifier.fillMaxSize()) {
        base?.let { layer -> BackdropField(layer, Modifier, shell = false, tagged = tagged) }
        top?.let { layer -> BackdropField(layer, Modifier.graphicsLayer { alpha = fade() }, shell = false, tagged = tagged) }
        Box(
            Modifier
                .fillMaxSize()
                .background(Brush.verticalGradient(0f to bg.copy(alpha = 0.68f), 1f to bg.copy(alpha = 0.92f))),
        )
    }
}

/**
 * The full-screen player's ground again, for its panes (`LocalNzSheetGround`,
 * `onPhoto`): the SAME layers and fade the player paints, no decode, no fade of
 * its own — the web's `.sheet.on-photo` frosts the very sleeve behind it.
 */
@Composable
fun PlayerGroundUnderlay() {
    // A pane opened while the full-screen player is not painted (from the
    // mini bar): the app's ground is what is behind it.
    if (PlayerGroundState.base == null && PlayerGroundState.top == null) {
        ShellGroundUnderlay()
        return
    }
    PlayerGroundLayers(PlayerGroundState.base, PlayerGroundState.top, PlayerGroundState.fade, tagged = false)
}

@Composable
private fun ShellGround(cover: String?) {
    val loader = LocalNzCoverLoader.current
    // `null` = no art: the theme's flat ground. A sleeve that cannot be read
    // keeps whatever was painted (`GlobalBackdrop.svelte`: « a flaky CDN must
    // not blank the page »), so the producer simply does not assign.
    val field by produceState<BackdropLayer?>(null, cover) {
        if (cover == null) {
            value = null
            return@produceState
        }
        val layer = withContext(Dispatchers.Default) {
            val source = loader?.bitmap(cover, BACKDROP_PX) ?: return@withContext null
            val palette = NzCoverColor.palette(NzCoverColor.pixels(source, NzCoverColor.PALETTE_PX))
            BackdropLayer(
                bitmap = nzBlurBitmap(source, radius = SHELL_BLUR_RADIUS),
                sleeve = true,
                bright = NzCoverColor.levelFactor(palette?.average),
                tint = palette?.dominant?.let { Color(NzCoverColor.argb(it)) },
            )
        }
        if (layer != null) value = layer
    }
    val motion = Sillon.motion
    var shown by remember { mutableStateOf<BackdropLayer?>(null) }
    val alpha = remember { Animatable(0f) }
    LaunchedEffect(field) {
        val next = field
        if (next === shown) return@LaunchedEffect
        if (!motion.moves) {
            shown = next
            alpha.snapTo(1f)
            return@LaunchedEffect
        }
        if (shown != null && alpha.value > 0f) {
            // Out from wherever it is (a skip during the fade-in starts a fresh
            // fade-out), then the swap at the invisible point. A newer field
            // cancels this effect: the newest wins, as the web's timer does.
            alpha.animateTo(0f, tween(SHELL_OUT_MS, easing = FastOutSlowInEasing))
        }
        val first = shown == null
        shown = next
        if (next == null) return@LaunchedEffect
        alpha.animateTo(1f, tween(if (first) SHELL_INTRO_MS else SHELL_IN_MS, easing = FastOutSlowInEasing))
    }
    DisposableEffect(Unit) { onDispose { ShellGroundState.shown = null } }
    SideEffect {
        ShellGroundState.shown = shown
        ShellGroundState.alpha = { alpha.value }
    }
    ShellGroundLayers(shown, { alpha.value }, tagged = true)
}

/** What the app's ground paints, for a sheet's glass to show ([ShellGroundUnderlay]). */
private object ShellGroundState {
    var shown by mutableStateOf<BackdropLayer?>(null)
    var alpha: () -> Float = { 1f }
}

@Composable
private fun ShellGroundLayers(shown: BackdropLayer?, alpha: () -> Float, tagged: Boolean) {
    Box(Modifier.fillMaxSize()) {
        shown?.let { layer ->
            Box(Modifier.fillMaxSize().graphicsLayer { this.alpha = alpha() }) {
                BackdropField(layer, Modifier, shell = true, tagged = tagged)
                layer.tint?.let { tint -> TintWash(tint) }
            }
        }
        ShellScrim()
    }
}

/**
 * The app's ground again, for a sheet's glass (`LocalNzSheetGround`): the
 * SAME layer, level, tint and fade the shell paints, read from the shell —
 * no second decode, no fade of its own. What a 22 px `backdrop-filter` over
 * the page leaves on the web: the blurred sleeve under the scrim.
 */
@Composable
fun ShellGroundUnderlay() {
    if (Sillon.motion.eco) return
    ShellGroundLayers(ShellGroundState.shown, ShellGroundState.alpha, tagged = false)
}

/**
 * `.gb-art::after`: `radial-gradient(90% 70% at 50% 0%, tint@32%, transparent)`.
 * Compose's radial gradient is a circle, so the circle is drawn with the
 * horizontal radius and squashed vertically to the ellipse's — the CSS shape,
 * not an approximation of it.
 */
@Composable
private fun TintWash(tint: Color) {
    Box(
        Modifier.fillMaxSize().drawWithCache {
            val rx = size.width * 0.90f
            val ry = size.height * 0.70f
            val centre = Offset(size.width / 2f, 0f)
            val brush = Brush.radialGradient(
                0f to tint.copy(alpha = 0.32f),
                1f to tint.copy(alpha = 0f),
                center = centre,
                radius = rx.coerceAtLeast(1f),
            )
            onDrawBehind {
                scale(scaleX = 1f, scaleY = ry / rx.coerceAtLeast(1f), pivot = centre) {
                    drawRect(brush, topLeft = Offset(0f, 0f), size = Size(size.width, size.height * rx / ry.coerceAtLeast(1f)))
                }
            }
        },
    )
}

/**
 * The shell's scrim — `GlobalBackdrop.svelte`'s `.gb-scrim`, the same numbers:
 * 88 % / 86 % / 91 % of the theme's ground down the page, and over it an
 * ELLIPSE 125 % × 100 % centred at (50 %, 40 %), clear to 32 % of its radius,
 * then 65 % of the ground at its edge — the vignette that makes the centre read
 * as lit by the cover. (The old circle of radius `min(w, h) / 2` reached 65 %
 * a third of the way down a phone and darkened the whole page.) It never
 * changes with the track: the ground cannot flash between two sleeves.
 */
@Composable
private fun ShellScrim() {
    val bg = Sillon.colors.bg
    Box(
        Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    0f to bg.copy(alpha = 0.88f),
                    0.55f to bg.copy(alpha = 0.86f),
                    1f to bg.copy(alpha = 0.91f),
                ),
            )
            .drawWithCache {
                val rx = size.width * 1.25f
                val ry = size.height * 1.00f
                val centre = Offset(size.width * 0.5f, size.height * 0.40f)
                val brush = Brush.radialGradient(
                    0.32f to bg.copy(alpha = 0f),
                    1f to bg.copy(alpha = 0.65f),
                    center = centre,
                    radius = rx.coerceAtLeast(1f),
                )
                val squash = ry / rx.coerceAtLeast(1f)
                onDrawBehind {
                    // Past the ellipse the CSS gradient holds its last stop:
                    // `Clamp` tiling does the same. The rect is stretched by the
                    // inverse of the squash so it still covers the box.
                    scale(scaleX = 1f, scaleY = squash, pivot = centre) {
                        drawRect(
                            brush,
                            topLeft = Offset(0f, centre.y - centre.y / squash),
                            size = Size(size.width, size.height / squash),
                        )
                    }
                }
            },
    )
}

/** One blurred field — the sleeve or the title's groove — at its level and overscan. */
@Composable
private fun BackdropField(layer: BackdropLayer, modifier: Modifier, shell: Boolean, tagged: Boolean = true) {
    val saturation = if (shell) SHELL_SATURATION else BACKDROP_SATURATION
    val overscan = if (shell) SHELL_SCALE else BACKDROP_SCALE
    Image(
        bitmap = layer.bitmap,
        contentDescription = null,
        contentScale = ContentScale.Crop,
        colorFilter = ColorFilter.colorMatrix(levelMatrix(saturation, layer.bright)),
        modifier = modifier
            .fillMaxSize()
            // `transform: scale(…)`: pushes the blur's soft edge past the window.
            .graphicsLayer {
                scaleX = overscan
                scaleY = overscan
            }
            // What a bench waits on: "the field is painted", an event, never a
            // sleep (rule: tests wait on events, not clocks) — and WHICH field:
            // the groove paints first, the sleeve after.
            .then(
                if (!tagged) {
                    Modifier
                } else {
                    Modifier.testTag(
                        when {
                            shell && layer.sleeve -> SHELL_BACKDROP_COVER_TAG
                            shell -> SHELL_BACKDROP_TAG
                            layer.sleeve -> PLAYER_BACKDROP_COVER_TAG
                            else -> PLAYER_BACKDROP_TAG
                        },
                    )
                },
            ),
    )
}

/**
 * CSS `saturate(s) brightness(b)` as one matrix: `saturate` is the W3C filter
 * matrix (the same 0.213 / 0.715 / 0.072 weights `setToSaturation` uses), and
 * `brightness` multiplies the three channels — the two commute, so the order
 * of the CSS chain is kept for free.
 */
internal fun levelMatrix(saturation: Float, bright: Float): ColorMatrix {
    val matrix = ColorMatrix().apply { setToSaturation(saturation) }
    if (bright != 1f) {
        matrix *= ColorMatrix(
            floatArrayOf(
                bright, 0f, 0f, 0f, 0f,
                0f, bright, 0f, 0f, 0f,
                0f, 0f, bright, 0f, 0f,
                0f, 0f, 0f, 1f, 0f,
            ),
        )
    }
    return matrix
}

/** The web's `bg-in` (`MobileNowPlaying.svelte`): 600 ms, standard curve. */
private const val BACKDROP_FADE_MS = 600

/** `GlobalBackdrop.svelte`'s `OUT_MS`, `IN_MS` and `gb-intro`. */
private const val SHELL_OUT_MS = 220
private const val SHELL_IN_MS = 420
private const val SHELL_INTRO_MS = 600

/** 96 × 96 = 9 216 px : le flou coûte < 2 ms, décodé une fois par titre. */
private const val BACKDROP_PX = 96

/** `MobileNowPlaying.svelte`: `saturate(1.25)`, `scale(1.3)`, blur 60 px. */
private const val BACKDROP_SATURATION = 1.25f
private const val BACKDROP_SCALE = 1.3f
private const val PLAYER_BLUR_RADIUS = 6

/** `GlobalBackdrop.svelte`: `saturate(1.3)`, `scale(1.14)`, blur 44 px. */
private const val SHELL_SATURATION = 1.3f
private const val SHELL_SCALE = 1.14f
private const val SHELL_BLUR_RADIUS = 4
