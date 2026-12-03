package fr.neezer.mobile.bridge

/**
 * « Ouvre ce panneau d'épisode » across two screens (`transcript.js#requestEpisodePanel`):
 * a transcript passage tapped in Rechercher plays the episode at that moment and
 * opens its show, whose page then opens the episode's panel on « Transcription ».
 *
 * One pending request, taken once by the show it names: a show opened later, or
 * another show, never inherits it.
 */
object EpisodePanelRequests {
    data class Request(val showId: String, val episodeId: String, val seconds: Double)

    @Volatile
    private var pending: Request? = null

    fun request(showId: String, episodeId: String, seconds: Double) {
        if (showId.isBlank() || episodeId.isBlank()) return
        pending = Request(showId, episodeId, seconds)
    }

    /** The request for [showId], removed as it is read; `null` when there is none. */
    @Synchronized
    fun take(showId: String): Request? {
        val request = pending ?: return null
        if (request.showId != showId) return null
        pending = null
        return request
    }
}
