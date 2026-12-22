package fr.neezer.mobile.feature.podcasts

import fr.neezer.mobile.bridge.NzForeground
import kotlinx.coroutines.ExperimentalCoroutinesApi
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

/**
 * The episode panel's rules (lot MB13): the transcript's pages, a search that
 * falls back to the pages held when the link is dead, and the pure chapter
 * helpers the card and the list share.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TranscriptModelTest {
    @Test
    fun `a page is read once, then the next one is one more request`() = runTest {
        val service = FakePodcastService()
        val model = TranscriptModel(service, this, pageSize = 200)

        model.open("ep-0", "ready")
        runCurrent()

        val state = model.state.value
        assertEquals("ready", state.status)
        assertEquals(200, state.segments.size)
        assertEquals(240, state.total)
        assertEquals(1, state.page)
        assertEquals(2, state.pages)
        assertEquals("the copy was asked first", 1, service.count("cachedTranscript"))
        assertEquals("then the page", 1, service.count("transcript:ep-0:0:"))

        model.next()
        runCurrent()
        assertEquals("the tail of 240 lines", 40, model.state.value.segments.size)
        assertEquals(2, model.state.value.page)
        assertEquals(1, service.count("transcript:ep-0:200:"))
    }

    @Test
    fun `a search offline falls back to the pages held`() = runTest {
        val service = FakePodcastService()
        service.failTranscript = java.io.IOException("le téléphone est hors ligne")
        service.localSearchAnswer = listOf(
            uniffi.nz_ffi.TranscriptSegmentData(start = 180.0, end = 195.0, text = "…la maison…"),
        )
        val model = TranscriptModel(service, this)

        model.search("maison")
        advanceUntilIdle() // past the search debounce

        val state = model.state.value
        assertEquals(1, state.hits.size)
        assertTrue(state.searchLocal)
        assertNull("no cause to show: the pages held answered", state.searchFailure)
    }

    @Test
    fun `a search the device cannot answer names its cause`() = runTest {
        val service = FakePodcastService()
        service.failTranscript = java.io.IOException("le téléphone est hors ligne")
        val model = TranscriptModel(service, this)

        model.search("maison")
        advanceUntilIdle() // past the search debounce

        assertNotNull(model.state.value.searchFailure)
        assertTrue(model.state.value.hits.isEmpty())
    }

    @Test
    fun `one character searches nothing`() = runTest {
        val service = FakePodcastService()
        val model = TranscriptModel(service, this)
        service.calls.clear()

        model.search("m")
        runCurrent()

        assertEquals("a search needs two characters", 0, service.count("transcript"))
        assertFalse(model.state.value.searching2.not())
    }

    /**
     * MOBILEKT07-09: the card's status moves (the show model started, stopped or
     * finished the job); `open` on the same episode used to ignore it.
     */
    @Test
    fun `the panel follows the status the card now carries`() = runTest {
        val service = FakePodcastService()
        val model = TranscriptModel(service, backgroundScope)

        model.open("ep-0", "queued")
        runCurrent()
        assertEquals("queued", model.state.value.status)
        assertFalse(model.state.value.hasText)

        model.open("ep-0", "ready")
        runCurrent()
        assertEquals("ready", model.state.value.status)
        assertEquals("the text loads once it is ready", 200, model.state.value.segments.size)
        assertEquals(1, service.count("transcript:ep-0:0:"))
    }

    /** The 10 s poll is armed for an active job, and a ready answer loads the text. */
    @Test
    fun `an active job is polled and its text loads when it is ready`() = runTest {
        val service = FakePodcastService()
        service.transcripts["ep-0"] = transcriptPage("ep-0", 0, 200).copy(status = "running", segments = emptyList(), total = 0u)
        val model = TranscriptModel(service, backgroundScope)

        model.open("ep-0", "running")
        runCurrent()
        assertEquals("running", model.state.value.status)
        assertFalse(model.state.value.hasText)

        service.transcripts["ep-0"] = transcriptPage("ep-0", 0, 200)
        advanceTimeBy(TranscriptModel.TRANSCRIPT_POLL_MS + 1)
        runCurrent()
        assertEquals("ready", model.state.value.status)
        assertTrue(model.state.value.hasText)
    }

    /** MOBILEKT07-10: six keystrokes, one request, for the final term. */
    @Test
    fun `typing waits for a pause and sends one request`() = runTest {
        val service = FakePodcastService()
        val model = TranscriptModel(service, backgroundScope)
        model.open("ep-0", "ready")
        runCurrent()
        service.calls.clear()

        "bonjou".indices.forEach { i ->
            model.search("bonjou".substring(0, i + 1))
            advanceTimeBy(50)
        }
        advanceTimeBy(TranscriptModel.SEARCH_DELAY_MS + 1)
        runCurrent()

        assertEquals("one request for six keystrokes", 1, service.calls.count { it.startsWith("transcript:ep-0:-1:b") })
        // `?limit=100&q=` and no `offset` (`runSearch`); the old model sent `offset=0`.
        assertEquals(1, service.calls.count { it == "transcript:ep-0:-1:bonjou|at=-" })
    }

    /** `onSearchKey`: the magnifier does not wait for the pause, and never asks the same term twice. */
    @Test
    fun `the keyboard's key searches at once and once`() = runTest {
        val service = FakePodcastService()
        val model = TranscriptModel(service, backgroundScope)
        model.open("ep-0", "ready")
        runCurrent()
        service.calls.clear()

        model.search("bonjour")
        model.submitSearch()
        runCurrent()
        assertEquals("no pause", 1, service.count("transcript:ep-0:-1:bonjour"))
        model.submitSearch()
        advanceTimeBy(TranscriptModel.SEARCH_DELAY_MS + 1)
        runCurrent()
        assertEquals("already answered", 1, service.count("transcript:ep-0:-1:bonjour"))
    }

    /**
     * `openPanel` on a card that says `none`: NO request (the old model asked
     * the server for a page the card said did not exist, row 30); with a copy
     * kept on the device, its page is painted and re-read by its offset.
     */
    @Test
    fun `a card without a transcript asks nothing`() = runTest {
        val service = FakePodcastService()
        val model = TranscriptModel(service, backgroundScope)
        model.open("ep-5", "none")
        runCurrent()
        assertEquals("no request", 0, service.count("transcript:"))
        assertFalse(model.state.value.loading)

        val kept = FakePodcastService()
        kept.cachedTranscriptAnswer = transcriptPage("ep-6", 200, 200)
        val other = TranscriptModel(kept, backgroundScope)
        other.open("ep-6", "none")
        runCurrent()
        assertEquals("the kept page, re-read by its offset", 1, kept.count("transcript:ep-6:200:|at=-"))
    }

    /**
     * `initialTarget`: the episode playing opens on the page of its playhead,
     * `?limit=200&at=<s>` — `at` alone, never beside an `offset` (row 32).
     */
    @Test
    fun `the episode playing opens on the page of its playhead`() = runTest {
        val service = FakePodcastService()
        val model = TranscriptModel(service, backgroundScope)
        model.open("ep-0", "ready", 3_010.0)
        runCurrent()
        assertEquals(listOf("transcript:ep-0:-1:|at=3010.0"), service.calls.filter { it.startsWith("transcript:") })

        val idle = FakePodcastService()
        TranscriptModel(idle, backgroundScope).open("ep-0", "ready", null)
        runCurrent()
        assertEquals(listOf("transcript:ep-0:0:|at=-"), idle.calls.filter { it.startsWith("transcript:") })
    }

    /**
     * `pageTurnAt` while listening: the voice past the page's last line (+2 s)
     * turns the page with ONE `at=` read, and only once for that page (row 32).
     */
    @Test
    fun `the page turns with the voice once`() = runTest {
        val service = FakePodcastService()
        val model = TranscriptModel(service, backgroundScope)
        model.open("ep-0", "ready")
        runCurrent()
        service.calls.clear()

        model.followVoice(1_500.0)
        runCurrent()
        assertEquals("inside the page: nothing", 0, service.count("transcript:"))

        // The fake answers the page by offset: the turn lands on page 1 again,
        // so the second report is the "once per page" rule at work.
        model.followVoice(3_010.0)
        runCurrent()
        model.followVoice(3_011.0)
        runCurrent()
        assertEquals(listOf("transcript:ep-0:-1:|at=3010.0"), service.calls.filter { it.startsWith("transcript:") })
    }

    /**
     * `goPage` while it plays: the page asked stays (old: the next second's tick
     * brought the voice's page back, two loads a press) until « Revenir à la lecture ».
     */
    @Test
    fun `another page stays while the episode plays until it is rejoined`() = runTest {
        val service = FakePodcastService()
        val model = TranscriptModel(service, backgroundScope)
        model.open("ep-0", "ready")
        runCurrent()
        model.followVoice(100.0)
        service.calls.clear()

        model.next()
        runCurrent()
        repeat(5) {
            model.followVoice(101.0 + it)
            runCurrent()
        }
        assertEquals(listOf("transcript:ep-0:200:|at=-"), service.calls.filter { it.startsWith("transcript:") })
        assertEquals(2, model.state.value.page)
        assertFalse(model.state.value.follow)

        // Paused: no tick comes, the button alone brings the voice's page.
        model.rejoin()
        runCurrent()
        assertEquals(1, service.count("transcript:ep-0:-1:|at=105.0"))
        assertEquals(1, model.state.value.page)
        assertTrue(model.state.value.follow)
    }

    /** `if (isCurrent) follow = false`: browsing an episode not playing changes nothing. */
    @Test
    fun `another page of an episode not playing keeps following`() = runTest {
        val service = FakePodcastService()
        val model = TranscriptModel(service, backgroundScope)
        model.open("ep-0", "ready")
        runCurrent()
        model.followVoice(null)
        model.next()
        // `if (loading) return`: a second press while it loads asks nothing.
        model.next()
        runCurrent()
        assertTrue(model.state.value.follow)
        assertEquals(1, service.count("transcript:ep-0:200:"))
    }

    /** The voice left the page while it was loading, then paused: the page still turns. */
    @Test
    fun `a page that lands behind the voice turns by itself`() = runTest {
        val service = FakePodcastService()
        val model = TranscriptModel(service, backgroundScope)
        model.open("ep-0", "ready")
        model.followVoice(3_010.0)
        runCurrent()
        assertEquals(1, service.count("transcript:ep-0:-1:|at=3010.0"))
    }

    /**
     * `poll` (row 33): a job still running whose text has started (`done_ms`)
     * shows its first lines at the next poll, not « en cours » alone.
     */
    @Test
    fun `a running job with text started shows its first lines`() = runTest {
        val service = FakePodcastService()
        val running = transcriptPage("ep-2", 0, 200).copy(status = "running", segments = emptyList(), total = 0u, doneMs = 0uL)
        service.transcripts["ep-2"] = running
        val model = TranscriptModel(service, backgroundScope)
        model.open("ep-2", "running")
        runCurrent()
        assertFalse(model.state.value.hasText)
        service.calls.clear()

        service.transcripts["ep-2"] = transcriptPage("ep-2", 0, 200).copy(status = "running")
        advanceTimeBy(TranscriptModel.TRANSCRIPT_POLL_MS + 1)
        runCurrent()
        assertEquals("the status, then the first page", 2, service.count("transcript:ep-2:0:"))
        assertTrue(model.state.value.hasText)
    }

    @Test
    fun `pageTurnAt is the web's`() {
        val page = transcriptPage("ep-0", 0, 200).segments
        assertNull("inside the page", pageTurnAt(page, 0, 240, 1_000.0))
        assertNull("inside the slack", pageTurnAt(page, 0, 240, 3_001.5))
        assertEquals(3_003.0, pageTurnAt(page, 0, 240, 3_003.0)!!, 0.0)
        assertNull("nothing after the last page", pageTurnAt(page, 0, 200, 3_003.0))
        val tail = transcriptPage("ep-0", 200, 200).segments
        assertEquals("a seek back", 10.0, pageTurnAt(tail, 200, 240, 10.0)!!, 0.0)
        assertNull("the first page has nothing before it", pageTurnAt(page, 0, 240, -10.0))
    }

    /** Row 33 (`TranscriptPanel.svelte:434`): the panel's poll skips the background. */
    @Test
    fun `the panel polls nothing in the background and reads at once on return`() = runTest {
        val service = FakePodcastService()
        // No text started: the poll's own read, not the page load it would trigger.
        service.transcripts["ep-0"] = transcriptPage("ep-0", 0, 200)
            .copy(status = "running", segments = emptyList(), total = 0u, doneMs = 0uL)
        val model = TranscriptModel(service, backgroundScope)
        model.open("ep-0", "running")
        runCurrent()
        service.calls.clear()
        try {
            NzForeground.report(false)
            advanceTimeBy(10 * 60_000L)
            runCurrent()
            assertEquals("ten minutes away (old: 60)", 0, service.count("transcript:"))
            NzForeground.report(true)
            runCurrent()
            assertEquals("one read at once", 1, service.count("transcript:"))
        } finally {
            NzForeground.report(true)
        }
    }
}

