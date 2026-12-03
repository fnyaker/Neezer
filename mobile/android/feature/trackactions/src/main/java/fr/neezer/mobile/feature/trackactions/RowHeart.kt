package fr.neezer.mobile.feature.trackactions

import androidx.compose.runtime.Composable
import androidx.compose.runtime.rememberCoroutineScope
import fr.neezer.mobile.bridge.NzBridge
import fr.neezer.mobile.bridge.NzErrors
import fr.neezer.mobile.bridge.NzLikes
import fr.neezer.mobile.bridge.rememberLiked
import fr.neezer.mobile.designsystem.NzGlyph
import fr.neezer.mobile.designsystem.NzIconButton
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.designsystem.NzToasts
import kotlinx.coroutines.launch
import uniffi.nz_ffi.TrackRow

/**
 * A row's heart (`TrackRow.svelte`'s `.fav`) for a list whose model holds no
 * « aimé » state of its own — an album's or an artist's tracklist, search, home.
 *
 * It reads the hearts' one truth ([NzLikes]): a title liked from the player or
 * from another list is lit here too, without the list being read again. The
 * glyph flips in the same frame (every heart of the title with it), then ONE
 * write (`like` / `unlike`); a refusal flips it back and « Réessayer » does the
 * SAME write. [write] is the seam a JVM test replaces; the app uses the core's.
 */
@Composable
fun RowHeart(
    row: TrackRow,
    write: suspend (key: String, liked: Boolean) -> Unit = ::coreWrite,
) {
    val liked = rememberLiked(row.key, row.liked)
    val scope = rememberCoroutineScope()
    fun toggle() {
        val next = !NzLikes.liked(row.key, row.liked)
        NzLikes.touch(row.key, next)
        scope.launch {
            runCatching { write(row.key, next) }.onFailure { error ->
                // A newer tap owns the heart: an older refusal leaves it alone.
                if (NzLikes.liked(row.key, row.liked) != next) return@onFailure
                NzLikes.touch(row.key, !next)
                NzToasts.show(
                    text = if (next) "Impossible d'ajouter aux favoris : ${NzErrors.text(error)}" else "Impossible de retirer des favoris : ${NzErrors.text(error)}",
                    actionLabel = "Réessayer",
                    onAction = { toggle() },
                )
            }
        }
    }
    NzIconButton(
        glyph = if (liked) NzGlyph.HeartFilled else NzGlyph.Heart,
        contentDescription = if (liked) "Retirer ${row.title} des favoris" else "Ajouter ${row.title} aux favoris",
        onClick = { toggle() },
        // `.fav`: dim at rest, the heart's own ink (`--hrt`) once liked.
        tint = if (liked) Sillon.colors.hrt else Sillon.colors.dim,
    )
}

private suspend fun coreWrite(key: String, liked: Boolean) {
    val screens = NzBridge.core?.screens() ?: error("le noyau n'est pas disponible")
    if (liked) screens.like(key) else screens.unlike(key)
}
