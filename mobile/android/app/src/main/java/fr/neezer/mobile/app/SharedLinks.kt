package fr.neezer.mobile.app

import fr.neezer.mobile.bridge.LateStart
import fr.neezer.mobile.feature.search.SearchPlayer
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import uniffi.nz_ffi.TrackRow

/**
 * The Android share sheet's door (`ACTION_SEND`, `text/plain`): the owner asked
 * that « l'application doit pouvoir lire des vidéos YouTube si on lui partage un
 * lien » — choosing Neezer in the YouTube app's or a browser's share sheet opens
 * the app and PLAYS that video's audio at once.
 *
 * What a share holds is TEXT (« Titre https://youtu.be/… »), so it is read in
 * Rust, where CI tests it: [videoId] is `nz_shared_youtube_video` (the 11-char id
 * of ONE video, or `null`), [firstUrl] is `nz_shared_url` (the first link of the
 * text). Then, in this order:
 *
 * 1. a YouTube video: [fetch] (`GET /api/youtube/video?url=<id>`, ONE request on
 *    the `User` lane) gives one playable row, [player] starts it NOW and
 *    [openPlayer] opens the full-screen player. A toast says it is on its way
 *    (the server asks YouTube first: rule 2, nothing silent for a second);
 * 2. another link the app opens (a Deezer or Spotify playlist, a party, an
 *    `/app/#/…` page): [openLink], as before this door existed;
 * 3. anything else: « Ce lien n'est pas une vidéo YouTube. ».
 *
 * Not signed in, no server, no core: [blocked] names the cause and nothing is
 * sent. A failure is the server's sentence ([describe] is `NzErrors.text`).
 *
 * Plain Kotlin over its seams, so `SharedLinksTest` runs it on the JVM.
 */
internal class SharedLinks(
    private val scope: CoroutineScope,
    private val videoId: (String) -> String?,
    private val firstUrl: (String) -> String?,
    private val opensInApp: (String) -> Boolean,
    private val openLink: (String) -> Unit,
    private val blocked: () -> String?,
    private val fetch: suspend (String) -> TrackRow,
    private val player: () -> SearchPlayer,
    private val openPlayer: () -> Unit,
    private val toast: (String) -> Unit,
    private val describe: (Throwable) -> String,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    /** What one share became, for the tests (and nothing else). */
    enum class Outcome { Video, Link, NotAVideo, Blocked }

    /** Reads one shared text and acts on it. Never throws. */
    fun handle(text: String): Outcome {
        val id = runCatching { videoId(text) }.getOrNull()
        if (id == null) {
            val url = runCatching { firstUrl(text) }.getOrNull()
            if (url != null && runCatching { opensInApp(url) }.getOrDefault(false)) {
                openLink(url)
                return Outcome.Link
            }
            toast(NOT_A_VIDEO)
            return Outcome.NotAVideo
        }
        runCatching { blocked() }.getOrElse { it.message }?.let { cause ->
            toast(cause)
            return Outcome.Blocked
        }
        toast(LOADING)
        starts.begin(id, player(), { toast(describe(it)) }) { player ->
            val row = withContext(io) { fetch(id) }
            if (!player.stillChosen()) return@begin
            // The search's own tap (`SearchEntry`'s `playTrack`): the row alone,
            // then the player's refill — one queue rule for one kind of row.
            player.play(listOf(row), "radio", "track:${row.id}")
            openPlayer()
        }
        return Outcome.Video
    }

    private val starts = LateStart<SearchPlayer>(scope)

    companion object {
        /** The owner's own sentence (`nz_core::search::NOT_A_VIDEO`). */
        const val NOT_A_VIDEO = "Ce lien n'est pas une vidéo YouTube."

        /** Said at once: the server asks YouTube before the row exists. */
        const val LOADING = "Vidéo YouTube : lancement…"

        /** No server configured, or nobody signed in on it. */
        const val SIGN_IN = "Connecte-toi à ton serveur Neezer pour lire ce lien."

        /** The core could not be built (its own cause is shown elsewhere). */
        const val NO_CORE = "Le noyau de l'application n'est pas disponible : redémarre l'application."
    }
}
