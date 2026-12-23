package fr.neezer.mobile.feature.trackactions

import fr.neezer.mobile.bridge.NzErrors
import fr.neezer.mobile.bridge.NzHearts
import fr.neezer.mobile.bridge.NzLibrary
import fr.neezer.mobile.bridge.NzShelf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.nz_ffi.ArtistDislikeOutcome
import uniffi.nz_ffi.HeartState

/**
 * « Je n'aime pas cet artiste » and back, from a card, the artist's page or the
 * third disliked title's toast (`lib/actions.js#toggleArtistDislike`). The order
 * of the taps and what a refusal goes back to are the core's
 * (`entity/dislike.rs`); this says it, and moves what is on screen.
 */
class ArtistDislikeWriter(
    private val write: suspend (id: String, on: Boolean, name: String, follow: Boolean) -> ArtistDislikeOutcome,
    /** Takes the artist out of a generated queue; true when their title was playing. */
    private val drop: (ids: List<String>) -> Boolean,
    private val writes: CoroutineScope,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val causeText: (Throwable) -> String = { NzErrors.text(it) },
    private val toast: (String, String?, (() -> Unit)?) -> Unit,
) {
    fun set(id: String, name: String, on: Boolean) = send(id, name, on, quiet = false, follow = false)

    private fun send(id: String, name: String, on: Boolean, quiet: Boolean, follow: Boolean) {
        writes.launch {
            // Skipped before the request, like a disliked title.
            var skipped = on && dropped(listOf(id))
            NzHearts.mute(listOf(id), on)
            val answer = try {
                withContext(io) { write(id, on, name, follow) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ArtistDislikeOutcome(HeartState.REFUSED, !on, false, emptyList(), causeText(e))
            }
            when (answer.state) {
                HeartState.SUPERSEDED -> return@launch
                HeartState.REFUSED -> {
                    NzHearts.mute(listOf(id), !on)
                    val what = if (on) "L'artiste n'a pas pu être écarté" else "L'artiste n'a pas pu être rétabli"
                    toast("$what : ${answer.cause.orEmpty()}.", "Réessayer") { send(id, name, on, quiet, follow) }
                    return@launch
                }
                else -> Unit
            }
            // The queue may name them by another of their ids.
            if (on && dropped(answer.keys)) skipped = true
            NzHearts.mute(answer.keys, on)
            NzLibrary.changed(NzShelf.Dislikes)
            if (answer.unfollowed || (!on && follow)) {
                NzLibrary.favoriteChanged("artist")
                NzHearts.artistDrawn(answer.keys, on = !on)
            }
            when {
                quiet -> Unit
                on -> toast(
                    if (skipped) "Titre passé, cet artiste ne sera plus proposé" else "Cet artiste ne sera plus proposé",
                    "Annuler",
                ) { send(id, name, on = false, quiet = true, follow = answer.unfollowed) }
                else -> toast("Cet artiste peut de nouveau être proposé", null, null)
            }
        }
    }

    private suspend fun dropped(ids: List<String>): Boolean =
        withContext(io) { runCatching { drop(ids) }.getOrDefault(false) }
}
