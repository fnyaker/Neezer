package fr.neezer.mobile.feature.search

import fr.neezer.mobile.designsystem.NzRowSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import uniffi.nz_ffi.ImportOffer
import uniffi.nz_ffi.NzException
import uniffi.nz_ffi.RadioPlan
import uniffi.nz_ffi.SearchFallback
import uniffi.nz_ffi.SearchScope
import uniffi.nz_ffi.SearchSource
import uniffi.nz_ffi.SourceMark
import uniffi.nz_ffi.TrackRow
import uniffi.nz_ffi.TranscriptHit
import uniffi.nz_ffi.WideYoutubeResults

/**
 * The two seams, as a test sees them: every call counted, and a failure or a
 * hold a test can ask for.
 *
 * The counts ARE the acceptance (requests, not durations): a settled query is
 * `searches == 1` and `fallbacks == 1`, « daft punk » typed fast is the same two,
 * a warm read is `cacheReads == 1` and `searches == 0`.
 */
class FakeSearchService(
    /** What `cachedSearch` answers, by term (a `null` is "nothing kept"). */
    val kept: MutableMap<String, SearchAnswer> = mutableMapOf(),
    /** What `search` answers, by term; the default is a library answer. */
    val fresh: MutableMap<String, SearchAnswer> = mutableMapOf(),
    /** What `sourceHits` answers, whichever source is asked. */
    var woven: SearchAnswer = SearchFixtures.answer(trackCount = 5, youtubeAt = 4),
    var plan: RadioPlan = SearchFixtures.plan(),
) : SearchService {
    var searches = 0
    var fallbacks = 0
    var cacheReads = 0
    var radioCalls = 0
    var cancelled = 0
    var wides = 0

    /** The chip each wide search was asked with. */
    val wideFallbackFlags = mutableListOf<Boolean>()

    /** What `youtubeWide` answers for a term: two videos by default. */
    var wide: (String) -> WideYoutubeResults = { term -> wideAnswer(term) }

    /** A failure the next `youtubeWide` throws (the FFI itself failing). */
    var wideFailure: Throwable? = null

    /** Zeroes the counters, so a second measure is not the sum of both. */
    fun forget() {
        searches = 0
        fallbacks = 0
        cacheReads = 0
        radioCalls = 0
        cancelled = 0
        wides = 0
    }

    /** The terms searched, in order. */
    val terms = mutableListOf<String>()
    val scopes = mutableListOf<SearchScope>()
    val fallbackFlags = mutableListOf<Boolean>()

    /** A failure the next `search` throws. */
    var searchFailure: Throwable? = null

    /** When set, `searchFailure` is thrown for this scope only. */
    var failScope: SearchScope? = null

    /** A failure the next `sourceHits` throws. */
    var fallbackFailure: Throwable? = null

    /** Held when a test wants a read IN FLIGHT (the cancellation proof). */
    var gate: CompletableDeferred<Unit>? = null

    var recents: MutableList<String> = mutableListOf()
    var admin = false
    /** The sources asked by themselves. */
    var asked: List<SearchSource> = SearchFixtures.sources

    /** `term:source` of each `sourceHits`, in order. */
    val askedOf = mutableListOf<String>()

    /** Held by source: that one is slow, the others answer. */
    val sourceGates = mutableMapOf<String, CompletableDeferred<Unit>>()

    /** One source's own answer, when it differs from [woven]. */
    val wovenBy = mutableMapOf<String, SearchAnswer>()

    /** The second reads of a `pending` answer, and what they answer. */
    var wholes = 0
    var whole: SearchAnswer? = null
    var wholeGate: CompletableDeferred<Unit>? = null
    var offer: ImportOffer? = null

    override suspend fun cachedSearch(
        term: String,
        scope: SearchScope,
        fallback: Boolean,
    ): SearchAnswer? {
        cacheReads += 1
        val answer = kept[term] ?: return null
        return if (fallback) answer else answer.copy(youtube = 0, youtubeAnswered = false)
    }

    override suspend fun search(
        term: String,
        scope: SearchScope,
        fallback: Boolean,
    ): SearchAnswer {
        searches += 1
        terms += term
        scopes += scope
        fallbackFlags += fallback
        try {
            gate?.await()
        } catch (e: CancellationException) {
            cancelled += 1
            throw e
        }
        if (failScope == null || failScope == scope) searchFailure?.let { throw it }
        return fresh[term] ?: when (scope) {
            SearchScope.LIBRARY -> SearchFixtures.answer(term = term)
            SearchScope.PODCASTS -> SearchFixtures.podcastsAnswer(term)
            SearchScope.SHOWS -> SearchFixtures.showsAnswer(term)
        }
    }

    override suspend fun searchWhole(term: String, fallback: Boolean): SearchAnswer {
        wholes += 1
        wholeGate?.await()
        return whole ?: SearchFixtures.answer(term = term)
    }

    override suspend fun sourceHits(term: String, source: String): SearchAnswer {
        fallbacks += 1
        askedOf += "$term:$source"
        sourceGates[source]?.await()
        fallbackFailure?.let { throw it }
        return (wovenBy[source] ?: woven).copy(term = term)
    }

    override suspend fun youtubeWide(term: String, fallback: Boolean): WideYoutubeResults {
        wides += 1
        wideFallbackFlags += fallback
        wideFailure?.let { throw it }
        return wide(term)
    }

    override suspend fun searchAsRadio(term: String): RadioPlan {
        radioCalls += 1
        radioGate?.await()
        return plan
    }

    var radioGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null

    override fun recentSearches(): List<String> = recents.toList()

    override fun noteSearch(term: String) {
        recents.removeAll { it.equals(term, ignoreCase = true) }
        recents.add(0, term.trim())
        while (recents.size > SearchModel.RECENT_MAX) recents.removeAt(recents.lastIndex)
    }

    override fun clearRecentSearches() = recents.clear()

    /** Every forget and put-back, in order (`forget:term`, `keep:a,b`). */
    val recentWrites = mutableListOf<String>()

    override fun forgetSearch(term: String): List<String> {
        recentWrites += "forget:$term"
        val before = recents.toList()
        recents.removeAll { it.equals(term.trim(), ignoreCase = true) }
        return before
    }

    override fun keepRecentSearches(terms: List<String>) {
        recentWrites += "keep:" + terms.joinToString(",")
        recents = terms.toMutableList()
    }

    override fun sources(): List<SearchSource> = asked

    var marks: List<SourceMark> = SearchFixtures.marks

    override fun sourceMarks(): List<SourceMark> = marks

    override fun isAdmin(): Boolean = admin

    /**
     * `/api/transcribe/status`'s ready count. Three by default, so a member is
     * offered « Podcasts » as on a server that has transcripts.
     */
    var readyCount = 3
    var statusFailure: Exception? = null
    var statusReads = 0
    var cachedPages = 0

    override suspend fun transcriptsReady(): Int {
        statusReads++
        statusFailure?.let { throw it }
        return readyCount
    }

    override fun cachedTranscriptPages(): Int = cachedPages

    /** The provider ids subscribed, in order; a non-null failure is thrown instead. */
    val subscribed = mutableListOf<String>()
    var subscribeFailure: Exception? = null

    override suspend fun subscribePodcast(deezerId: String): String {
        subscribeFailure?.let { throw it }
        subscribed += deezerId
        return "uuid-$deezerId"
    }

    override fun importOffer(text: String): ImportOffer? =
        offer?.takeIf { text.contains(it.url) }

    /** The one text that is a video's link. */
    var videoLink: String? = null

    override fun isVideoLink(text: String): Boolean = text.trim() == videoLink

    override val minTerm: Int = 1

    override val topTracks: Int = 10

    /** The library answer the fake hands out for [term], for a test's own asserts. */
    fun answerFor(term: String): SearchAnswer =
        fresh[term] ?: SearchFixtures.answer(term = term)
}

