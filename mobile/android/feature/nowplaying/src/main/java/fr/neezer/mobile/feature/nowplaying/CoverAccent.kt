package fr.neezer.mobile.feature.nowplaying

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import fr.neezer.mobile.designsystem.LocalNzCoverLoader
import fr.neezer.mobile.designsystem.NzCoverColor
import fr.neezer.mobile.designsystem.NzCoverLoader
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Pochette's accent follows the PLAYING sleeve — `webapp/src/lib/theme.js`'s
 * watcher (lines 318-384), ported.
 *
 * The native theme stayed « une sorte d'orange » whatever played (reported
 * 2026-12-04): `NzAppearance.applyCoverAccent` existed and nothing called it,
 * so every title painted `ACCENT_FALLBACK`. This is the caller, with the web's
 * rules:
 *
 * - keyed on the title's COVER URL (a string), never on the state object that
 *   ticks with the position — `theme.js` paid for that once;
 * - a sleeve-less title costs NO decode: the designed fallback `#FF6B4A`;
 * - otherwise the 96 px variant (`dominantColor`'s `loResCover(url, 96)`),
 *   drawn at 24 × 24 and scored by `sampleOfImage` ([NzCoverColor.sample]),
 *   then [NzCoverColor.accentFor] — scaled until 4.5:1 on the ink;
 * - an unreadable sleeve resolves to `accentFor([60,40,90])` = `#9060D8`, as
 *   `dominantColor`'s `onerror` does;
 * - a slower decode never overwrites a newer sleeve's colour (the effect is
 *   cancelled by the next key);
 * - only while Pochette is the theme (`enabled`): the other themes pay nothing.
 *
 * ZERO requests: the cover loader decodes the bytes the rows and the mini
 * player already hold (the same 96 px decode as the backdrop, a memory hit).
 * Colours are kept per URL (200, as `color.js#CACHE_MAX`), so a queue walked
 * back and forth decodes each sleeve once.
 */
@Composable
fun CoverAccentWatcher(enabled: Boolean, onAccent: (String) -> Unit) {
    if (!enabled) return
    val state by NowPlayingSession.model.state.collectAsState()
    val cover = state.current?.cover
    val hasTrack = state.current != null
    val loader = LocalNzCoverLoader.current
    val apply by rememberUpdatedState(onAccent)
    LaunchedEffect(cover, hasTrack, loader) {
        if (!hasTrack) return@LaunchedEffect
        apply(CoverAccents.resolve(cover, loader) ?: return@LaunchedEffect)
    }
}

/** The per-URL colours and the one decode path, outside composition (testable). */
internal object CoverAccents {
    private const val CACHE_MAX = 200
    private const val DECODE_PX = 96
    private val cache = object : LinkedHashMap<String, String>(32, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean = size > CACHE_MAX
    }

    /**
     * The accent hex for [cover]; `null` when there is no loader to read it
     * with (a preview, a test without covers) — the painted colour stays.
     */
    suspend fun resolve(cover: String?, loader: NzCoverLoader?): String? {
        if (cover == null) return NzCoverColor.ACCENT_FALLBACK
        synchronized(cache) { cache[cover] }?.let { return it }
        if (loader == null) return null
        val hex = withContext(Dispatchers.Default) {
            val bitmap = runCatching { loader.bitmap(cover, DECODE_PX) }.getOrNull()
            if (bitmap == null) {
                // Not memoised (`dominantColor`: « DON'T memoize the fallback »):
                // the next visit gets the real colour once the art is reachable.
                return@withContext null
            }
            NzCoverColor.accentFor(NzCoverColor.sample(NzCoverColor.pixels(bitmap, NzCoverColor.SAMPLE_PX)).color)
        }
        if (hex == null) return NzCoverColor.accentFor(NzCoverColor.FALLBACK)
        synchronized(cache) { cache[cover] = hex }
        return hex
    }
}
