package fr.neezer.mobile.bridge

import android.content.Context
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.TweenSpec
import androidx.compose.animation.core.animate
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import coil3.BitmapImage
import coil3.SingletonImageLoader
import coil3.compose.AsyncImage
import coil3.compose.AsyncImagePainter
import coil3.decode.DataSource
import coil3.request.ImageRequest
import coil3.request.allowHardware
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * How a sleeve that ARRIVES fades in over its groove (`Cover.svelte`: `opacity`
 * over `--dur-base` with `--ease-enter`, 200 ms). `:bridge` cannot see the design
 * system's motion tokens (`:designsystem` depends on it, not the reverse), so
 * `CoverImage` provides this from `Sillon.motion` — 0 ms at eco, the token's
 * duration otherwise. The default is no fade at all: a surface outside the
 * design system draws exactly as before.
 */
@Immutable
class NzCoverFade(val durationMs: Int, val easing: Easing = LinearEasing)

val LocalNzCoverFade = staticCompositionLocalOf { NzCoverFade(0) }

/**
 * Whether a sleeve that just loaded should fade in: only a real ARRIVAL does. A
 * bitmap Coil already held in memory (a row scrolled back into view, a
 * recomposition, the same sleeve elsewhere at the same size) is painted at once,
 * the web's rule — « art already on the device is marked loaded before it
 * paints, so this fade only ever covers a real arrival » — or every scroll back
 * would flash the groove.
 */
fun nzCoverFades(dataSource: DataSource, fade: NzCoverFade): Boolean =
    fade.durationMs > 0 && dataSource != DataSource.MEMORY_CACHE && dataSource != DataSource.MEMORY

/**
 * Le chargeur de pochettes, côté Coil (audit, bloqueur 3).
 *
 * Le design system déclare le seam [fr.neezer.mobile.designsystem.NzCoverLoader] et peint la rainure
 * déterministe dessous. Ce fichier est la seule implémentation qui touche Coil : son fetcher
 * [NzCoverFetcher] (qui demande le fichier au noyau, sur la voie « visible d'abord ») et AUCUN cache
 * réseau ni disque de Coil — [NeezerImages] les coupe, le fichier est déjà dans `nz-cache` (300 Mo,
 * LRU).
 *
 * **Pourquoi le pont vers le seam n'est pas ici.** `:designsystem` dépend de `:bridge`
 * (`api(project(":bridge"))` : ses lignes dessinent des `TrackRow` UniFFI), donc `:bridge` ne peut
 * pas implémenter une interface de `:designsystem` sans créer un cycle de modules. Le pont vit à la
 * racine de composition, `MainActivity`, qui voit les deux — et c'est là qu'un
 * `CompositionLocalProvider` appartient.
 *
 * `contentDescription = null` : la pochette est décorative partout où elle est dessinée (le titre
 * est lu par la ligne à côté), et `CoverImage` l'est aussi.
 */
object CoilCovers {
    /** More than one link's tries, so two links never ask with the same number. */
    private const val TRIES = 10

    @Composable
    fun Image(url: String, sizePx: Int) {
        val fade = LocalNzCoverFade.current
        var shown by remember(url, sizePx) { mutableStateOf<NzCoverRequest?>(null) }
        // The link came back: what failed without it starts over.
        val link by NetworkWatcher.returns.collectAsState()
        var attempt by remember(url, sizePx, link) { mutableIntStateOf(0) }
        var failure by remember(url, sizePx, link) { mutableStateOf<Throwable?>(null) }
        val model = shown
            ?: NzCoverRequest(url = url, sizePx = sizePx, attempt = link * TRIES + attempt)
        LaunchedEffect(failure) {
            val wait = failure?.let { nzCoverRetryMs(it, attempt) } ?: return@LaunchedEffect
            delay(wait)
            failure = null
            attempt++
        }
        val scope = rememberCoroutineScope()
        // Read in the draw layer only: a running fade never recomposes the row.
        var alpha by remember(model) { mutableFloatStateOf(1f) }
        val running = remember(model) { arrayOfNulls<Job>(1) }
        AsyncImage(
            model = model,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            // Coil calls this synchronously when the state changes, before the
            // frame that would paint the new bitmap: the arrival's first frame is
            // already at 0, and a memory-cache hit is at 1 in its first frame.
            onState = { state ->
                if (state is AsyncImagePainter.State.Error) failure = state.result.throwable
                if (state is AsyncImagePainter.State.Success) {
                    shown = model
                    running[0]?.cancel()
                    if (nzCoverFades(state.result.dataSource, fade)) {
                        alpha = 0f
                        running[0] = scope.launch {
                            animate(0f, 1f, animationSpec = TweenSpec(fade.durationMs, easing = fade.easing)) { v, _ ->
                                alpha = v
                            }
                        }
                    } else {
                        alpha = 1f
                    }
                }
            },
            modifier = Modifier.fillMaxSize().graphicsLayer { this.alpha = alpha },
        )
    }

    /**
     * Les pixels d'une pochette, décodés à `sizePx` — le chemin du fond du
     * lecteur (JF), qui doit flouter l'image lui-même.
     *
     * `allowHardware(false)` est obligatoire : un bitmap lu pixel par pixel ne
     * peut pas être un `Hardware` bitmap. Le fichier vient déjà de `nz-cache`
     * (le même fetcher que l'[Image] dessinée), donc c'est un décodage, jamais
     * une requête réseau; et c'est le MÊME `SingletonImageLoader` — la règle du
     * fichier, « the one ImageLoader the app uses ».
     */
    suspend fun bitmap(context: Context, url: String, sizePx: Int): ImageBitmap? {
        val result = SingletonImageLoader.get(context).execute(
            ImageRequest.Builder(context)
                .data(NzCoverRequest(url = url, sizePx = sizePx))
                .size(sizePx)
                .allowHardware(false)
                .build(),
        )
        return (result.image as? BitmapImage)?.bitmap?.asImageBitmap()
    }
}
