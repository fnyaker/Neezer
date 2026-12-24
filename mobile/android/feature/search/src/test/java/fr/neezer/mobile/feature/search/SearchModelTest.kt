package fr.neezer.mobile.feature.search

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.nz_ffi.EntityKind
import uniffi.nz_ffi.SearchEntity
import uniffi.nz_ffi.SearchFallback
import uniffi.nz_ffi.SearchScope
import uniffi.nz_ffi.SearchSource

/**
 * The search's rules, on the JVM: the request counts, the debounce on a VIRTUAL
 * clock, the kept answer, the fallback's beat, the radio and the chip.
 *
 * Every number asserted here is one the PR states: a settled query = 2 requests,
 * « daft punk » typed fast = 2, a warm read = 0 blocking, a tab switch = 0, a
 * launch = 0.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SearchModelTest {

    private class Bench(
        val service: FakeSearchService = FakeSearchService(),
        val player: FakeSearchPlayer = FakeSearchPlayer(),
    ) {
        val toasts = mutableListOf<String>()
        lateinit var model: SearchModel

        fun start(scope: kotlinx.coroutines.CoroutineScope, io: kotlinx.coroutines.CoroutineDispatcher): SearchModel {
            model = SearchModel(
                service = service,
                player = player,
                scope = scope,
                io = io,
                toast = { toasts += it },
            )
            return model
        }
    }

    private fun bench(
        service: FakeSearchService = FakeSearchService(),
        body: suspend kotlinx.coroutines.test.TestScope.(Bench) -> Unit,
    ) = runTest {
        val bench = Bench(service)
        bench.start(this, StandardTestDispatcher(testScheduler))
        body(bench)
    }

    /**
     * `PodcastCard.svelte#add`: a catalogue show is subscribed, then the show the
     * server answered opens; a show the library holds opens at once, without a
     * write. Before, the provider's id was opened and ended on « Podcast
     * introuvable ».
     */
    @Test
    fun aCatalogueShowIsSubscribedThenOpened() = bench { bench ->
        val catalogue = SearchEntity(
            id = "123", deezerId = "123", title = "Les Histoires", subtitle = "", cover = null, kind = EntityKind.SHOW,
        )
        bench.model.openShow(catalogue)
        assertEquals("123", bench.model.state.value.subscribing)
        advanceUntilIdle()
        assertEquals(listOf("123"), bench.service.subscribed)
        assertEquals("uuid-123", bench.model.state.value.openShow)
        assertNull(bench.model.state.value.subscribing)
        assertEquals("Podcast ajouté", bench.toasts.last())
        bench.model.consumeOpenShow()
        assertNull(bench.model.state.value.openShow)

        val held = catalogue.copy(id = "uuid-9", deezerId = "9")
        bench.model.openShow(held)
        assertEquals("uuid-9", bench.model.state.value.openShow)
        assertEquals("no write for a show already held", 1, bench.service.subscribed.size)
    }

    /** A refused subscribe names its cause and opens nothing. */
    @Test
    fun aRefusedSubscribeSaysWhy() = bench { bench ->
        bench.service.subscribeFailure = IllegalStateException("hors ligne")
        bench.model.openShow(
            SearchEntity(id = "5", deezerId = "5", title = "X", subtitle = "", cover = null, kind = EntityKind.SHOW),
        )
        advanceUntilIdle()
        assertNull(bench.model.state.value.openShow)
        assertNull(bench.model.state.value.subscribing)
        assertTrue(bench.toasts.last().startsWith("Échec de l'ajout du podcast : "))
    }

    /** « daft punk » typed fast: ONE debounce, so ONE search and ONE fallback. */
    @Test
    fun typingDaftPunkFastSendsTwoRequests() = bench { bench ->
        "daft punk".forEachIndexed { index, _ ->
            bench.model.onQuery("daft punk".take(index + 1))
        }
        // Nothing was asked while the keys were landing.
        assertEquals(0, bench.service.searches)
        advanceTimeBy(SearchModel.DEBOUNCE_MS + 1)
        runCurrent()
        assertEquals("one read for the whole word", 1, bench.service.searches)
        assertEquals("daft punk", bench.service.terms.single())
        assertEquals(0, bench.service.fallbacks)
        // The fallback has its own, longer beat.
        advanceTimeBy(SearchModel.YOUTUBE_MS + 1)
        runCurrent()
        assertEquals(1, bench.service.fallbacks)
        assertEquals("2 requests for the settled query", 2, bench.service.searches + bench.service.fallbacks)
    }

    /**
     * The fallback's beat is counted from the last key (`Search.svelte`'s
     * `ytTimer`): a list that took 500 ms leaves 300 ms, not 800 more.
     */
    @Test
    fun theFallbackIsAskedEightHundredMillisecondsAfterTheLastKey() = bench { bench ->
        bench.model.onQuery("daft punk")
        advanceTimeBy(SearchModel.YOUTUBE_MS - 1)
        runCurrent()
        assertEquals(1, bench.service.searches)
        assertEquals("not before", 0, bench.service.fallbacks)
        advanceTimeBy(1)
        runCurrent()
        assertEquals("at 800 ms", 1, bench.service.fallbacks)
    }

    /** A list slower than the beat: the fallback follows it at once, never before. */
    @Test
    fun aSlowListIsNotFollowedByAnotherWait() = bench { bench ->
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        bench.service.gate = gate
        bench.model.onQuery("daft punk")
        advanceTimeBy(3 * SearchModel.YOUTUBE_MS)
        runCurrent()
        assertEquals("the library's bytes first", 0, bench.service.fallbacks)
        gate.complete(Unit)
        runCurrent()
        assertEquals(1, bench.service.fallbacks)
    }

    private val link = "https://youtu.be/dafaaaaaaa1"

    private fun linkService(found: SearchAnswer = linkedAnswer(link, found = true)) = FakeSearchService(woven = found).apply {
        videoLink = link
        fresh[link] = linkedAnswer(link, found = false)
        // A server where another source leads: it knows nothing of a link.
        asked = listOf(SearchSource("maison", "Maison", wide = false)) + SearchFixtures.sources
    }

    /** `Search.svelte#run`: YouTube alone is asked, once, with no beat to wait for. */
    @Test
    fun aPastedVideoLinkAsksForThatVideoAtOnce() = bench(linkService()) { bench ->
        bench.model.start()
        runCurrent()
        val seen = mutableListOf<List<SearchBlock>>()
        val watch = launch(UnconfinedTestDispatcher(testScheduler)) {
            bench.model.state.collect { seen += searchBlocks(it, 10) }
        }
        bench.model.onQuery(link)
        runCurrent()
        assertEquals("no time passed", 0L, testScheduler.currentTime)
        assertEquals(listOf("$link:youtube"), bench.service.askedOf)
        val state = bench.model.state.value
        assertEquals(1, state.answer?.trackCount)
        assertFalse("nothing wider than one video", state.offersWide)
        assertTrue("never « Aucun résultat » on the way", seen.flatten().none { it is SearchBlock.Note })
        assertEquals("the list goes from the skeleton to the video", 1, searchBlocks(state, 10).count { it is SearchBlock.Track })
        watch.cancel()
        advanceUntilIdle()
        assertEquals("and nothing more", 1, bench.service.fallbacks)
    }

    /** The chip off takes the video away, on brings it back: no other request. */
    @Test
    fun theChipHidesAndShowsAPastedVideoWithoutAsking() = bench(linkService()) { bench ->
        bench.model.start()
        bench.model.onQuery(link)
        advanceUntilIdle()
        bench.model.toggleYoutube()
        advanceUntilIdle()
        assertEquals(0, bench.model.state.value.answer?.trackCount)
        bench.model.toggleYoutube()
        advanceUntilIdle()
        assertEquals(1, bench.model.state.value.answer?.trackCount)
        assertEquals(1, bench.service.fallbacks)
    }

    /** A video that cannot be had: why, and never « Aucun résultat ». */
    @Test
    fun aPastedVideoThatFailsSaysWhy() =
        bench(linkService(linkedAnswer(link, found = false, failure = SearchFallback.GONE))) { bench ->
            bench.model.start()
            bench.model.onQuery(link)
            advanceUntilIdle()
            val blocks = searchBlocks(bench.model.state.value, 10)
            assertEquals(
                SearchBlock.Fallback(FallbackStatus.Failed(SearchFallback.GONE, "YouTube")),
                blocks.last(),
            )
            assertTrue(blocks.none { it is SearchBlock.Note })
            bench.model.retryFallback()
            advanceUntilIdle()
            assertEquals("« Réessayer » asks once more", 2, bench.service.fallbacks)
        }

    /** Nothing found and the fallback failed: both are said (the web's two lines). */
    @Test
    fun anEmptyListStillSaysTheFallbackFailed() {
        val state = SearchModel.State(
            query = "zzz",
            answer = emptyAnswer("zzz"),
            youtube = SearchModel.YoutubeUi.Failed(SearchFallback.UNAVAILABLE, "YouTube"),
            sources = SearchFixtures.sources,
        )
        val blocks = searchBlocks(state, 10)
        assertTrue(blocks.any { it is SearchBlock.Note })
        assertTrue(blocks.any { it is SearchBlock.Fallback })
    }

    /** A new key CANCELS the read in flight: one query at a time, never two. */
    @Test
    fun aNewKeyCancelsTheReadInFlight() = bench { bench ->
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        bench.service.gate = gate
        bench.model.onQuery("da")
        advanceTimeBy(SearchModel.DEBOUNCE_MS + 1)
        runCurrent()
        assertEquals(1, bench.service.searches)
        bench.model.onQuery("daf")
        runCurrent()
        assertEquals("the first read was dropped", 1, bench.service.cancelled)
        gate.complete(Unit)
    }

    /**
     * ONE character is a search, the SPA's (`Search.svelte#run` refuses only an
     * empty term; contract `search/one-letter`: `GET /api/search?q=n`); an empty
     * box asks nothing. The phone used to ask nothing under two characters.
     */
    @Test
    fun oneLetterIsASearchLikeTheWeb() = bench { bench ->
        bench.model.onQuery(" ")
        advanceTimeBy(SearchModel.DEBOUNCE_MS + 1)
        runCurrent()
        assertEquals("an empty term asks nothing", 0, bench.service.searches)
        bench.model.onQuery("d")
        advanceTimeBy(SearchModel.DEBOUNCE_MS + 1)
        runCurrent()
        assertEquals(1, bench.service.searches)
        assertEquals("d", bench.service.terms.single())
    }

    /**
     * The web's beats: the list 280 ms after the last key (`onInput`), the
     * passages 300 ms (`trTimer`) — the phone used 250 for both.
     */
    @Test
    fun theListWaitsTheWebsTwoHundredEightyMilliseconds() = bench { bench ->
        assertEquals(280L, SearchModel.DEBOUNCE_MS)
        assertEquals(300L, SearchModel.TRANSCRIPT_DEBOUNCE_MS)
        bench.model.onQuery("nuit")
        advanceTimeBy(279)
        runCurrent()
        assertEquals("not before the 280th millisecond", 0, bench.service.searches)
        advanceTimeBy(2)
        runCurrent()
        assertEquals(1, bench.service.searches)
    }

    /** The passages keep the web's own beat (`trTimer`): 300 ms, not the list's 280. */
    @Test
    fun thePassagesWaitTheWebsThreeHundredMilliseconds() = bench { bench ->
        bench.model.chooseScope(SearchScope.PODCASTS)
        runCurrent()
        bench.model.onQuery("memoire")
        advanceTimeBy(SearchModel.DEBOUNCE_MS + 1)
        runCurrent()
        assertEquals("not at the list's 280 ms", 0, bench.service.searches)
        advanceTimeBy(SearchModel.TRANSCRIPT_DEBOUNCE_MS - SearchModel.DEBOUNCE_MS)
        runCurrent()
        assertEquals(1, bench.service.searches)
        assertEquals(SearchScope.PODCASTS, bench.service.scopes.last())
    }

    /** A pasted playlist link is an IMPORT: no query, no request. */
    @Test
    fun aPastedPlaylistLinkIsAnImportAndCostsNothing() = bench { bench ->
        bench.service.offer = SearchFixtures.linkOffer
        bench.model.onQuery(SearchFixtures.linkOffer.url)
        advanceTimeBy(SearchModel.DEBOUNCE_MS + 1)
        runCurrent()
        assertEquals(0, bench.service.searches)
        assertEquals(SearchFixtures.linkOffer, bench.model.state.value.importOffer)
        assertEquals(
            "the page is the offer and nothing else",
            listOf(SearchBlock.Header),
            searchBlocks(bench.model.state.value, 10),
        )
    }

    /** The kept copy paints first (stale), the network replaces it (fresh). */
    @Test
    fun theKeptAnswerPaintsThenTheNetworkReplacesIt() = bench { bench ->
        bench.service.kept["daft punk"] = emptyAnswer("daft punk")
        bench.model.onQuery("daft punk")
        advanceTimeBy(SearchModel.DEBOUNCE_MS + 1)
        runCurrent()
        assertEquals(1, bench.service.cacheReads)
        assertEquals(1, bench.service.searches)
        val state = bench.model.state.value
        assertNotNull(state.answer)
        assertFalse("the fresh answer is what is drawn", state.stale)
        assertEquals("the fallback has not answered yet", 0, state.answer!!.youtube)
    }

    /** A refresh that fails keeps what was painted, flagged stale (rule 3). */
    @Test
    fun aFailedRefreshKeepsTheCopy() = bench { bench ->
        bench.service.kept["daft punk"] = emptyAnswer("daft punk")
        bench.service.searchFailure = IllegalStateException("Hors ligne")
        bench.model.onQuery("daft punk")
        advanceTimeBy(SearchModel.DEBOUNCE_MS + 1)
        runCurrent()
        val state = bench.model.state.value
        assertTrue("the copy stays", state.stale)
        assertNotNull(state.answer)
        assertNull("and it is not a failure", state.failure)
    }

    /** Nothing kept and a failure: the cause and « Réessayer ». */
    @Test
    fun nothingToShowIsACauseWithRetry() = bench { bench ->
        bench.service.searchFailure = IllegalStateException("Le serveur ne répond pas")
        bench.model.onQuery("daft punk")
        advanceTimeBy(SearchModel.DEBOUNCE_MS + 1)
        runCurrent()
        assertEquals("Le serveur ne répond pas", bench.model.state.value.failure)
        bench.service.searchFailure = null
        bench.model.retry()
        advanceUntilIdle()
        assertNull(bench.model.state.value.failure)
        assertEquals(2, bench.service.searches)
        assertNotNull(bench.model.state.value.answer)
    }

    /** The fallback joins the SAME list after its own beat, never before. */
    @Test
    fun theFallbackJoinsTheSameListAfterItsBeat() = bench { bench ->
        bench.model.onQuery("daft punk")
        advanceTimeBy(SearchModel.DEBOUNCE_MS + 1)
        runCurrent()
        assertEquals(0, bench.service.fallbacks)
        advanceTimeBy(SearchModel.YOUTUBE_MS + 1)
        runCurrent()
        assertEquals(1, bench.service.fallbacks)
        val state = bench.model.state.value
        assertEquals(1, state.answer?.youtube)
        assertEquals(
            SearchModel.YoutubeUi.Added(1),
            state.youtube,
        )
    }

    /**
     * « Chercher plus largement sur YouTube »: offered when the fallback kept
     * fewer than three rows, ONE request per press (a second press while it runs
     * is nothing), the videos for THIS term only, gone with a new query.
     */
    @Test
    fun theWideSearchIsOneRequestAndBelongsToItsTerm() = bench { bench ->
        bench.model.onQuery("daft punk")
        advanceUntilIdle()
        val before = bench.model.state.value
        assertEquals(SearchModel.YoutubeUi.Added(1), before.youtube)
        assertTrue("one YouTube row: the button is offered", before.offersWide)
        assertTrue(searchBlocks(before, 10).contains(SearchBlock.WideButton(busy = false, name = "YouTube")))

        bench.model.searchWide()
        assertEquals("the button says it works at once", SearchModel.WideUi.Loading("daft punk"), bench.model.state.value.wide)
        bench.model.searchWide()
        advanceUntilIdle()
        assertEquals("two presses, one request", 1, bench.service.wides)
        assertEquals(listOf(true), bench.service.wideFallbackFlags)
        val done = bench.model.state.value
        val wide = done.wideHere as SearchModel.WideUi.Done
        assertEquals(2, wide.rows.size)
        val blocks = searchBlocks(done, 10)
        assertTrue(blocks.contains(SearchBlock.Section(SearchSection.Videos, more = 0)))
        assertEquals(listOf(0, 1), blocks.filterIsInstance<SearchBlock.WideTrack>().map { it.index })
        assertTrue("the button gave way to its answer", blocks.none { it is SearchBlock.WideButton })
        assertEquals("the list itself was not asked again", 1, bench.service.searches)

        bench.model.onQuery("justice")
        assertEquals("a new term drops the videos at once", SearchModel.WideUi.Idle, bench.model.state.value.wide)
        assertTrue(searchBlocks(bench.model.state.value, 10).none { it is SearchBlock.WideTrack })
    }

    /** Three YouTube rows or more, or the chip off: no button. */
    @Test
    fun theWideSearchIsOfferedOnlyWhenYoutubeFoundLittle() = bench { bench ->
        bench.service.woven = SearchFixtures.answer(trackCount = 5, youtubeAt = 4).copy(youtube = 3)
        bench.model.onQuery("daft punk")
        advanceUntilIdle()
        assertEquals(SearchModel.YoutubeUi.Added(3), bench.model.state.value.youtube)
        assertFalse(bench.model.state.value.offersWide)

        bench.service.woven = SearchFixtures.answer(trackCount = 5)
        bench.model.onQuery("air")
        advanceUntilIdle()
        assertEquals(SearchModel.YoutubeUi.Added(0), bench.model.state.value.youtube)
        assertTrue("YouTube answered nothing: offered", bench.model.state.value.offersWide)
        bench.model.toggleYoutube()
        advanceUntilIdle()
        assertFalse("the chip off: YouTube is off here", bench.model.state.value.offersWide)
        assertEquals(0, bench.service.wides)
    }

    /** A refused wide search says why under the list, and « Réessayer » asks ONCE more. */
    @Test
    fun aRefusedWideSearchSaysWhyAndRetriesOnce() = bench { bench ->
        bench.service.wide = { term -> wideAnswer(term, failure = SearchFallback.UNAVAILABLE) }
        bench.model.onQuery("daft punk")
        advanceUntilIdle()
        bench.model.searchWide()
        advanceUntilIdle()
        val state = bench.model.state.value
        assertEquals(SearchModel.WideUi.Failed("daft punk", SearchFallback.UNAVAILABLE), state.wide)
        assertNotNull("the list above is untouched", state.answer)
        assertTrue(searchBlocks(state, 10).contains(SearchBlock.WideFailed(SearchFallback.UNAVAILABLE, "YouTube")))

        bench.service.wide = { term -> wideAnswer(term, count = 0) }
        bench.model.searchWide()
        advanceUntilIdle()
        assertEquals(2, bench.service.wides)
        assertTrue(
            "nothing more is said, not hidden",
            searchBlocks(bench.model.state.value, 10)
                .contains(SearchBlock.Note("Aucune autre vidéo sur YouTube pour « daft punk »."))
        )
    }

    /** The library is drawn alone while the source that leads is slow; its page follows. */
    @Test
    fun aSlowSourceDoesNotHoldTheLibrary() = bench { bench ->
        bench.service.fresh["daft punk"] = SearchFixtures.answer(term = "daft punk", trackCount = 2).copy(pending = true)
        bench.service.whole = SearchFixtures.answer(term = "daft punk", trackCount = 5)
        // What another source adds meanwhile is woven into the library alone: the
        // core says it is still pending.
        bench.service.woven = bench.service.woven.copy(pending = true)
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        bench.service.wholeGate = gate
        bench.model.onQuery("daft punk")
        advanceUntilIdle()
        assertEquals(true, bench.model.state.value.answer?.pending)
        assertFalse("something is on screen: no spinner", bench.model.state.value.loading)
        assertEquals("the other sources are not held", 1, bench.service.askedOf.size)
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(1, bench.service.searches)
        assertEquals(1, bench.service.wholes)
        assertEquals(5, bench.model.state.value.answer?.trackCount)
        assertFalse(bench.model.state.value.answer!!.pending)
    }

    /** Any source but the main one marks its rows; a session known late is read with the answer. */
    @Test
    fun aRowSaysWhichSourceItComesFrom() = bench { bench ->
        bench.service.marks = emptyList()
        bench.model.start(null)
        advanceUntilIdle()
        assertTrue(bench.model.state.value.marks.isEmpty())
        bench.service.marks = listOf(uniffi.nz_ffi.SourceMark("maison", "", "Source : Maison (pas sur Deezer)"))
        bench.model.onQuery("daft punk")
        advanceUntilIdle()
        assertEquals("Source : Maison (pas sur Deezer)", bench.model.state.value.marks["maison"]?.words)
    }

    /** Two sources: what one found is drawn while the other is slow; « Réessayer » is for the one that failed. */
    @Test
    fun eachSourceIsDrawnAsItArrives() = bench { bench ->
        val service = bench.service
        service.asked = listOf(
            SearchSource(id = "maison", name = "Maison", wide = false),
            SearchSource(id = "youtube", name = "YouTube", wide = true),
        )
        service.wovenBy["maison"] = failedFallback()
        service.wovenBy["youtube"] = SearchFixtures.answer(trackCount = 5, youtubeAt = 4, youtubeAnswered = false)
        val slow = kotlinx.coroutines.CompletableDeferred<Unit>()
        service.sourceGates["maison"] = slow
        bench.model.start(null)
        bench.model.onQuery("daft punk")
        advanceUntilIdle()
        assertEquals("Maison et YouTube", bench.model.state.value.sourcesName)
        assertEquals(1, bench.model.state.value.answer?.youtube)
        assertEquals("one is still asked", SearchModel.YoutubeUi.Waiting, bench.model.state.value.youtube)
        slow.complete(Unit)
        advanceUntilIdle()
        assertEquals(
            SearchModel.YoutubeUi.Failed(SearchFallback.UNAVAILABLE, "Maison"),
            bench.model.state.value.youtube,
        )
        service.wovenBy["maison"] = SearchFixtures.answer(trackCount = 5, youtubeAt = 4)
        bench.model.retryFallback()
        advanceUntilIdle()
        assertEquals(
            listOf("daft punk:maison", "daft punk:youtube", "daft punk:maison"),
            service.askedOf,
        )
        assertEquals(SearchModel.YoutubeUi.Added(1), bench.model.state.value.youtube)
    }

    /** A refused fallback keeps the list and says why, with its own retry. */
    @Test
    fun aRefusedFallbackKeepsTheList() = bench { bench ->
        bench.service.woven = failedFallback()
        bench.model.onQuery("daft punk")
        advanceTimeBy(SearchModel.DEBOUNCE_MS + 1)
        runCurrent()
        advanceTimeBy(SearchModel.YOUTUBE_MS + 1)
        runCurrent()
        val state = bench.model.state.value
        assertNotNull("the catalogue's list is untouched", state.answer)
        assertEquals(
            SearchModel.YoutubeUi.Failed(SearchFallback.UNAVAILABLE, "YouTube"),
            state.youtube,
        )
        bench.model.retryFallback()
        advanceUntilIdle()
        assertEquals("Réessayer asks once more", 2, bench.service.fallbacks)
    }

    /** Enter asks at once: the list and the fallback, no beat. */
    @Test
    fun enterAsksTheFallbackAtOnce() = bench { bench ->
        bench.model.onQuery("daft punk")
        bench.model.submit()
        advanceUntilIdle()
        assertEquals(1, bench.service.searches)
        assertEquals("Enter skips the fallback's beat", 1, bench.service.fallbacks)
        assertEquals("and the term is remembered", listOf("daft punk"), bench.service.recents)
    }

    /** Enter on a term the list already answers asks nothing more. */
    @Test
    fun enterOnASettledListAsksNothingMore() = bench { bench ->
        bench.model.onQuery("daft punk")
        advanceUntilIdle()
        bench.service.forget()
        bench.model.submit()
        advanceUntilIdle()
        assertEquals(0, bench.service.searches)
        assertEquals("the fallback had already answered", 0, bench.service.fallbacks)
        assertEquals(listOf("daft punk"), bench.service.recents)
    }

    /** A tab switch costs nothing: the answer already holds every family. */
    @Test
    fun aTabSwitchCostsNothing() = bench { bench ->
        bench.model.onQuery("daft punk")
        advanceUntilIdle()
        val searched = bench.service.searches
        val fell = bench.service.fallbacks
        bench.model.chooseTab(SearchTab.Tracks)
        bench.model.chooseTab(SearchTab.Albums)
        advanceUntilIdle()
        assertEquals(searched, bench.service.searches)
        assertEquals(fell, bench.service.fallbacks)
        assertEquals(SearchTab.Albums, bench.model.state.value.tab)
    }

    /** A source switch is ONE request of its own, on its own route. */
    @Test
    fun aScopeSwitchIsOneRequest() = bench { bench ->
        bench.model.onQuery("memoire")
        advanceUntilIdle()
        bench.service.forget()
        bench.model.chooseScope(SearchScope.PODCASTS)
        advanceUntilIdle()
        assertEquals(1, bench.service.searches)
        assertEquals(SearchScope.PODCASTS, bench.service.scopes.last())
        assertEquals(1, bench.model.state.value.answer?.transcripts?.size)
        assertEquals("no fallback for the podcasts", 0, bench.service.fallbacks)
    }

    /** An older server hides the transcripts instead of failing every visit. */
    @Test
    fun anOlderServerHidesTheTranscriptScope() = bench { bench ->
        // The library works; the transcripts route is the one the server lacks.
        bench.model.onQuery("memoire")
        advanceUntilIdle()
        bench.service.searchFailure = unsupported()
        bench.service.failScope = SearchScope.PODCASTS
        bench.model.chooseScope(SearchScope.PODCASTS)
        advanceUntilIdle()
        val state = bench.model.state.value
        assertFalse(state.podcastsAvailable)
        assertEquals("the library list comes back for real", "memoire", state.answer?.term)
        assertEquals(SearchScope.LIBRARY, state.scope)
        assertTrue(
            "and it says so: ${bench.toasts}",
            bench.toasts.any { it.contains("transcriptions") },
        )
    }

    /**
     * MOBILEKT07-19: the fallback still waiting its beat when the chip moves to
     * « Transcriptions » must not paint its library rows over that scope.
     */
    @Test
    fun theFallbackInFlightNeverLandsOnAnotherScope() = bench { bench ->
        bench.model.onQuery("daft punk")
        advanceTimeBy(SearchModel.DEBOUNCE_MS + 1)
        runCurrent()
        bench.service.forget()
        advanceTimeBy(100)
        bench.model.chooseScope(SearchScope.PODCASTS)
        advanceUntilIdle()
        assertEquals("the fallback was dropped", 0, bench.service.fallbacks)
        assertEquals(SearchScope.PODCASTS, bench.model.state.value.scope)
        assertEquals(1, bench.model.state.value.answer?.transcripts?.size)
        assertTrue(bench.model.state.value.youtube is SearchModel.YoutubeUi.Idle)
    }

    /** MOBILEKT07-20: an older server leaves the library list, not a skeleton. */
    @Test
    fun anOlderServerLeavesTheLibraryAnswerOnScreen() = bench { bench ->
        bench.model.onQuery("memoire")
        advanceUntilIdle()
        bench.service.searchFailure = unsupported()
        bench.service.failScope = SearchScope.PODCASTS
        bench.model.chooseScope(SearchScope.PODCASTS)
        advanceUntilIdle()
        val state = bench.model.state.value
        assertEquals(SearchScope.LIBRARY, state.scope)
        assertEquals("memoire", state.answer?.term)
        assertFalse(state.loading)
    }

    /** MOBILEKT07-21: a trailing space is the same term, the same list: no request. */
    @Test
    fun aKeyThatKeepsTheTrimmedTermAsksNothing() = bench { bench ->
        bench.model.onQuery("daft punk")
        advanceUntilIdle()
        bench.service.forget()
        bench.model.onQuery("daft punk ")
        advanceUntilIdle()
        assertEquals(0, bench.service.searches)
        assertEquals(0, bench.service.fallbacks)
        assertEquals("daft punk ", bench.model.state.value.query)
    }

    /** « Lancer la radio » plays from the screen's answer and asks nothing. */
    @Test
    fun theRadioPlaysFromTheScreenAndAsksNothing() = bench { bench ->
        bench.model.onQuery("patate")
        advanceUntilIdle()
        bench.model.launchRadio()
        advanceUntilIdle()
        val press = bench.player.presses.single()
        assertEquals(6, press.tracks.size)
        assertEquals("radio", press.kind)
        assertEquals("track:id-0", press.id)
        assertEquals("the core call is the plan, not a request", 1, bench.service.radioCalls)
    }

    /** A result tapped while the radio is asked keeps playing. */
    @Test
    fun aLateRadioNeverReplacesTheResultChosenSince() = bench { bench ->
        bench.model.onQuery("patate")
        advanceUntilIdle()
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        bench.service.radioGate = gate
        bench.model.launchRadio()
        advanceUntilIdle()
        assertTrue(bench.model.state.value.radioBusy)
        bench.player.play(emptyList(), "radio", "track:chosen")
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf("track:chosen"), bench.player.presses.map { it.id })
        assertTrue(bench.toasts.isEmpty())
    }

    /** A radio with nothing to play says so, and plays nothing. */
    @Test
    fun aRadioWithNothingToPlaySaysSo() = bench { bench ->
        bench.service.plan = SearchFixtures.emptyPlan()
        bench.model.onQuery("patate")
        advanceUntilIdle()
        bench.model.launchRadio()
        advanceUntilIdle()
        assertTrue(bench.player.presses.isEmpty())
        assertTrue(
            "the SPA's own sentence: ${bench.toasts}",
            bench.toasts.any { it.contains("n'a rien à jouer") },
        )
    }

    /** A second press in the same burst is one launch. */
    @Test
    fun twoPressesOfTheRadioAreOneLaunch() = bench { bench ->
        bench.model.onQuery("patate")
        advanceUntilIdle()
        bench.model.launchRadio()
        bench.model.launchRadio()
        advanceUntilIdle()
        assertEquals(1, bench.service.radioCalls)
        assertEquals(1, bench.player.presses.size)
    }

    /** The YouTube chip takes the video out of the list, and costs nothing. */
    @Test
    fun theYoutubeChipTakesTheVideoOutWithoutARequest() = bench { bench ->
        bench.model.onQuery("daft punk")
        advanceUntilIdle()
        val searches = bench.service.searches
        // What the device kept for the chip's "off" read: the catalogue's list.
        bench.service.kept["daft punk"] = emptyAnswer("daft punk")
        bench.model.toggleYoutube()
        advanceUntilIdle()
        assertFalse(bench.model.state.value.youtubeOn)
        assertEquals("no request", searches, bench.service.searches)
        assertEquals(0, bench.model.state.value.answer?.youtube)
    }

    /** The device's own terms: read at start, used, cleared. */
    @Test
    fun theRecentTermsComeFromTheDevice() = bench { bench ->
        bench.service.recents = mutableListOf("Air", "Daft Punk")
        bench.model.start(null)
        advanceUntilIdle()
        assertEquals(listOf("Air", "Daft Punk"), bench.model.state.value.recent)
        bench.model.useRecent("Air")
        advanceUntilIdle()
        assertEquals(1, bench.service.searches)
        assertEquals("Air", bench.service.terms.single())
        bench.model.clearRecent()
        // The chips go at once; the write itself runs on `io` (audit 17).
        assertTrue(bench.model.state.value.recent.isEmpty())
        advanceUntilIdle()
        assertTrue(bench.service.recents.isEmpty())
        assertTrue(bench.model.state.value.recent.isEmpty())
    }

    /**
     * A long press on ONE chip forgets that term alone: the chip goes at once,
     * the others keep their order, one write; « Annuler » puts the row back in
     * its order, one write. A chip that is not there writes nothing.
     */
    @Test
    fun oneRecentTermIsForgottenAndPutBack() = bench { bench ->
        bench.service.recents = mutableListOf("Justice", "Air", "Daft Punk")
        bench.model.start(null)
        advanceUntilIdle()

        bench.model.forgetRecent("Air")
        assertEquals("at once", listOf("Justice", "Daft Punk"), bench.model.state.value.recent)
        advanceUntilIdle()
        assertEquals(listOf("forget:Air"), bench.service.recentWrites)
        assertEquals(listOf("Justice", "Daft Punk"), bench.service.recents)

        bench.model.undoForgetRecent()
        assertEquals(listOf("Justice", "Air", "Daft Punk"), bench.model.state.value.recent)
        advanceUntilIdle()
        assertEquals(listOf("forget:Air", "keep:Justice,Air,Daft Punk"), bench.service.recentWrites)
        assertEquals(listOf("Justice", "Air", "Daft Punk"), bench.service.recents)

        // Undo once only, and nothing for a term no chip holds.
        bench.model.undoForgetRecent()
        bench.model.forgetRecent("Moderat")
        advanceUntilIdle()
        assertEquals(2, bench.service.recentWrites.size)
        assertEquals("no searches were spent", 0, bench.service.searches)
    }

    /** Leaving remembers what was really searched, and only that. */
    @Test
    fun leavingRemembersTheSearchedTerm() = bench { bench ->
        bench.model.onQuery("daft punk")
        advanceUntilIdle()
        bench.model.leave()
        advanceUntilIdle()
        assertEquals(listOf("daft punk"), bench.service.recents)
        assertEquals("« Récents » has it without a relaunch", listOf("daft punk"), bench.model.state.value.recent)

        // A word the box still holds but nobody searched is not remembered
        // (`Search.svelte#onDestroy`: `searchedFor === q`).
        bench.service.recents.clear()
        bench.model.onQuery("ka")
        bench.model.leave()
        advanceUntilIdle()
        assertTrue(bench.service.recents.isEmpty())
    }

    /** « Explorer » tapped again: the styles, the term kept in « Récents », no request. */
    @Test
    fun theTabTappedAgainGoesBackToTheStyles() = bench { bench ->
        bench.model.onQuery("daft punk")
        advanceUntilIdle()
        bench.model.chooseTab(SearchTab.Albums)
        val spent = bench.service.searches

        bench.model.home()
        advanceUntilIdle()
        val state = bench.model.state.value
        assertEquals("", state.query)
        assertNull(state.answer)
        assertFalse(state.loading)
        assertEquals(SearchTab.All, state.tab)
        assertEquals(SearchScope.LIBRARY, state.scope)
        assertEquals(listOf("daft punk"), state.recent)
        assertEquals(spent, bench.service.searches)
    }

    /** A deep link (or the shell's `q`) searches its term at once. */
    @Test
    fun aDeepLinkSearchesItsTerm() = bench { bench ->
        bench.model.start("daft punk")
        advanceUntilIdle()
        assertEquals("daft punk", bench.service.terms.single())
        assertEquals("daft punk", bench.model.state.value.query)
    }

    /**
     * `Search.svelte#canPodcastMode`: a member asks `/api/transcribe/status` ONCE
     * when the screen opens, and « Podcasts » is offered only when the server
     * holds a ready transcript or the device holds transcript pages. A failed
     * read offers nothing; an admin asks nothing and is always offered it.
     */
    @Test
    fun podcastsAreOfferedLikeTheWeb() = runTest {
        suspend fun opened(configure: FakeSearchService.() -> Unit): Pair<FakeSearchService, SearchModel> {
            val service = FakeSearchService().apply(configure)
            val model = SearchModel(
                service = service,
                player = FakeSearchPlayer(),
                scope = this,
                io = StandardTestDispatcher(testScheduler),
                toast = {},
            )
            model.start(null)
            advanceUntilIdle()
            return service to model
        }
        opened { readyCount = 0 }.let { (service, model) ->
            assertEquals(1, service.statusReads)
            assertFalse("nothing ready, nothing held", model.state.value.podcastMode)
        }
        opened { readyCount = 2 }.let { (service, model) ->
            assertEquals(1, service.statusReads)
            assertTrue(model.state.value.podcastMode)
        }
        opened { readyCount = 0; cachedPages = 4 }.let { (_, model) ->
            assertTrue("pages held are searchable offline", model.state.value.podcastMode)
        }
        opened { statusFailure = IllegalStateException("hors ligne") }.let { (service, model) ->
            assertEquals("one read, never retried in a storm", 1, service.statusReads)
            assertFalse(model.state.value.podcastMode)
        }
        opened { admin = true; readyCount = 0 }.let { (service, model) ->
            assertEquals("an admin asks nothing", 0, service.statusReads)
            assertTrue(model.state.value.podcastMode)
        }
    }

    /**
     * `$transcribeStatus.state === "idle"`: once per session. A term handed over
     * later (a link, the assistant) starts the screen again and asks nothing more
     * (contract `search/member-explorer-twice`).
     */
    @Test
    fun aMemberAsksForTheTranscriptsStatusOncePerSession() = runTest {
        val service = FakeSearchService().apply { readyCount = 2 }
        val model = SearchModel(
            service = service,
            player = FakeSearchPlayer(),
            scope = this,
            io = StandardTestDispatcher(testScheduler),
            toast = {},
        )
        model.start(null)
        advanceUntilIdle()
        model.start("daft punk")
        advanceUntilIdle()
        assertEquals(1, service.statusReads)
        assertTrue(model.state.value.podcastMode)
    }

    /** A scope left on « Podcasts » that the status withdraws goes back to the library. */
    @Test
    fun aWithdrawnPodcastsScopeFallsBackToTheLibrary() = runTest {
        val service = FakeSearchService().apply { readyCount = 0 }
        val model = SearchModel(
            service = service,
            player = FakeSearchPlayer(),
            scope = this,
            io = StandardTestDispatcher(testScheduler),
            toast = {},
        )
        model.chooseScope(SearchScope.PODCASTS)
        model.start(null)
        advanceUntilIdle()
        assertEquals(SearchScope.LIBRARY, model.state.value.scope)
    }

    /** A refused launch is a toast, never a dead button. */
    @Test
    fun aRefusedLaunchIsAToast() = bench { bench ->
        bench.service.plan = SearchFixtures.emptyPlan()
        bench.model.onQuery("patate")
        advanceUntilIdle()
        bench.model.launchRadio()
        advanceUntilIdle()
        assertFalse(bench.model.state.value.radioBusy)
        assertTrue(bench.toasts.isNotEmpty())
    }

    /** An `io` that knows whether a call runs inside it. */
    private class IoProbe(private val delegate: kotlinx.coroutines.CoroutineDispatcher) :
        kotlinx.coroutines.CoroutineDispatcher() {
        override fun isDispatchNeeded(context: kotlin.coroutines.CoroutineContext): Boolean = true

        override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
            delegate.dispatch(context, Runnable {
                inside.set(true)
                try {
                    block.run()
                } finally {
                    inside.set(false)
                }
            })
        }

        companion object {
            val inside: ThreadLocal<Boolean> = ThreadLocal.withInitial { false }
        }
    }

    /** The device-term calls (the core's SQLite kv), each noted on or off `io`. */
    private class ProbedTerms(val inner: FakeSearchService = FakeSearchService()) : SearchService by inner {
        val offIo = mutableListOf<String>()
        var onIo = 0

        private fun note(what: String) {
            if (IoProbe.inside.get()) onIo++ else offIo += what
        }

        override fun recentSearches(): List<String> {
            note("recentSearches")
            return inner.recentSearches()
        }

        override fun noteSearch(term: String) {
            note("noteSearch")
            inner.noteSearch(term)
        }

        override fun clearRecentSearches() {
            note("clearRecentSearches")
            inner.clearRecentSearches()
        }

        override fun isAdmin(): Boolean {
            note("isAdmin")
            return inner.isAdmin()
        }

        override fun sources(): List<SearchSource> {
            note("sources")
            return inner.sources()
        }
    }

    /**
     * Audit 17: building the model, `start`, Enter, leaving and « Effacer » touch
     * the device's terms (a SQLite read or write in the core) on `io`, never on
     * the caller's (main) thread — and in call order, so a read started before
     * « Effacer » never brings the chips back. Measured on the old code: 8 calls
     * on the caller's thread (recentSearches at construction, recentSearches +
     * isAdmin + sources in start, noteSearch + recentSearches on Enter,
     * noteSearch on leave, clearRecentSearches), 0 on io; here 0 on the caller's
     * thread and 8 on io (construction no longer reads at all; leaving reads
     * the terms again).
     */
    @Test
    fun theDeviceTermsAreReadAndWrittenOnIo() = runTest {
        val service = ProbedTerms()
        service.inner.recents = mutableListOf("Air", "Daft Punk")
        val model = SearchModel(
            service = service,
            player = FakeSearchPlayer(),
            scope = this,
            io = IoProbe(StandardTestDispatcher(testScheduler)),
            toast = {},
        )
        assertEquals("building the model reads nothing", emptyList<String>(), service.offIo)

        model.start(null)
        assertEquals(emptyList<String>(), service.offIo)
        advanceUntilIdle()
        assertEquals(listOf("Air", "Daft Punk"), model.state.value.recent)

        model.onQuery("daft punk")
        model.submit()
        advanceUntilIdle()
        // The fake folds case like the core: « Daft Punk » becomes the new term.
        assertEquals(listOf("daft punk", "Air"), model.state.value.recent)

        model.leave()
        model.clearRecent()
        assertTrue("the chips go at once", model.state.value.recent.isEmpty())
        advanceUntilIdle()
        assertTrue(service.inner.recents.isEmpty())
        assertTrue(model.state.value.recent.isEmpty())
        assertEquals(emptyList<String>(), service.offIo)
        // 8 term reads and writes, plus the two answers' « may this account see
        // the shows? » (a member: asked again per answer, on io — it was read on
        // the main thread before: `[isAdmin, isAdmin]` off io).
        assertEquals(10, service.onIo)
    }
}
