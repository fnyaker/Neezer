package fr.neezer.mobile.bridge

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext
import uniffi.nz_ffi.HeartOutcome
import uniffi.nz_ffi.HeartState
import uniffi.nz_ffi.HeartsListener
import uniffi.nz_ffi.Screens
import uniffi.nz_ffi.TrackRow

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
        ids.forEach { told["artist:$it"] = on }
        artistDrawings.tryEmit(ArtistDrawn(ids, on))
    }

    private val muting = MutableStateFlow<Set<String>>(emptySet())

    /**
     * The artists disliked since the app started, by every id they have
     * (`stores.js#dislikedArtists`): what is already on screen drops them at the
     * tap, the server filters every later answer.
     */
    val muted: StateFlow<Set<String>> = muting.asStateFlow()

    fun mute(ids: List<String>, on: Boolean) = muting.update { if (on) it + ids else it - ids.toSet() }

    private val told = java.util.concurrent.ConcurrentHashMap<String, Boolean>()

    /**
     * `actions.js#entityHeart`: the last heart the server took in this process,
     * from a card or a page, else what the card says ([listed]).
     */
    fun kept(kind: String, id: String, listed: Boolean): Boolean = told["$kind:$id"] ?: listed

    /** A heart written: its card's menu offers the way back. A refusal changes nothing. */
    fun settled(kind: String, id: String, heart: HeartOutcome) {
        if (heart.state == HeartState.DONE || heart.state == HeartState.IMPORTING) told["$kind:$id"] = heart.on
    }

    /** Signed out: the next account's hearts are its own. */
    fun forget() = told.clear()

    fun install(screens: Screens) = screens.subscribeHearts(object : HeartsListener {
        override fun onImportEnded(id: String, title: String, error: String?) {
            NzLibrary.favoriteChanged("playlist")
            told["playlist:$id"] = error == null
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

/** `stores.js#wanted`: a suggestion by a disliked artist (its main one) is not shown. */
fun List<TrackRow>.wanted(muted: Set<String>): List<TrackRow> =
    if (muted.isEmpty()) this else filterNot { row -> row.artistRefs.firstOrNull()?.id in muted }

/** The write itself; the shelf that lists it is told once it is accepted. */
suspend fun Screens.heart(
    kind: String,
    id: String,
    on: Boolean,
    title: String,
    artist: String? = null,
    artistId: String? = null,
): HeartOutcome = setEntityFavorite(kind, id, on, title, artist, artistId).also {
    NzHearts.settled(kind, id, it)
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
    state == HeartState.IMPORTING -> "Ajout à tes favoris en cours…"
    on -> "Ajouté à tes favoris"
    else -> "Retiré de tes favoris"
}
