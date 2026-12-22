package fr.neezer.mobile.bridge

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.withContext
import uniffi.nz_ffi.HeartOutcome
import uniffi.nz_ffi.HeartState
import uniffi.nz_ffi.HeartsListener
import uniffi.nz_ffi.Screens

/**
 * The hearts of the albums, artists and playlists. Their order, what a refusal
 * goes back to and the wait for an import are the core's (`entity/heart.rs`,
 * `entity/pending.rs`); a screen paints its tap, then what the core answers.
 */
object NzHearts {
    /** The import a playlist's heart waited for ended; [error] null: it is in. */
    data class Ended(val id: String, val title: String, val error: String?)

    /** A playlist's heart changed without a tap on its page. */
    data class Drawn(val id: String, val on: Boolean)

    /** An artist's heart moved by « Je n'aime pas » (or its undo), by every id they have. */
    data class ArtistDrawn(val ids: List<String>, val on: Boolean)

    // Told from a Rust thread, so never suspended; an end is rare and said once.
    private val endings = MutableSharedFlow<Ended>(replay = 0, extraBufferCapacity = 64)
    private val drawings = MutableSharedFlow<Drawn>(replay = 0, extraBufferCapacity = 64)

    private val artistDrawings = MutableSharedFlow<ArtistDrawn>(replay = 0, extraBufferCapacity = 64)

    val ended: SharedFlow<Ended> = endings.asSharedFlow()
    val drawn: SharedFlow<Drawn> = drawings.asSharedFlow()

    val artists: SharedFlow<ArtistDrawn> = artistDrawings.asSharedFlow()

    fun artistDrawn(ids: List<String>, on: Boolean) {
        artistDrawings.tryEmit(ArtistDrawn(ids, on))
    }

    fun install(screens: Screens) = screens.subscribeHearts(object : HeartsListener {
        override fun onImportEnded(id: String, title: String, error: String?) {
            NzLibrary.favoriteChanged("playlist")
            drawings.tryEmit(Drawn(id, error == null))
            endings.tryEmit(Ended(id, title, error))
        }
    })

    /** The heart of a failed import, put again. Null: a newer tap owns it. */
    suspend fun retry(io: CoroutineDispatcher, end: Ended, write: suspend () -> HeartOutcome): HeartOutcome? {
        drawings.tryEmit(Drawn(end.id, true))
        return heartWrite(io, on = true, write)?.also { drawings.tryEmit(Drawn(end.id, it.on)) }
    }
}

/** The write itself; the shelf that lists it is told once it is accepted. */
suspend fun Screens.heart(
    kind: String,
    id: String,
    on: Boolean,
    title: String,
    artist: String? = null,
    artistId: String? = null,
): HeartOutcome = setEntityFavorite(kind, id, on, title, artist, artistId).also {
    if (it.state == HeartState.DONE) NzLibrary.favoriteChanged(kind)
}

/** What to draw and say after a tap to [on]; null when a newer tap owns the heart. */
suspend fun heartWrite(
    io: CoroutineDispatcher,
    on: Boolean,
    write: suspend () -> HeartOutcome,
): HeartOutcome? = try {
    withContext(io) { write() }.takeIf { it.state != HeartState.SUPERSEDED }
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    HeartOutcome(HeartState.REFUSED, !on, NzErrors.text(e))
}

/** `toggleEntityFavorite`'s toasts. */
fun HeartOutcome.said(): String = when {
    state == HeartState.REFUSED -> "Échec de la mise à jour : ${cause.orEmpty()}"
    state == HeartState.IMPORTING -> "Ajout à vos favoris en cours…"
    on -> "Ajouté à vos favoris"
    else -> "Retiré de vos favoris"
}