/** The player, as a test sees it: what a press would have sent. */
class FakeSearchPlayer : SearchPlayer {
    data class Press(val tracks: List<TrackRow>, val kind: String, val id: String)

    val presses = mutableListOf<Press>()
    val entities = mutableListOf<Pair<String, String>>()

    private var choice = 0

    /** The core's ticket: a later tap or play makes this one's answer late. */
    override fun atTap(): SearchPlayer {
        var mine = ++choice
        val fake = this
        return object : SearchPlayer by fake {
            override fun play(tracks: List<TrackRow>, contextKind: String, contextId: String) {
                if (mine != choice) return
                fake.play(tracks, contextKind, contextId)
                mine = choice
            }

            override fun stillChosen(): Boolean = mine == choice

            override fun tappedAgain(): Boolean = mine == choice
        }
    }

    override fun play(tracks: List<TrackRow>, contextKind: String, contextId: String) {
        choice++
        presses += Press(tracks, contextKind, contextId)
    }

    override fun playEntity(kind: String, id: String) {
        entities += kind to id
    }

    val passages = mutableListOf<Pair<String, Double>>()

    override fun playEpisodeAt(hit: TranscriptHit, seconds: Double) {
        passages += hit.episodeId to seconds
    }
}

/** An answer with nothing in it, for the empty states. */
fun emptyAnswer(term: String, scope: SearchScope = SearchScope.LIBRARY): SearchAnswer =
    SearchFixtures.answer(
        term = term,
        scope = scope,
        trackCount = 0,
        artists = emptyList(),
        albums = emptyList(),
        playlists = emptyList(),
        top = null,
    )

/** What the core answers for a pasted video's link: its empty list, then the [found] video. */
fun linkedAnswer(term: String, found: Boolean, failure: SearchFallback? = null): SearchAnswer =
    SearchFixtures.answer(
        term = term,
        trackCount = if (found) 1 else 0,
        youtubeAt = if (found) 0 else null,
        artists = emptyList(),
        albums = emptyList(),
        playlists = emptyList(),
        top = null,
        youtubeFailure = failure,
    ).copy(linked = true)

/** `NzException.Unsupported`, the server being older than a route (rule 7). */
fun unsupported(feature: String = "transcription"): NzException =
    NzException.Unsupported(feature)

/** The row source of an answer, for a test that reads what the screen would. */
fun rowsOf(answer: SearchAnswer): NzRowSource = answer.tracks

/** A fallback's own refusal, as the core hands it over. */
fun failedFallback(): SearchAnswer =
    SearchFixtures.answer(youtubeFailure = SearchFallback.UNAVAILABLE)

/** A wide YouTube answer: [count] videos, or the [failure] the core reports. */
fun wideAnswer(
    term: String,
    count: Int = 2,
    failure: SearchFallback? = null,
): WideYoutubeResults = WideYoutubeResults(
    term = term,
    tracks = if (failure != null) {
        emptyList()
    } else {
        SearchFixtures.rows(count).map { it.copy(key = "yt:${it.key}", id = "yt-${it.id}", source = "youtube") }
    },
    received = (count + 2).toUInt(),
    failure = failure,
)
