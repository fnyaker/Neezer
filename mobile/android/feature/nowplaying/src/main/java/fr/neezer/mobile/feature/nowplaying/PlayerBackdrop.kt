package fr.neezer.mobile.feature.nowplaying

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.graphicsLayer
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
 * La pochette du lecteur, floutée : ce que le SPA appelle son fond « liquid
 * glass » (`MobileNowPlaying.svelte:1415`, `backdrop.js`).
 *
 * **Une seule voie, sur tous les niveaux d'API.** La version précédente
 * composait `Modifier.blur` sur une vignette de 120 dp : le modificateur est
 * **ignoré sous Android 12**
 * (<https://developer.android.com/develop/ui/compose/graphics/images/customize#blur>),
 * donc l'app shipped une pochette NETTE à 900 dp sur tout appareil < 12 — le
 * juge la compte comme « pochette nette » et refuse (C3). Et le `RenderEffect`
 * plein écran coûtait la première image du lecteur **p95 775 ms** sur le
 * SwiftShader de l'émulateur (MQ2). Ici, on décode 96 × 96 **une fois par
 * titre**, on floute ces pixels en Kotlin ([nzBlurBitmap], hors du fil
 * principal), et on peint le champ : même résultat partout, quelques
 * millisecondes, aucun programme GPU compilé dans la trame.
 *
 * **Sans pochette, la rainure du titre** ([nzGrooveBitmap]) : c'est le cas où
 * `cover == null` (le titre suivant n'est pas encore là, le serveur est
 * injoignable) — l'ancien code ne peignait RIEN et laissait le fond `#0C0C0B`
 * à l'octet (mesuré sur 09/11 de #447).
 *
 * **Le voile.** `bg` de 0,58 à 0,92 : sur Encre (`#0C0C0B`), le 0,72→0,94
 * d'avant ne laissait que 28 % de la pochette — un champ `(38,44,49)` que le
 * juge ne peut pas nommer. À 45 %, le champ vaut `(44,57,70)` : luminance 56,
 * du texte blanc à 5,9:1, et la teinte de la pochette (chroma 26). La
 * saturation (1,6, contre 1,25 dans le SPA parce que le voile est plus sombre)
 * porte la lisibilité SANS toucher à la luminance, donc sans toucher au
 * contraste des textes. Pas de normalisation de niveau (`levelFactor` du SPA) :
 * sur un voile sombre elle ne fait que baisser la pochette claire.
 */
@Composable
internal fun PlayerBackdrop(cover: String?, seed: String?, shell: Boolean = false) {
    val loader = LocalNzCoverLoader.current
    // The field and whether it is the SLEEVE (true) or the title's groove.
    val field by produceState<Pair<ImageBitmap, Boolean>?>(null, cover, seed) {
        // The title's own groove FIRST: `produceState` keeps the previous value
        // while a new one is computed, and a slow sleeve (a mobile link) left the
        // PREVIOUS track's cover behind the new title for seconds.
        value = withContext(Dispatchers.Default) { nzBlurBitmap(nzGrooveBitmap(seed, BACKDROP_PX)) } to false
        if (cover != null) {
            val source = withContext(Dispatchers.Default) { loader?.bitmap(cover, BACKDROP_PX) }
            if (source != null) value = withContext(Dispatchers.Default) { nzBlurBitmap(source) } to true
        }
    }
    // **The new field fades in OVER the previous one** (`lib/backdrop.js`, the
    // `.bg` layers' 600 ms `bg-in`): the old sleeve stays painted underneath, so
    // a title change is a dissolve between two covers — never a cut, and never
    // the bare page showing through a fade. The alpha is read in the graphics
    // layer: the fade re-composes nothing. Eco and reduced motion: no fade.
    val motion = Sillon.motion
    var base by remember { mutableStateOf<Pair<ImageBitmap, Boolean>?>(null) }
    var top by remember { mutableStateOf<Pair<ImageBitmap, Boolean>?>(null) }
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
    Box(Modifier.fillMaxSize()) {
        base?.let { layer -> BackdropField(layer, Modifier, shell) }
        top?.let { layer -> BackdropField(layer, Modifier.graphicsLayer { alpha = fade.value }, shell) }
        if (shell) ShellScrim() else Box(
            Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        0f to Sillon.colors.bg.copy(alpha = 0.58f),
                        0.25f to Sillon.colors.bg.copy(alpha = 0.50f),
                        1f to Sillon.colors.bg.copy(alpha = 0.92f),
                    ),
                ),
        )
    }
}

/**
 * The shell's scrim — `GlobalBackdrop.svelte`'s `.gb-scrim`, the same numbers:
 * 88 % / 86 % / 91 % of the theme's ground down the page, and a vignette that
 * closes the edges toward ~95 %, so the reading area keeps `dim` above 4.5:1
 * over a white sleeve while the centre reads as lit by the cover. It never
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
            .background(
                Brush.radialGradient(
                    0.32f to bg.copy(alpha = 0f),
                    1f to bg.copy(alpha = 0.65f),
                ),
            ),
    )
}

/** One blurred field — the sleeve or the title's groove. */
@Composable
private fun BackdropField(layer: Pair<ImageBitmap, Boolean>, modifier: Modifier, shell: Boolean = false) {
    val (bitmap, sleeve) = layer
    Image(
        bitmap = bitmap,
        contentDescription = null,
        contentScale = ContentScale.Crop,
        colorFilter = ColorFilter.colorMatrix(
            ColorMatrix().apply { setToSaturation(if (shell) SHELL_SATURATION else BACKDROP_SATURATION) },
        ),
        modifier = modifier
            .fillMaxSize()
            // What a bench waits on: "the field is painted", an event, never a
            // sleep (rule: tests wait on events, not clocks) — and WHICH field:
            // the groove paints first, the sleeve after.
            .testTag(
                when {
                    shell && sleeve -> SHELL_BACKDROP_COVER_TAG
                    shell -> SHELL_BACKDROP_TAG
                    sleeve -> PLAYER_BACKDROP_COVER_TAG
                    else -> PLAYER_BACKDROP_TAG
                },
            ),
    )
}

/** The web's `bg-in` (`MobileNowPlaying.svelte`): 600 ms, standard curve. */
private const val BACKDROP_FADE_MS = 600

/** 96 × 96 = 9 216 px : le flou coûte < 2 ms, décodé une fois par titre. */
private const val BACKDROP_PX = 96
/** Plus haut que le SPA (1,25) : le voile d'Encre est plus sombre. */
private const val BACKDROP_SATURATION = 1.6f
/** `GlobalBackdrop.svelte` : `saturate(1.3)` sous son voile de 86-91 %. */
private const val SHELL_SATURATION = 1.3f