/** The pure chapter arithmetic the card, the list and the ticks share. */
class ChapterHelpersTest {
    @Test
    fun `the current chapter is the last one that started, inside its own span`() {
        val cards = chaptersOf("ep-0").chapters
        assertEquals(0, chapterAt(cards, 30.0)?.first)
        assertEquals(1, chapterAt(cards, 900.0)?.first)
        assertEquals(1, chapterAt(cards, 1_799.0)?.first)
        // The third chapter declares no end: it runs to the file's end.
        assertEquals(2, chapterAt(cards, 3_000.0)?.first)
        // A chapter with an end stops being current past it.
        val ended = listOf(
            uniffi.nz_ffi.ChapterData(index = 0u, start = 0u, end = 10u, title = "", label = "Chapitre 1"),
        )
        assertEquals(null, chapterAt(ended, 11.0))
    }

    @Test
    fun `the next chapter is the first one that starts later`() {
        val cards = chaptersOf("ep-0").chapters
        assertEquals(1, nextChapter(cards, 30.0)?.first)
        assertEquals(2, nextChapter(cards, 1_000.0)?.first)
        assertEquals(null, nextChapter(cards, 3_000.0))
    }

    @Test
    fun `the playing transcript line is the last one that started`() {
        val segments = transcriptPage("ep-0", 0, 200).segments
        assertEquals(0, indexAt(segments, 0.0))
        assertEquals(1, indexAt(segments, 15.0))
        assertEquals(10, indexAt(segments, 150.0))
        assertEquals(-1, indexAt(segments, -5.0))
    }

