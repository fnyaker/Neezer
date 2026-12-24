package fr.neezer.mobile.feature.podcasts

import fr.neezer.mobile.bridge.NzForeground
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The show page's rules, measured (lot MB13).
 *
 * The acceptance's two rows are here: **a show of 2 000 episodes pages by
 * cursor** (50 rows a page, one request a page, the window costing none) and
 * **an episode resumes at its position** (read from the device's map, which is
 * what makes it work offline), plus the optimistic writes: the archive switch,
 * the transcription switches, the markers.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ShowModelTest {
    @Test
    fun `the cached page paints first and the fresh one replaces it`() = runTest {
        val service = FakePodcastService()
        service.cachedShowAnswer = page("show-1", loaded = 50, next = "offset:50")
        service.pages = mutableListOf(page("show-1", loaded = 50, next = "offset:50"))
        val model = ShowModel(service, FakePodcastsPlayer(), this, io = testIo(), writes = this)

        model.load("show-1")
        runCurrent()

        val state = model.state.value
        assertFalse(state.loading)
        assertEquals(50, state.loaded)
        assertEquals("offset:50", state.next)
        assertEquals("the copy, no request", 1, service.count("cachedShow"))
        assertEquals("then the page (and its markers)", 1, service.count("show:"))
    }

    /**
     * A passage tapped in Rechercher opens its episode's panel on the transcript,
     * even when the episode is far below the drawn window (a disk read, no
     * request); one the device does not hold says so instead of an empty panel.
     */
    @Test
    fun `a requested episode opens its panel on the transcript`() = runTest {
        val service = FakePodcastService()
        service.pages = mutableListOf(page("show-1", loaded = 50, next = "offset:50"))
        service.cardsByIndex = (0 until 50).associateWith { index -> episode("ep-%05d".format(index)) }.toMutableMap()
        val model = ShowModel(service, FakePodcastsPlayer(), this, io = testIo(), writes = this)
        model.load("show-1")
        runCurrent()
        service.calls.clear()

        model.openRequested("ep-00042")
        runCurrent()
        val state = model.state.value
        assertEquals("ep-00042", state.sheet)
        assertEquals("ep-00042", state.sheetCard?.id)
        assertTrue(state.sheetTranscript)
        assertEquals("no request for the card", 0, service.count("show:"))

        model.closeSheet()
        assertNull(model.state.value.sheetCard)
        assertFalse(model.state.value.sheetTranscript)

        model.openRequested("ep-absent")
        runCurrent()
        assertNull(model.state.value.sheet)
        assertEquals("Épisode absent des épisodes chargés", model.state.value.message)
    }

    @Test
    fun `a window asks for its cards and never for the network`() = runTest {
        val service = FakePodcastService()
        service.pages = mutableListOf(page("show-1", loaded = 50, next = "offset:50"))
        service.cardsByIndex = (0 until 50).associateWith { index ->
            episode("ep-%05d".format(index), published = 1_794_960_000L - index * 3_600L)
        }.toMutableMap()
        val model = ShowModel(service, FakePodcastsPlayer(), this, io = testIo(), writes = this)
        model.load("show-1")
        runCurrent()
        service.calls.clear()

        model.onVisible(0, 11, scrolling = false)
        runCurrent()

        assertEquals("the rows about to be drawn", 12, model.state.value.cards.size)
        assertEquals("one call for the window", 1, service.count("cards:"))
        assertEquals("no request for rows already held", 0, service.count("show:"))
        assertEquals("the end of the list is far away", 0, service.count("showMore"))
    }

    /**
     * « Marquer comme écouté » then « non écouté » from an episode's menu: the
     * row says « Terminé » in the same frame, then loses it, and each is ONE
     * call to the player (its mirror and the server), with the episode's
     * length. No request of the screen's own.
     */
    @Test
    fun `an episode is marked heard then unheard from its menu`() = runTest {
        val service = FakePodcastService()
        service.pages = mutableListOf(page("show-1", loaded = 50, next = "offset:50"))
        service.cardsByIndex = (0 until 50).associateWith { index ->
            episode("ep-%05d".format(index), position = if (index == 3) resumeAt(600) else null)
        }.toMutableMap()
        val player = FakePodcastsPlayer()
        val model = ShowModel(service, player, this, io = testIo(), writes = this)
        model.load("show-1")
        runCurrent()
        model.onVisible(0, 11, scrolling = false)
        runCurrent()
        service.calls.clear()

        model.markHeard("ep-00003", heard = true)
        val heard = model.state.value.cards.values.first { it.id == "ep-00003" }.position
        assertEquals(true, heard?.finished)
        assertEquals(3_600u, heard?.seconds)
        assertEquals(listOf("mark:ep-00003:true:3600.0"), player.commands)

        model.markHeard("ep-00003", heard = false)
        assertNull(model.state.value.cards.values.first { it.id == "ep-00003" }.position)
        assertEquals("mark:ep-00003:false:3600.0", player.commands.last())
        assertEquals("the player writes; the screen asks nothing", 0, service.calls.size)

        model.markHeard("not-on-screen", heard = true)
        assertEquals("an episode the page does not hold is left alone", 2, player.commands.size)
    }

    @Test
    fun `reaching the end asks the next cursor, fifty rows at a time`() = runTest {
        val service = FakePodcastService()
        service.pages = mutableListOf(
            page("show-1", loaded = 50, next = "offset:50"),
            page("show-1", loaded = 100, next = "offset:100"),
        )
        val model = ShowModel(service, FakePodcastsPlayer(), this, io = testIo(), writes = this)
        model.load("show-1")
        runCurrent()
        service.calls.clear()

        model.onVisible(40, 49, scrolling = false)
        runCurrent()

        assertEquals("one request for the next page", 1, service.count("showMore"))
        assertEquals(100, model.state.value.loaded)
        assertEquals("offset:100", model.state.value.next)
    }

    @Test
    fun `a page that fails keeps the list and names its cause`() = runTest {
        val service = ShowModelService(page("show-1", loaded = 50, next = "offset:50"))
        val model = ShowModel(service, FakePodcastsPlayer(), this, io = testIo(), writes = this)
        model.load("show-1")
        runCurrent()

        model.loadMore()
        runCurrent()
        assertEquals("the rows already read stay", 50, model.state.value.loaded)
        assertNotNull(model.state.value.moreFailure)
        assertFalse(model.state.value.loadingMore)
    }

    @Test
    fun `the archive switch moves first and comes back on a refusal`() = runTest {
        val service = FakePodcastService()
        service.shows = listOf(show("show-1", "Les Histoires", episodes = 2_000))
        service.pages = mutableListOf(page("show-1", loaded = 50, next = null))
        val model = ShowModel(service, FakePodcastsPlayer(), this, io = testIo(), writes = this)
        model.load("show-1")
        runCurrent()

        service.failArchive = java.io.IOException("refus du serveur")
        model.toggleAuto()
        runCurrent()
        assertFalse("a refusal puts the switch back", model.state.value.show?.autoArchive ?: true)
        assertNotNull(model.state.value.message)

        service.failArchive = null
        model.toggleAuto()
        runCurrent()
        assertTrue(model.state.value.show?.autoArchive == true)
        assertNotNull("what it queued is said out loud", model.state.value.message)
        assertTrue(model.state.value.message!!.contains("17"))
    }

    @Test
    fun `the transcription switch says what it queued and what it skipped`() = runTest {
        val service = FakePodcastService()
        service.pages = mutableListOf(page("show-1", loaded = 50, next = null))
        val model = ShowModel(service, FakePodcastsPlayer(), this, io = testIo(), writes = this)
        model.load("show-1")
        runCurrent()

        model.setBacklog("recent")
        model.toggleShowTranscribe()
        runCurrent()

        assertTrue(
            "the catch-up mode travels with the switch: ${service.calls}",
            service.calls.any { it.startsWith("setShowTranscribe:auto=true,backlog=recent") },
        )
        assertTrue("what it queued", model.state.value.message!!.contains("12"))
        assertTrue(model.state.value.show?.autoTranscribe == true)
    }

    @Test
    fun `a refused language puts the previous one back`() = runTest {
        val service = FakePodcastService()
        service.pages = mutableListOf(page("show-1", loaded = 50, next = null))
        val model = ShowModel(service, FakePodcastsPlayer(), this, io = testIo(), writes = this)
        model.load("show-1")
        runCurrent()

        service.failTranscribeToggle = java.io.IOException("refus du serveur")
        model.setLanguage("fr")
        runCurrent()
        assertEquals("auto", model.state.value.show?.transcribeLanguage)
        assertNotNull(model.state.value.message)
    }

    @Test
    fun `chapters are read once and kept when the link dies`() = runTest {
        val service = FakePodcastService()
        service.pages = mutableListOf(page("show-1", loaded = 50, next = null))
        service.cardsByIndex = mutableMapOf(0 to episode("ep-0", chapters = 3))
        val model = ShowModel(service, FakePodcastsPlayer(), this, io = testIo(), writes = this)
        model.load("show-1")
        runCurrent()
        model.onVisible(0, 11, scrolling = false)
        runCurrent()

        service.failChapters = java.io.IOException("le téléphone est hors ligne")
        model.loadChapters("ep-0")
        runCurrent()
        assertNotNull("the failure is named", model.state.value.chapterFailure["ep-0"])
        assertNull("no chapter is invented", model.state.value.chapters["ep-0"])
        assertTrue("nothing left in flight", model.state.value.chapterBusy.isEmpty())
    }

    @Test
    fun `a marker appears at once and disappears if the server refuses`() = runTest {
        val service = FakePodcastService()
        service.pages = mutableListOf(page("show-1", loaded = 50, next = null))
        service.cardsByIndex = mutableMapOf(0 to episode("ep-0", chapters = 3))
        val model = ShowModel(service, FakePodcastsPlayer(), this, io = testIo(), writes = this)
        model.load("show-1")
        runCurrent()
        model.onVisible(0, 11, scrolling = false)
        runCurrent()

        model.addMarker("ep-0", 600.0)
        runCurrent()
        assertEquals(1, model.state.value.markers["ep-0"]?.size ?: 0)
        assertEquals(600_000, model.state.value.markers["ep-0"]!!.first().positionMs.toInt())

        val marker = model.state.value.markers["ep-0"]!!.first()
        service.failRemoveMarker = java.io.IOException("refus du serveur")
        model.removeMarker(marker)
        runCurrent()
        assertEquals(
            "a refused delete puts the chip back",
            1,
            model.state.value.markers["ep-0"]?.size ?: 0,
        )
        assertNotNull(model.state.value.message)
    }

    /**
     * MOBILEKT07-08: the row draws the CARD's markers. A refused delete puts the chip
     * back on the card too, and removing one chip of a card the marker map holds
     * nothing for keeps the others.
     */
    @Test
    fun `a refused marker delete restores the card and never wipes its other chips`() = runTest {
        val service = FakePodcastService()
        service.pages = mutableListOf(page("show-1", loaded = 50, next = null))
        val first = marker("m1", "ep-0", 1_000)
        val second = marker("m2", "ep-0", 2_000)
        service.cardsByIndex = mutableMapOf(0 to episode("ep-0", markers = listOf(first, second)))
        val model = ShowModel(service, FakePodcastsPlayer(), this, io = testIo(), writes = this)
        model.load("show-1")
        runCurrent()
        model.onVisible(0, 11, scrolling = false)
        runCurrent()

        service.failRemoveMarker = java.io.IOException("refus du serveur")
        model.removeMarker(first)
        assertEquals(
            "the other chip stays while the request is on its way",
            listOf("m2"),
            model.state.value.cards.values.first { it.id == "ep-0" }.markers.map { it.id },
        )
        runCurrent()
        assertEquals(
            listOf("m1", "m2"),
            model.state.value.cards.values.first { it.id == "ep-0" }.markers.map { it.id },
        )
        assertEquals(listOf("m1", "m2"), model.state.value.markers["ep-0"]?.map { it.id })
    }

    @Test
    fun `a tap queues the loaded page at the tapped index`() = runTest {
        val service = FakePodcastService()
        service.pages = mutableListOf(page("show-1", loaded = 50, next = null))
        service.cardsByIndex = (0 until 50).associateWith { episode("ep-%05d".format(it)) }
            .toMutableMap()
        val player = FakePodcastsPlayer()
        val model = ShowModel(service, player, this, io = testIo(), writes = this)
        model.load("show-1")
        runCurrent()
        model.onVisible(0, 11, scrolling = false)
        runCurrent()

        model.play(3)
        runCurrent()

        assertEquals(3, player.playedStart)
        assertEquals("the queue knows the show it came from", "show-1", player.playedContext)
        assertEquals("the loaded page becomes the queue", 50, player.played.size)
        assertEquals("ep-00003", player.played[3].key)
    }

    /**
     * « Lire » picks the show up where the person left it, also far below the rows
     * on screen, and says « Reprendre » then. Old: always the newest episode.
     */
    @Test
    fun `the show starts where the person left it`() = runTest {
        val service = FakePodcastService()
        service.pages = mutableListOf(page("show-1", loaded = 50, next = null))
        service.cardsByIndex = (0 until 50).associateWith { episode("ep-%05d".format(it)) }
            .toMutableMap()
        service.startAnswer = uniffi.nz_ffi.ShowStartData(index = 37u, resumes = true)
        val player = FakePodcastsPlayer()
        val model = ShowModel(service, player, this, io = testIo(), writes = this)
        model.load("show-1")
        runCurrent()
        assertTrue("the button says it resumes", model.state.value.resumes)

        model.playAll()
        runCurrent()
        assertEquals(37, player.playedStart)
        assertEquals(50, player.played.size)
        assertEquals("show-1", player.playedContext)

        // Heard to the end since: the button follows.
        service.startAnswer = uniffi.nz_ffi.ShowStartData(index = 0u, resumes = false)
        model.refreshStart()
        runCurrent()
        assertFalse(model.state.value.resumes)
    }

    @Test
    fun `tapping the playing episode toggles instead of restarting`() = runTest {
        val service = FakePodcastService()
        service.pages = mutableListOf(page("show-1", loaded = 50, next = null))
        service.cardsByIndex = mutableMapOf(0 to episode("ep-0"))
        val player = FakePodcastsPlayer()
        val snapshot = player.snapshotAnswer
        val model = ShowModel(service, player, this, io = testIo(), writes = this)
        model.load("show-1")
        runCurrent()
        model.onVisible(0, 11, scrolling = false)
        runCurrent()

        // The player says it is on ep-0 already.
        player.snapshotAnswer = playingSnapshot("ep-0")
        model.play(0)
        runCurrent()
        assertEquals(listOf("toggle"), player.commands)
        assertNull(snapshot)
    }

    @Test
    fun `the search needs two characters and names its failure`() = runTest {
        val service = FakePodcastService()
        service.pages = mutableListOf(page("show-1", loaded = 50, next = null))
        val model = ShowModel(service, FakePodcastsPlayer(), this, debounceMs = 0, io = testIo(), writes = this)
        model.load("show-1")
        runCurrent()
        service.calls.clear()

        model.setSearchQuery("l")
        runCurrent()
        assertEquals(0, service.count("showSearch"))

        service.failSearch = java.io.IOException("délai dépassé")
        model.setSearchQuery("maison")
        runCurrent()
        assertNotNull(model.state.value.searchFailure)
        assertFalse(model.state.value.searchBusy)
    }

    @Test
    fun `a resume position is read from the device, not the network`() = runTest {
        val service = FakePodcastService()
        service.pages = mutableListOf(page("show-1", loaded = 50, next = null))
        service.cardsByIndex = mutableMapOf(
            0 to episode("ep-0", position = resumeAt(1_200)),
        )
        val model = ShowModel(service, FakePodcastsPlayer(), this, io = testIo(), writes = this)
        model.load("show-1")
        runCurrent()
        service.calls.clear()
        model.onVisible(0, 11, scrolling = false)
        runCurrent()

        val card = model.state.value.cards[0]
        assertEquals(1_200, card?.position?.seconds?.toInt())
        assertEquals("Reprendre · il reste 40:00", PodcastsCopy.episodeLine(card!!))
        assertEquals("one call, zero requests", 1, service.count("cards:"))
        assertEquals(0, service.count("show:"))
    }

    /**
     * The SPA decides from the settings' own refusal (`supported = !(404 ||
     * 403)`): a 404 hides the card, and nothing more is asked (the old model
     * probed `OPTIONS /api/transcribe/status` on top, row 45); any other
     * failure keeps the card and names its cause.
     */
    @Test
    fun `the transcription card hides itself when the server has no route`() = runTest {
        val service = FakePodcastService()
        service.failTranscribeSettings = uniffi.nz_ffi.NzException.Server(404u, "introuvable")
        val model = ShowModel(
            service, FakePodcastsPlayer(), this, io = testIo(), writes = this,
            settingsMemo = TranscribeSettingsMemo { null },
        )
        model.load("show-1")
        runCurrent()

        assertFalse("an older server hides the card (rule 7)", model.state.value.transcribeSupported)
        assertEquals("no second probe", 0, service.count("transcriptionSupported"))

        val busy = FakePodcastService()
        busy.failTranscribeSettings = java.io.IOException("délai dépassé")
        val other = ShowModel(
            busy, FakePodcastsPlayer(), this, io = testIo(), writes = this,
            settingsMemo = TranscribeSettingsMemo { null },
        )
        other.load("show-1")
        runCurrent()
        assertNotNull("the cause is named", other.state.value.transcribeFailure)
        assertTrue("a failure is not « unsupported »", other.state.value.transcribeSupported)
    }

    /**
     * Row 12: the settings are an administrator's read (`$isAdmin && CAN_ADMIN`,
     * the route answers 403 to anyone else) and are read ONCE per session, not
     * once per show (`loadTranscribeSettings`'s ready store).
     */
    @Test
    fun `the transcription settings are an admin's read, once per session`() = runTest {
        val member = FakePodcastService()
        val plain = ShowModel(member, FakePodcastsPlayer(), this, io = testIo(), writes = this, admin = false)
        plain.load("show-1")
        runCurrent()
        assertEquals("a non-admin asks nothing", 0, member.count("transcribeSettings"))

        val memo = TranscribeSettingsMemo { "admin-1" }
        val service = FakePodcastService()
        val first = ShowModel(service, FakePodcastsPlayer(), this, io = testIo(), writes = this, settingsMemo = memo)
        first.load("show-1")
        runCurrent()
        val second = ShowModel(service, FakePodcastsPlayer(), this, io = testIo(), writes = this, settingsMemo = memo)
        second.load("show-2")
        runCurrent()
        assertEquals("one read for two shows", 1, service.count("transcribeSettings:false"))
        assertNotNull("the second show has them", second.state.value.transcribeSettings)

        // « Réessayer » forces the probe.
        second.loadTranscribeSettings(force = true)
        runCurrent()
        assertEquals(1, service.count("transcribeSettings:true"))
    }

    /** Row 10: on → `{auto, backlog, language}`, the show's own language. */
    @Test
    fun `the transcription switch sends the show's language`() = runTest {
        val service = FakePodcastService()
        service.pages = mutableListOf(page("show-1", loaded = 50, next = null))
        val model = ShowModel(service, FakePodcastsPlayer(), this, io = testIo(), writes = this)
        model.load("show-1")
        runCurrent()

        model.toggleShowTranscribe()
        runCurrent()
        assertEquals(
            listOf("setShowTranscribe:auto=true,backlog=all,language=auto"),
            service.calls.filter { it.startsWith("setShowTranscribe:") },
        )
    }

    /**
     * `withRateLimitRetry`: a 429 that says when is waited out ONCE (told to
     * the person), then the same start is sent again; the chip stays queued.
     */
    @Test
    fun `a throttled start waits as told and is sent once more`() = runTest {
        val service = FakePodcastService()
        service.pages = mutableListOf(page("show-1", loaded = 1, next = null))
        service.cardsByIndex = mutableMapOf(0 to episode("ep-0"))
        service.startFailures = mutableListOf(uniffi.nz_ffi.NzException.NotReady(3u))
        val waits = mutableListOf<Int>()
        val model = ShowModel(
            service, FakePodcastsPlayer(), backgroundScope, io = testIo(), writes = backgroundScope,
            showPollMs = 1_000_000L,
            waitRetry = { seconds -> waits += seconds },
        )
        model.load("show-1")
        runCurrent()
        model.onVisible(0, 0, scrolling = false)
        runCurrent()

        model.startOne("ep-0")
        runCurrent()
        assertEquals("waited exactly what the server said", listOf(3), waits)
        assertEquals("ONE retry", 2, service.count("startTranscript:ep-0"))
        assertEquals("queued", model.state.value.cards[0]?.transcript?.status)
        assertEquals(PodcastsCopy.ONE_QUEUED, model.state.value.message)
    }

    /**
     * Row 18 (`watchTranscript`): while an episode of the page is being
     * transcribed, ONE `showStatus` every 15 s, and it stops once none is.
     */
    @Test
    fun `the show page re-reads itself while an episode is transcribed`() = runTest {
        val service = FakePodcastService()
        service.pages = mutableListOf(page("show-1", loaded = 50, next = null))
        service.activeAnswer = 1
        val model = ShowModel(service, FakePodcastsPlayer(), backgroundScope, io = testIo(), writes = backgroundScope)
        model.load("show-1")
        runCurrent()
        assertEquals("nothing before 15 s", 0, service.count("showStatus"))
        // The re-read will say the job is over: the watch asks once more, then ends.
        service.activeAnswer = 0

        advanceTimeBy(ShowModel.SHOW_POLL_MS + 1)
        runCurrent()
        assertEquals(1, service.count("showStatus:show-1"))

        advanceTimeBy(3 * ShowModel.SHOW_POLL_MS)
        runCurrent()
        assertEquals("none active: the watch ended", 1, service.count("showStatus:show-1"))

        val player = FakePodcastService()
        player.pages = mutableListOf(page("show-1", loaded = 50, next = null))
        player.activeAnswer = 1
        val panel = ShowModel(
            player, FakePodcastsPlayer(), backgroundScope, io = testIo(), writes = backgroundScope,
            watchShow = false,
        )
        panel.load("show-1")
        runCurrent()
        advanceTimeBy(2 * ShowModel.SHOW_POLL_MS)
        runCurrent()
        assertEquals("the player's panel is not a show page", 0, player.count("showStatus"))
    }
    /**
     * « Se désabonner » (`Show.svelte#unsubscribe`): asked, confirmed, ONE
     * `DELETE` however many taps, then the page is left; a failure leaves the
     * page, closes the confirmation and says the cause.
     */
    @Test
    fun `unsubscribing is one request then the page is left`() = runTest {
        val service = FakePodcastService()
        service.pages = mutableListOf(page("show-1", loaded = 3, next = null))
        val model = ShowModel(service, FakePodcastsPlayer(), this, io = testIo(), writes = this)
        model.load("show-1")
        runCurrent()

        model.askUnsubscribe()
        assertTrue(model.state.value.confirmUnsubscribe)
        var left = 0
        model.unsubscribe { left++ }
        model.unsubscribe { left++ }
        runCurrent()

        assertEquals("one DELETE for two taps", 1, service.count("unsubscribe:show-1"))
        assertEquals(1, left)
        assertFalse(model.state.value.confirmUnsubscribe)
        assertFalse(model.state.value.unsubscribing)
    }

    @Test
    fun `a failed unsubscribe stays on the page and says why`() = runTest {
        val service = FakePodcastService()
        service.pages = mutableListOf(page("show-1", loaded = 3, next = null))
        service.failUnsubscribe = IllegalStateException("Serveur injoignable")
        val model = ShowModel(service, FakePodcastsPlayer(), this, io = testIo(), writes = this)
        model.load("show-1")
        runCurrent()

        model.askUnsubscribe()
        var left = 0
        model.unsubscribe { left++ }
        runCurrent()

        assertEquals(0, left)
        assertFalse(model.state.value.confirmUnsubscribe)
        assertTrue(model.state.value.message.orEmpty().isNotEmpty())
    }

    // -- audit 2026-12-03 -----------------------------------------------------

    /**
     * Finding 2: the copy painted, its first rows were read, then the fresh
     * page landed with ONE new episode on top. `apply` replaced the handle but
     * kept the index→card map: rows 0..11 still drew the copy's episodes (one
     * index off), and the rows read afterwards came from the shifted list, so
     * `ep-00011` sat at 11 AND 12 — the LazyColumn's duplicate-key crash.
     *
     * Measured against the old model: 12 of 21 rows wrong, 1 duplicate id.
     * Now: 0 and 0, and every row key is unique.
     */
    @Test
    fun `a fresh page with a new episode on top shifts every row`() = runTest {
        val copy = (0 until 50).map { episode("ep-%05d".format(it)) }
        val fresh = listOf(episode("ep-new")) + copy
        val service = GatedShowService()
        service.inner.cachedShowAnswer = page("show-1", loaded = 50, next = "offset:50")
        service.inner.pages = mutableListOf(page("show-1", loaded = 51, next = "offset:51"))
        service.inner.cardsByIndex = copy.withIndex().associate { it.index to it.value }.toMutableMap()
        val model = ShowModel(service, FakePodcastsPlayer(), this, io = testIo(), writes = this)

        model.load("show-1")
        runCurrent()
        assertTrue("the copy paints first", model.state.value.stale)
        model.onVisible(0, 11, scrolling = false)
        runCurrent()
        assertEquals("ep-00000", model.state.value.cards[0]?.id)

        // The fresh read lands: the device's list now starts with the new one.
        service.inner.cardsByIndex = fresh.withIndex().associate { it.index to it.value }.toMutableMap()
        service.showGate.complete(Unit)
        runCurrent()
        assertFalse(model.state.value.stale)
        assertEquals(51, model.state.value.loaded)
        model.onVisible(0, 11, scrolling = false)
        runCurrent()
        model.onVisible(12, 20, scrolling = false)
        runCurrent()

        val state = model.state.value
        val wrong = (0..20).count { state.cards[it]?.id != fresh[it].id }
        assertEquals("rows drawing another episode than the fresh list's (old: 12)", 0, wrong)
        val ids = state.cards.values.map { it.id }
        assertEquals("ids held at two indices (old: 1)", 0, ids.size - ids.toSet().size)
        val keys = (0 until state.loaded).map { state.rowKey(it) }
        assertEquals("one key per row", keys.size, keys.toSet().size)
    }

    /**
     * Row 29 (`showmerge.js#mergeShowPoll`): two episodes published while the
     * page is open join at the top at the next poll. The rows in view are the
     * same episodes, two further down, drawn in the state that moves them.
     */
    @Test
    fun `an episode published while the page is open joins the top`() = runTest {
        val before = (0 until 100).map { episode("ep-%05d".format(it)) }
        val after = listOf(episode("ep-new-2"), episode("ep-new-1")) + before
        val service = FakePodcastService()
        service.pages = mutableListOf(page("show-1", loaded = 100, next = "offset:100"))
        service.cardsByIndex = before.withIndex().associate { it.index to it.value }.toMutableMap()
        service.activeAnswer = 1
        val model = ShowModel(service, FakePodcastsPlayer(), backgroundScope, io = testIo(), writes = backgroundScope)
        model.load("show-1")
        runCurrent()
        model.onVisible(20, 30, scrolling = false)
        runCurrent()
        val seen = (20..30).map { model.state.value.cards[it]?.id }

        service.statusAdded = 2
        service.onStatus = {
            service.cachedShowAnswer = page("show-1", loaded = 102, next = "offset:100")
            service.cardsByIndex = after.withIndex().associate { it.index to it.value }.toMutableMap()
            service.activeAnswer = 0
        }
        val holes = mutableListOf<Int>()
        val watch = launch(UnconfinedTestDispatcher(testScheduler)) {
            model.state.collect { state ->
                if (state.loaded == 102) holes += (22..32).count { state.cards[it] == null }
            }
        }
        advanceTimeBy(ShowModel.SHOW_POLL_MS + 1)
        runCurrent()
        watch.cancel()

        val state = model.state.value
        assertEquals(102, state.loaded)
        assertEquals("the cursor stays", "offset:100", state.next)
        assertEquals("the rows in view are the same ones", seen, (22..32).map { state.cards[it]?.id })
        assertTrue("never a skeleton in their place", holes.isNotEmpty() && holes.all { it == 0 })
        assertEquals("one request", 1, service.count("showStatus:"))
        assertEquals("the page itself is not asked again", 1, service.count("show:"))
        val keys = (0 until state.loaded).map { state.rowKey(it) }
        assertEquals(keys.size, keys.toSet().size)
    }

    /**
     * The same finding, its race: a window read on the COPY answers after the
     * fresh page replaced the list. It must land nowhere (its indices name
     * other episodes now). Old model: row 0 drew `ep-00000`; now `ep-new`.
     */
    @Test
    fun `a window read on the copy never lands on the fresh list`() = runTest {
        val copy = (0 until 50).map { episode("ep-%05d".format(it)) }
        val fresh = listOf(episode("ep-new")) + copy
        val service = GatedShowService()
        service.inner.cachedShowAnswer = page("show-1", loaded = 50, next = "offset:50")
        service.inner.pages = mutableListOf(page("show-1", loaded = 51, next = "offset:51"))
        service.inner.cardsByIndex = copy.withIndex().associate { it.index to it.value }.toMutableMap()
        service.holdFirstCards = true
        val model = ShowModel(service, FakePodcastsPlayer(), this, io = testIo(), writes = this)

        model.load("show-1")
        runCurrent()
        model.onVisible(0, 11, scrolling = false)
        runCurrent()
        assertTrue("the copy's window is in flight", model.state.value.cards.isEmpty())

        service.inner.cardsByIndex = fresh.withIndex().associate { it.index to it.value }.toMutableMap()
        service.showGate.complete(Unit)
        runCurrent()
        service.cardsGate.complete(Unit)
        runCurrent()

        val state = model.state.value
        assertEquals("old: ep-00000", "ep-new", state.cards[0]?.id)
        assertEquals((0..11).map { fresh[it].id }, (0..11).map { state.cards[it]?.id })
    }

    /** A key is unique even if a list ever held one id twice (belt and braces). */
    @Test
    fun `a row key is unique even for an id held twice`() {
        val state = ShowModel.State(
            loaded = 4,
            cards = mapOf(0 to episode("a"), 1 to episode("b"), 2 to episode("a")),
        )
        val keys = (0 until 4).map { state.rowKey(it) }
        assertEquals(listOf("e:a", "e:b", "d:2", "s:3"), keys)
    }

    /**
     * Finding 6: the archive poll re-read the show with `show()`, which made
     * the core store the first page alone (the list cut to 50 behind the
     * screen). It reads the status now: one call, the rows and the cursor stay.
     * Old model: 1 `show` call per poll and 0 `showStatus`; now 0 and 1.
     */
    @Test
    fun `an archive poll reads the status, never the first page`() = runTest {
        val service = FakePodcastService()
        service.shows = listOf(show("show-1", "Les Histoires", episodes = 2_000))
        service.pages = mutableListOf(
            page("show-1", loaded = 50, next = "offset:50"),
            page("show-1", loaded = 100, next = "offset:100"),
        )
        val model = ShowModel(
            service,
            FakePodcastsPlayer(),
            this,
            archivePollMs = 3_600_000,
            io = testIo(),
            writes = this,
        )
        model.load("show-1")
        runCurrent()
        model.loadMore()
        runCurrent()
        model.toggleAuto()
        runCurrent()
        assertTrue("17 queued: the poll runs", model.state.value.archiving)
        service.calls.clear()
        service.statusAnswer = service.shows.first().copy(autoArchive = true, archivedCount = 12u)

        model.pollArchiveOnce()
        runCurrent()

        assertEquals("old: 1 — the first page re-read and stored alone", 0, service.count("show:"))
        assertEquals("old: 0", 1, service.count("showStatus:"))
        assertEquals("the rows held stay", 100, model.state.value.loaded)
        assertEquals("offset:100", model.state.value.next)
        assertEquals(12u, model.state.value.show?.archivedCount)
        model.stop()
    }

    /**
     * Finding 3 (the archive part): the switch's request ran on the page's
     * scope, cancelled when the page is left — after the core had moved its
     * copy. It runs on the writes scope now: leaving does not cancel it.
     */
    @Test
    fun `leaving the page does not cancel the archive switch`() = runTest {
        val service = FakePodcastService()
        service.shows = listOf(show("show-1", "Les Histoires", episodes = 2_000))
        service.pages = mutableListOf(page("show-1", loaded = 50, next = null))
        val screen = kotlinx.coroutines.CoroutineScope(coroutineContext + kotlinx.coroutines.Job())
        val model = ShowModel(service, FakePodcastsPlayer(), screen, io = testIo(), writes = this)
        model.load("show-1")
        runCurrent()

        model.toggleAuto()
        screen.coroutineContext[kotlinx.coroutines.Job]!!.cancel()
        runCurrent()

        assertEquals("the request went out (old: 0)", 1, service.count("autoArchive:true"))
        assertFalse("and its answer landed", model.state.value.archiveBusy)
    }

    /**
     * `Show.svelte:284`: the server's queue is full at the third of twenty; the
     * seventeen never sent read what they read before. Old: « En attente » each.
     */
    @Test
    fun `a full queue leaves no false waiting chip`() = runTest {
        val service = FakePodcastService()
        service.pages = mutableListOf(page("show-1", loaded = 20, next = null))
        // The eighth had failed before: that is what it must say again.
        service.cardsByIndex = (0 until 20).associateWith { i ->
            episode("ep-$i", published = 2_000L - i, transcript = if (i == 7) transcriptInfo("error") else null)
        }.toMutableMap()
        service.queueRoom = 2
        val waits = mutableListOf<Int>()
        val model = ShowModel(
            service, FakePodcastsPlayer(), backgroundScope, io = testIo(), writes = backgroundScope,
            showPollMs = 1_000_000L, waitRetry = { waits += it },
        )
        model.load("show-1")
        runCurrent()
        model.onVisible(0, 19, scrolling = false)
        runCurrent()
        model.setBatchCount(20)
        model.startBatch()
        runCurrent()

        val status = (0 until 20).map { model.state.value.cards[it]?.transcript?.status }
        assertEquals(listOf("queued", "queued"), status.take(2))
        assertEquals("error", status[7])
        assertEquals("never sent, never waiting", 0, status.drop(2).count { it == "queued" })
        assertEquals("two taken, the third refused, none after", 3, service.count("startTranscript:"))
        assertEquals("a full queue is not waited out", emptyList<Int>(), waits)
        val said = model.state.value.message.orEmpty()
        assertTrue(said, said.endsWith("La file de transcription est pleine."))
        assertFalse(model.state.value.transcribeBusy)
    }

    /** `Show.svelte#startBatch`: `already_running` is an episode the server has taken. */
    @Test
    fun `an episode already running counts as queued and the batch goes on`() = runTest {
        val service = FakePodcastService()
        service.pages = mutableListOf(page("show-1", loaded = 3, next = null))
        service.cardsByIndex = (0 until 3).associateWith { i ->
            episode("ep-$i", published = 2_000L - i)
        }.toMutableMap()
        service.startFailures = mutableListOf(uniffi.nz_ffi.NzException.Conflict("already_running", null))
        val model = ShowModel(
            service, FakePodcastsPlayer(), backgroundScope, io = testIo(), writes = backgroundScope,
            showPollMs = 1_000_000L, waitRetry = {},
        )
        model.load("show-1")
        runCurrent()
        model.onVisible(0, 2, scrolling = false)
        runCurrent()
        model.setBatchCount(3)
        model.startBatch()
        runCurrent()

        assertEquals(3, service.count("startTranscript:"))
        assertEquals(PodcastsCopy.transcribeQueued(3), model.state.value.message)
    }

    /** One episode refused says the web's sentence, and its chip goes back. */
    @Test
    fun `a start refused by a full queue says so at once`() = runTest {
        val service = FakePodcastService()
        service.pages = mutableListOf(page("show-1", loaded = 1, next = null))
        service.cardsByIndex = mutableMapOf(0 to episode("ep-0", published = 2_000L))
        service.queueRoom = 0
        val waits = mutableListOf<Int>()
        val model = ShowModel(
            service, FakePodcastsPlayer(), backgroundScope, io = testIo(), writes = backgroundScope,
            showPollMs = 1_000_000L, waitRetry = { waits += it },
        )
        model.load("show-1")
        runCurrent()
        model.onVisible(0, 0, scrolling = false)
        runCurrent()
        model.startOne("ep-0")
        runCurrent()

        assertEquals("La file de transcription est pleine.", model.state.value.message)
        assertEquals(null, model.state.value.cards[0]?.transcript?.status)
        model.restartTranscript("ep-0", "fr")
        runCurrent()
        assertEquals("La file de transcription est pleine.", model.state.value.message)
        assertEquals(2, service.count("startTranscript:"))
        assertEquals(emptyList<Int>(), waits)

        // The panel's button counts the server's 60 s down, and nothing is asked by itself.
        assertEquals(60, model.state.value.startRetryLeft)
        advanceTimeBy(20_500)
        runCurrent()
        assertEquals(40, model.state.value.startRetryLeft)
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(0, model.state.value.startRetryLeft)
        assertEquals(2, service.count("startTranscript:"))
    }

    /** Rows 8, 18: a hidden tab reads nothing (`Show.svelte:527`); back on screen, one read at once. */
    @Test
    fun `the archive poll sends nothing in the background and one read on return`() = runTest {
        val service = FakePodcastService()
        service.shows = listOf(show("show-1", "Les Histoires", episodes = 200))
        service.pages = mutableListOf(page("show-1", loaded = 50, next = "offset:50"))
        val model = ShowModel(service, FakePodcastsPlayer(), backgroundScope, io = testIo(), writes = backgroundScope)
        model.load("show-1")
        runCurrent()
        model.toggleAuto()
        runCurrent()
        assertTrue(model.state.value.archiving)
        service.calls.clear()
        service.statusAnswer = service.shows.first().copy(autoArchive = true, archivedCount = 12u)
        advanceTimeBy(4_000)
        try {
            NzForeground.report(false)
            advanceTimeBy(10 * 60_000L)
            runCurrent()
            assertEquals("ten minutes away (old: 6, then the stall limit)", 0, service.count("showStatus"))
            assertTrue("away is not a stall", model.state.value.archiving)
            NzForeground.report(true)
            runCurrent()
            assertEquals("one read at once", 1, service.count("showStatus"))
            advanceTimeBy(6_001)
            runCurrent()
            assertEquals("then the usual beat", 2, service.count("showStatus"))
        } finally {
            NzForeground.report(true)
        }
    }

    @Test
    fun `the transcription re-read sends nothing in the background and one read on return`() = runTest {
        val service = FakePodcastService()
        service.pages = mutableListOf(page("show-1", loaded = 50, next = null))
        service.activeAnswer = 1
        val model = ShowModel(service, FakePodcastsPlayer(), backgroundScope, io = testIo(), writes = backgroundScope)
        model.load("show-1")
        runCurrent()
        try {
            NzForeground.report(false)
            advanceTimeBy(10 * 60_000L)
            runCurrent()
            assertEquals("ten minutes away (old: 40)", 0, service.count("showStatus"))
            NzForeground.report(true)
            runCurrent()
            assertEquals("one read at once", 1, service.count("showStatus"))
            // The job ended while the page was read: nothing more, away or back.
            service.activeAnswer = 0
            advanceTimeBy(ShowModel.SHOW_POLL_MS + 1)
            runCurrent()
            val ended = service.count("showStatus")
            NzForeground.report(false)
            NzForeground.report(true)
            advanceTimeBy(10 * 60_000L)
            runCurrent()
            assertEquals("nothing runs, nothing is read", ended, service.count("showStatus"))
        } finally {
            NzForeground.report(true)
        }
    }

    /**
     * Row 14 (`Show.svelte#startSearchRetry`): after a `429` the seconds count
     * down and no search leaves, typed or forced, until they are over.
     */
    @Test
    fun `a rate-limited search counts down and sends nothing until it ends`() = runTest {
        val service = FakePodcastService()
        service.pages = mutableListOf(page("show-1", loaded = 50, next = null))
        val model = ShowModel(
            service, FakePodcastsPlayer(), backgroundScope, io = testIo(), writes = backgroundScope,
            causeText = { "refusé" },
        )
        model.load("show-1")
        runCurrent()
        service.failSearch = uniffi.nz_ffi.NzException.NotReady(5u)
        model.setSearchQuery("maison")
        advanceTimeBy(301)
        runCurrent()
        assertEquals(1, service.count("showSearch"))
        assertEquals(5, model.state.value.searchRetryLeft)
        assertEquals("Trop de recherches. Réessaie dans 5 s.", PodcastsCopy.searchRateLimited(5))

        service.failSearch = null
        model.setSearchQuery("maisons")
        assertFalse("nothing is being searched", model.state.value.searchBusy)
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(4, model.state.value.searchRetryLeft)
        model.retrySearch()
        advanceTimeBy(3_000)
        runCurrent()
        assertEquals(1, model.state.value.searchRetryLeft)
        assertEquals("old: 3", 1, service.count("showSearch"))

        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(0, model.state.value.searchRetryLeft)
        assertNotNull("« Réessayer » is offered once it can work", model.state.value.searchFailure)
        model.retrySearch()
        runCurrent()
        assertEquals(2, service.count("showSearch"))
        assertEquals(1, service.count("showSearch:show-1:maisons"))
        assertNull(model.state.value.searchFailure)

        // Emptying the box forgets the countdown (`resetSearchState`).
        service.failSearch = uniffi.nz_ffi.NzException.NotReady(60u)
        model.setSearchQuery("jardin")
        advanceTimeBy(301)
        runCurrent()
        assertEquals(60, model.state.value.searchRetryLeft)
        model.clearSearch()
        assertEquals(0, model.state.value.searchRetryLeft)
        service.failSearch = null
        model.setSearchQuery("jardin")
        advanceTimeBy(301)
        runCurrent()
        assertEquals(4, service.count("showSearch"))
        assertEquals("the old countdown is dead", 0, model.state.value.searchRetryLeft)
    }

    /** `searchError.offline`: nobody answered, or the server refused — two sentences, two states. */
    @Test
    fun `an unreachable server and a refusal are two different search failures`() = runTest {
        val service = FakePodcastService()
        service.pages = mutableListOf(page("show-1", loaded = 50, next = null))
        val model = ShowModel(
            service, FakePodcastsPlayer(), backgroundScope, io = testIo(), writes = backgroundScope,
            debounceMs = 0, causeText = { "cause" },
        )
        model.load("show-1")
        runCurrent()
        val failures = listOf(
            uniffi.nz_ffi.NzException.Offline() to true,
            uniffi.nz_ffi.NzException.Server(500u, "panne") to false,
            uniffi.nz_ffi.NzException.Timeout() to true,
            uniffi.nz_ffi.NzException.Server(403u, "refus") to false,
        )
        for ((failure, offline) in failures) {
            service.failSearch = failure
            model.setSearchQuery("maison")
            runCurrent()
            assertNotNull(model.state.value.searchFailure)
            assertEquals("$failure", offline, model.state.value.searchOffline)
            assertFalse("a failure is not « aucun passage »: the episodes are back", model.state.value.isSearching)
        }
    }
}

