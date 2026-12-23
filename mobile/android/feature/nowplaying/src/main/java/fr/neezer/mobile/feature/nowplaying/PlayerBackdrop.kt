package fr.neezer.mobile.feature.nowplaying

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import kotlin.math.roundToInt
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.async
import androidx.compose.runtime.Stable
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.clipToBounds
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
import fr.neezer.mobile.designsystem.NzCoverLoader
import kotlinx.coroutines.CoroutineDispatcher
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
 * `blur(60px) saturate(1.25 × boost) brightness(level)`, `scale(1.3)`, under
 * `linear-gradient(bg 68 % → bg 92 %)`; a new sleeve fades in OVER the previous
 * one in 600 ms (`bg-in`, `cubic-bezier(.4,0,.2,1)`), at most two layers.
 * `level` is `sampleOfImage`'s factor ([NzCoverColor.sample]): the 24 px
 * average's luma, pulled into the 64…120 band (×1.5 at most, ×0.65 at least).
 * A sleeve already at hand (≤ 300 ms) dissolves straight over the previous
 * one; a slower one brings the title's groove first (C3: never the bare ground
 * behind a title). The field is clipped to its box, like the web's
 * `.m { overflow: hidden }`: the 1.3× overscan never paints past the sheet.
 *
 * **The app's ground** (`shell = true`) — `GlobalBackdrop.svelte`:
 * `blur(44px) saturate(1.3) brightness(level)`, `scale(1.14)`; over it the
 * sleeve's DOMINANT colour at 32 % in an ellipse 90 % × 70 % from the top
 * centre (`.gb-art::after`); `level` from `coverpalette.analyse`'s average
 * ([NzCoverColor.palette], 64 px). Under a scrim that never moves: an ellipse
 * 125 % × 100 % at (50 %, 40 %), clear to 32 % then `bg` 65 %, over
 * 88 / 86 / 91 % down the page. A track change is the player's dissolve (the
 * new sleeve and its tint rise over the old ones in 600 ms, a change mid-fade
 * waits for it) rather than the web shell's out/in dip, so the ground never
 * passes through the flat page (reported 2026-12-04: « une transition fluide
 * entre l'avant et l'après, pas un rechargement même fluide »). The first
 * ground fades in over 600 ms. A title without art fades to the theme's flat
 * ground; a sleeve that fails keeps the previous ground.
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
    /** The saturation a dull sleeve lacks (`lib/vibrance.js`), 1 for a strong one. */
    val boost: Float = 1f,
    val tint: Color? = null,
)

/**
 * The two fields a ground holds at most: the one on screen and the one
 * dissolving in OVER it (`lib/backdrop.js`: « ONE layer at rest and at most TWO
 * while a cover crossfades in »). The alpha is read in the graphics layer, so a
 * fade re-composes nothing.
 */
@Stable
internal class GroundFade {
    var base by mutableStateOf<BackdropLayer?>(null)
    var top by mutableStateOf<BackdropLayer?>(null)
    val fade = Animatable(1f)

    /** The field the ground is heading to: the incoming one, else the one at rest. */
    val newest: BackdropLayer? get() = top ?: base

    /**
     * Before → after in ONE dissolve, never out-then-in: the old field stays
     * painted underneath while the new one rises over it, so the eye follows the
     * colour from one sleeve to the next and nothing reads as a reload (reported
     * 2026-12-04: « une transition fluide entre l'avant et l'après, pas un
     * rechargement même fluide »).
     *
     * A field that lands while a dissolve runs WAITS for it (`backdrop.js`'s
     * `pending`, newest wins): the one rising finishes from where it is, then
     * the next rises over it. Promoting a half-faded layer to full at once was a
     * visible jump; dropping it was the dark page showing through.
     */
    suspend fun dissolveTo(next: BackdropLayer, moves: Boolean, ms: Int) {
        if (next === newest) return
        if (base == null || !moves) {
            base = next
            top = null
            fade.snapTo(1f)
            return
        }
        top?.let { rising ->
            val left = ((1f - fade.value) * ms).roundToInt()
            if (left > 0) fade.animateTo(1f, tween(left, easing = LinearOutSlowInEasing))
            base = rising
            top = null
        }
        top = next
        fade.snapTo(0f)
        fade.animateTo(1f, tween(ms, easing = FastOutSlowInEasing))
        base = next
        top = null
    }

