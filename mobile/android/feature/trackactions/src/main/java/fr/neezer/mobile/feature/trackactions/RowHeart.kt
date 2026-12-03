package fr.neezer.mobile.feature.trackactions

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import fr.neezer.mobile.bridge.NzBridge
import fr.neezer.mobile.bridge.NzErrors
import fr.neezer.mobile.designsystem.NzGlyph
import fr.neezer.mobile.designsystem.NzIconButton
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.designsystem.NzToasts
import kotlinx.coroutines.launch
import uniffi.nz_ffi.TrackRow

/**
 * A row's heart (`TrackRow.svelte`'s `.fav`) for a list whose model holds no
 * « aimé » state of its own — an album's or an artist's tracklist.
 *
 * The glyph flips in the same frame, then ONE write (`like` / `unlike`); a
 * refusal flips it back and « Réessayer » does the SAME write. The state is the
 * row's own until its list is read again (the server's answer then carries it).
 * [write] is the seam a JVM test replaces; the app uses the core's.
 */
@Composable
fun RowHeart(
    row: TrackRow,
    write: suspend (key: String, liked: Boolean) -> Unit = ::coreWrite,
) {
    var liked by remember(row.key, row.liked) { mutableStateOf(row.liked) }
    val scope = rememberCoroutineScope()
    fun toggle() {
        val next = !liked
        liked = next
        scope.launch {
            runCatching { write(row.key, next) }.onFailure { error ->
                // A newer tap owns the heart: an older refusal leaves it alone.
                if (liked != next) return@onFailure
                liked = !next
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