/**
 * A service whose `show` waits for [showGate] (the fresh read still on its
 * way), and whose FIRST `episodeCards` can wait for [cardsGate] with the answer
 * of the list it was asked on.
 */
private class GatedShowService(
    val inner: FakePodcastService = FakePodcastService(),
) : PodcastService by inner {
    val showGate = kotlinx.coroutines.CompletableDeferred<Unit>()
    val cardsGate = kotlinx.coroutines.CompletableDeferred<Unit>()
    var holdFirstCards = false

    override suspend fun show(id: String): uniffi.nz_ffi.ShowPageData {
        showGate.await()
        return inner.show(id)
    }

    override suspend fun episodeCards(id: String, start: Int, count: Int): List<uniffi.nz_ffi.EpisodeData> {
        val answer = inner.episodeCards(id, start, count)
        if (holdFirstCards) {
            holdFirstCards = false
            cardsGate.await()
        }
        return answer
    }
}

/** A service whose `showMore` fails on purpose, with everything else real. */
private class ShowModelService(private val first: uniffi.nz_ffi.ShowPageData) : PodcastService by FakePodcastService() {
    override suspend fun show(id: String): uniffi.nz_ffi.ShowPageData = first

    override suspend fun showMore(id: String): uniffi.nz_ffi.ShowPageData =
        throw java.io.IOException("le téléphone est hors ligne")
}



private fun playingSnapshot(key: String) = uniffi.nz_ffi.PlayerSnapshot(
    state = uniffi.nz_ffi.PlayState.PLAYING,
    current = uniffi.nz_ffi.NowPlaying(
        key = key,
        id = key,
        title = "Épisode $key",
        artists = "Les Histoires",
        album = "Les Histoires",
        albumId = "show-1",
        artistId = null,
        cover = null,
        durationS = 3_600.0,
        isEpisode = true,
        quality = "320",
        source = "local",
        liked = false,
    ),
    index = 0u,
    len = 50u,
    shuffle = false,
    repeat = uniffi.nz_ffi.Repeat.OFF,
    volume = 1.0f,
    muted = false,
    streaming = false,
    sleep = null,
    error = null,
    fault = null,
    version = 1uL,
)