    fun clear() {
        base = null
        top = null
    }
}

/**
 * The fields the player's ground shows for one title, in order.
 *
 * The sleeve the strip and the mini bar already hold decodes in a few frames:
 * it is the ONLY field, so it dissolves straight in over the previous cover,
 * with no groove between the two (old sleeve → groove → new sleeve read as two
 * steps, a reload). Only a sleeve still on the way after [GROOVE_GRACE_MS]
 * brings the title's own groove in first: a slow mobile link must not leave
 * the PREVIOUS title's cover behind the new one for seconds (C3). No cover, or
 * one that cannot be read: the groove.
 */
internal suspend fun playerFields(
    cover: String?,
    seed: String?,
    loader: NzCoverLoader?,
    work: CoroutineDispatcher = Dispatchers.Default,
    emit: (BackdropLayer) -> Unit,
) = coroutineScope {
    val groove = suspend {
        withContext(work) {
            BackdropLayer(nzBlurBitmap(nzGrooveBitmap(seed, BACKDROP_PX), radius = PLAYER_BLUR_RADIUS), sleeve = false)
        }
    }
    if (cover == null || loader == null) {
        emit(groove())
        return@coroutineScope
    }
    val sleeve = async(work) {
        val source = loader.bitmap(cover, BACKDROP_PX) ?: return@async null
        val level = NzCoverColor.sample(NzCoverColor.pixels(source, NzCoverColor.SAMPLE_PX))
        BackdropLayer(nzBlurBitmap(source, radius = PLAYER_BLUR_RADIUS), sleeve = true, bright = level.factor, boost = level.boost)
    }
    val quick = withTimeoutOrNull(GROOVE_GRACE_MS) { sleeve.await() ?: NO_SLEEVE }
    if (quick != null && quick !== NO_SLEEVE) {
        emit(quick)
        return@coroutineScope
    }
    emit(groove())
    sleeve.await()?.let(emit)
}

@Composable
private fun PlayerGround(cover: String?, seed: String?) {
    val loader = LocalNzCoverLoader.current
    val field by produceState<BackdropLayer?>(null, cover, seed) {
        playerFields(cover, seed, loader) { value = it }
    }
    // The new field dissolves in OVER the previous one (`lib/backdrop.js`, the
    // `.bg` layers' 600 ms `bg-in`). Eco and reduced motion: no fade.
    val motion = Sillon.motion
    val ground = remember { GroundFade() }
    LaunchedEffect(field) {
        val next = field ?: return@LaunchedEffect
        ground.dissolveTo(next, motion.moves, BACKDROP_FADE_MS)
    }
    DisposableEffect(Unit) { onDispose { PlayerGroundState.ground = null } }
    SideEffect { PlayerGroundState.ground = ground }
    PlayerGroundLayers(ground, tagged = true)
}

/** What the player's ground paints, for a pane's glass to show ([PlayerGroundUnderlay]). */
private object PlayerGroundState {
    var ground by mutableStateOf<GroundFade?>(null)
}