    /**
     * The labels the panel writes with KOTLIN alone. The ones that come from the
     * core (`reasonText`, `batchOptions`, `pageInfo`, a language's name) are
     * proven by `nz-core`'s own tests — they are Rust's ports of
     * `transcript.js` and reach this screen through `nzPodcast*`; a JVM test
     * holds no `.so` to ask.
     */
    @Test
    fun `the labels the panel writes`() {
        assertEquals("12:05", PodcastsCopy.duration(725))
        assertEquals("1:02:05", PodcastsCopy.duration(3_725))
        assertEquals("1:00", PodcastsCopy.duration(60))
        assertEquals("3 épisodes", PodcastsCopy.episodeCount(3))
        assertEquals("1 épisode", PodcastsCopy.episodeCount(1))
        assertEquals("7 passages", PodcastsCopy.hitCount(7))
        assertEquals("1 passage", PodcastsCopy.hitCount(1))
        assertEquals("Aucun passage pour « x » dans cette émission.", PodcastsCopy.noHit("x"))
        assertTrue(PodcastsCopy.archiveQueued(17).contains("17"))
        assertTrue(PodcastsCopy.transcribeSkipped(2, null).startsWith("2 ignorés"))
        assertFalse(PodcastsCopy.STALE.contains("·").not())
    }
}