@Composable
private fun PlayerGroundLayers(ground: GroundFade, tagged: Boolean) {
    val bg = Sillon.colors.bg
    val base = ground.base
    val top = ground.top
    // `clipToBounds`: the field is scaled 1.3× past its box (`scale(1.3)`, to push
    // the blur's soft edge out), and the web's `.m { overflow: hidden }`
    // keeps that overscan inside. Without the clip it drew 15 % of bright,
    // un-scrimmed sleeve ABOVE the player while it slid up over the home
    // (reported 2026-12-04 with a capture: « pas normal ce bloc coloré qui dépasse »).
    Box(Modifier.fillMaxSize().clipToBounds()) {
        // One tag at a time: the newest field is the one a bench waits on.
        base?.let { layer -> BackdropField(layer, Modifier, shell = false, tagged = tagged && top == null) }
        top?.let { layer ->
            BackdropField(layer, Modifier.graphicsLayer { alpha = ground.fade.value }, shell = false, tagged = tagged)
        }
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
    val ground = PlayerGroundState.ground
    if (ground == null || ground.newest == null) {
        ShellGroundUnderlay()
        return
    }
    PlayerGroundLayers(ground, tagged = false)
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
                boost = palette?.boost ?: 1f,
                tint = palette?.dominant?.let { Color(NzCoverColor.argb(NzCoverColor.vivify(it))) },
            )
        }
        if (layer != null) value = layer
    }
    // Between two sleeves, the SAME dissolve as the player's ground: the new
    // sleeve and its tint rise over the old ones, which stay painted
    // underneath. The web's shell dips (out 220 ms, swap, in 420 ms); here the
    // ground goes from before to after without passing through the flat page.
    // `presence` is the whole art group's alpha: the first sleeve fades in
    // (600 ms, `gb-intro`), a title with no art fades back to the flat ground.
    val motion = Sillon.motion
    val ground = remember { GroundFade() }
    val presence = remember { Animatable(0f) }
    LaunchedEffect(field) {
        val next = field
        if (next == null) {
            if (ground.newest == null) return@LaunchedEffect
            if (motion.moves) presence.animateTo(0f, tween(BACKDROP_FADE_MS, easing = FastOutSlowInEasing)) else presence.snapTo(0f)
            ground.clear()
            ground.fade.snapTo(1f)
            return@LaunchedEffect
        }
        if (ground.newest == null || presence.value == 0f) {
            ground.clear()
            ground.dissolveTo(next, moves = false, ms = 0)
            if (motion.moves) presence.animateTo(1f, tween(SHELL_INTRO_MS, easing = FastOutSlowInEasing)) else presence.snapTo(1f)
            return@LaunchedEffect
        }
        coroutineScope {
            // A sleeve that lands while the ground was fading away comes back
            // from where it is, in the same motion as the dissolve.
            if (presence.value < 1f) {
                launch { presence.animateTo(1f, tween(BACKDROP_FADE_MS, easing = FastOutSlowInEasing)) }
            }
            ground.dissolveTo(next, motion.moves, BACKDROP_FADE_MS)
        }
    }
    DisposableEffect(Unit) { onDispose { ShellGroundState.ground = null } }
    SideEffect {
        ShellGroundState.ground = ground
        ShellGroundState.presence = { presence.value }
    }
    ShellGroundLayers(ground, { presence.value }, tagged = true)
}

/** What the app's ground paints, for a sheet's glass to show ([ShellGroundUnderlay]). */
private object ShellGroundState {
    var ground by mutableStateOf<GroundFade?>(null)
    var presence: () -> Float = { 1f }
}

@Composable
private fun ShellGroundLayers(ground: GroundFade?, presence: () -> Float, tagged: Boolean) {
    val base = ground?.base
    val top = ground?.top
    // Same overscan (×1.14) as the player's field: kept inside its box.
    Box(Modifier.fillMaxSize().clipToBounds()) {
        if (base != null || top != null) {
            Box(Modifier.fillMaxSize().graphicsLayer { alpha = presence() }) {
                base?.let { layer -> ShellField(layer, Modifier, tagged = tagged && top == null) }
                top?.let { layer -> ShellField(layer, Modifier.graphicsLayer { alpha = ground.fade.value }, tagged = tagged) }
            }
        }
        ShellScrim()
    }
}

/** One sleeve of the app's ground with its own tint: the tint dissolves with it. */
@Composable
private fun ShellField(layer: BackdropLayer, modifier: Modifier, tagged: Boolean) {
    Box(modifier.fillMaxSize()) {
        BackdropField(layer, Modifier, shell = true, tagged = tagged)
        layer.tint?.let { tint -> TintWash(tint) }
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
    ShellGroundLayers(ShellGroundState.ground, ShellGroundState.presence, tagged = false)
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
        colorFilter = ColorFilter.colorMatrix(levelMatrix(saturation * layer.boost, layer.bright)),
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

/** `GlobalBackdrop.svelte`'s `gb-intro`: the FIRST sleeve fading in from the flat ground. */
private const val SHELL_INTRO_MS = 600

/**
 * How long the player keeps the previous sleeve while the new one decodes
 * before the title's groove comes in. A sleeve the strip already holds decodes
 * well under it (no groove at all); a sleeve on a slow link is past it.
 */
private const val GROOVE_GRACE_MS = 300L

/** The answer "the sleeve could not be read", told apart from "not yet". */
private val NO_SLEEVE = BackdropLayer(ImageBitmap(1, 1), sleeve = false)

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
