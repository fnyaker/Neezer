package fr.neezer.mobile.feature.nowplaying

import fr.neezer.mobile.designsystem.NzRowSource
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.nz_ffi.PlayerCommand

/**
 * « À propos »: two sections, two requests, each failing on its own — and the
 * radio's seed filtered out of what is DRAWN (the server sends it first).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class AboutModelTest {

    private fun model(service: FakeService, scope: TestScope): AboutModel = AboutModel(
        service = service,
        scope = scope,
        io = StandardTestDispatcher(scope.testScheduler),
    )

    /** Opening the panel is ONE credits request and ONE radio request. */
    @Test
    fun the_panel_is_two_requests() = runTest {
        val service = FakeService()
        val model = model(service, this)
        model.load("9001", "9001")
        advanceUntilIdle()
        assertEquals(1, service.creditsCalls)
        assertEquals(1, service.similarCalls)
        val state = model.state.value
        assertTrue(state.hasCredits)
        assertEquals(1, state.credits?.credits?.size)
        assertEquals("Compositeur", state.credits?.credits?.first()?.label)
        // The seed the server put first is not shown twice (the SPA's filter).
        assertEquals(listOf("9002", "9003"), state.similar.map { it.key })
    }

    /** A similar list that cannot load says so, and the retry asks again. */
    @Test
    fun the_similar_list_fails_on_its_own() = runTest {
        val service = FakeService(failSimilar = true)
        val model = model(service, this)
        model.load("9001", "9001")
        advanceUntilIdle()
        assertTrue(model.state.value.similarFailed)
        assertTrue(model.state.value.similar.isEmpty())
        // The credits still arrived: one section's failure is not the panel's.
        assertTrue(model.state.value.hasCredits)

        service.failSimilar = false
        model.retry("9001", "9001")
        advanceUntilIdle()
        assertFalse(model.state.value.similarFailed)
        assertEquals(2, service.similarCalls)
    }

    /** « Tout lire » starts the list it shows, as a radio of its own. */
    @Test
    fun play_all_replaces_the_queue_with_the_similar_titles() = runTest {
        val service = FakeService()
        val player = FakePlayerPort()
        val model = model(service, this)
        model.load("9001", "9001")
        advanceUntilIdle()

        model.playAll(player, "9001")
        val command = player.commands.single() as PlayerCommand.PlayQueue
        assertEquals(2, command.tracks.size)
        assertEquals("9002", command.tracks.first().key)
        assertEquals("similar", command.context?.kind)
        advanceUntilIdle()
    }

    /**
     * A tap on a similar title plays the similar list FROM it. It was a `Jump`
     * to the row's position, and these titles are not in the queue: the jump
     * landed on another title.
     */
    @Test
    fun a_similar_title_tapped_plays_the_list_from_it() = runTest {
        val service = FakeService()
        val player = FakePlayerPort()
        val model = model(service, this)
        model.load("9001", "9001")
        advanceUntilIdle()

        val tapped = model.state.value.similar[1]
        model.playFrom(player, tapped, "9001")
        val command = player.commands.single() as PlayerCommand.PlayQueue
        assertEquals(listOf("9002", "9003"), command.tracks.map { it.key })
        assertEquals(1u, command.start)
        assertEquals("similar", command.context?.kind)
        assertTrue(player.commands.none { it is PlayerCommand.Jump })
    }

    /** « Ajouter à la file » appends the same rows and replaces nothing. */
    @Test
    fun queue_next_appends() = runTest {
        val service = FakeService()
        val player = FakePlayerPort()
        val model = model(service, this)
        model.load("9001", "9001")
        advanceUntilIdle()

        model.queueNext(player)
        val command = player.commands.single() as PlayerCommand.AddToQueue
        assertEquals(listOf("9002", "9003"), command.tracks.map { it.key })
    }

    /** A panel with nothing to say says so, rather than an empty sheet. */
    @Test
    fun an_empty_panel_knows_it() = runTest {
        val service = FakeService(similar = listOf(FakeService.row("9001", "Seed")))
        val empty = FakeService(
            similar = listOf(FakeService.row("9001", "Seed")),
            credits = uniffi.nz_ffi.TrackCreditsData(
                credits = emptyList(),
                info = uniffi.nz_ffi.CreditsInfoData(null, null, null, null, null),
                empty = true,
            ),
        )
        val model = model(empty, this)
        model.load("9001", "9001")
        advanceUntilIdle()
        assertFalse(model.state.value.hasCredits)
        assertTrue(model.state.value.similar.isEmpty())
        assertTrue(model.state.value.empty)
        assertEquals("the other fake was never asked", 0, service.creditsCalls)
    }

    /**
     * Reopening « À propos » on the same title asks NOTHING again and shows the
     * SAME list. It used to empty both sections and ask twice more — and the
     * radio is a fresh random draw on every server call, so the list changed
     * under the person's eyes (measured on the old model: 2 → 4 requests).
     */
    @Test
    fun reopening_the_same_title_costs_no_request() = runTest {
        val service = FakeService()
        val model = model(service, this)
        model.load("9001", "9001")
        advanceUntilIdle()
        val first = model.state.value.similar.map { it.key }

        model.load("9001", "9001")
        advanceUntilIdle()
        assertEquals("credits asked once", 1, service.creditsCalls)
        assertEquals("radio asked once", 1, service.similarCalls)
        assertEquals(first, model.state.value.similar.map { it.key })
    }

    /** Another title, then back: the first one paints from the memo, 0 requests. */
    @Test
    fun coming_back_to_a_title_paints_from_the_memo() = runTest {
        val service = FakeService()
        val model = model(service, this)
        model.load("9001", "9001")
        advanceUntilIdle()
        model.load("9002", "9002")
        advanceUntilIdle()
        assertEquals(2, service.similarCalls)

        model.load("9001", "9001")
        // In the SAME frame, before any coroutine runs: the sections are there.
        val back = model.state.value
        assertTrue("the credits paint at once", back.hasCredits)
        assertEquals(listOf("9002", "9003"), back.similar.map { it.key })
        assertFalse("nothing is loading", back.loading)
        advanceUntilIdle()
        assertEquals("no request for a title already answered", 2, service.similarCalls)
        assertEquals(2, service.creditsCalls)
    }

    /**
     * The two requests leave TOGETHER: the radio is asked while the credits are
     * still in flight. It used to wait for the credits' round trip.
     */
    @Test
    fun the_radio_does_not_wait_for_the_credits() = runTest {
        val base = FakeService()
        val creditsGate = CompletableDeferred<Unit>()
        val service = object : NowPlayingService by base {
            var similarAsked = 0
            override suspend fun credits(key: String): uniffi.nz_ffi.TrackCreditsData {
                creditsGate.await()
                return base.credits(key)
            }
            override suspend fun similarTracks(key: String): NzRowSource? {
                similarAsked += 1
                return base.similarTracks(key)
            }
        }
        val model = AboutModel(service, this, StandardTestDispatcher(testScheduler))
        model.load("9001", "9001")
        advanceUntilIdle()
        assertEquals("the radio was asked while the credits were pending", 1, service.similarAsked)
        assertEquals(listOf("9002", "9003"), model.state.value.similar.map { it.key })
        assertFalse(model.state.value.hasCredits)
        creditsGate.complete(Unit)
        advanceUntilIdle()
        assertTrue(model.state.value.hasCredits)
    }

    /** A failure names its cause, as a sentence the section prints. */
    @Test
    fun a_failure_says_why() = runTest {
        val base = FakeService()
        val service = object : NowPlayingService by base {
            override suspend fun similarTracks(key: String): NzRowSource? =
                throw IllegalStateException("le serveur ne répond pas")
        }
        val model = AboutModel(service, this, StandardTestDispatcher(testScheduler))
        model.load("9001", "9001")
        advanceUntilIdle()
        assertTrue(model.state.value.similarFailed)
        assertEquals(
            "Titres similaires indisponibles : le serveur ne répond pas.",
            model.state.value.similarCause,
        )
        // An empty answer (`null`) is the web's own sentence.
        val empty = model(FakeService(failSimilar = true), this)
        empty.load("9001", "9001")
        advanceUntilIdle()
        assertEquals("Titres similaires indisponibles pour le moment.", empty.state.value.similarCause)
    }

    /** A failure is not remembered: reopening keeps it (one tap = one attempt), « Réessayer » asks again. */
    @Test
    fun a_failure_waits_for_the_retry() = runTest {
        val service = FakeService(failSimilar = true)
        val model = model(service, this)
        model.load("9001", "9001")
        advanceUntilIdle()
        model.load("9001", "9001")
        advanceUntilIdle()
        assertEquals("nothing retries by itself", 1, service.similarCalls)
        service.failSimilar = false
        model.retry("9001", "9001")
        advanceUntilIdle()
        assertEquals(2, service.similarCalls)
        assertEquals(listOf("9002", "9003"), model.state.value.similar.map { it.key })
    }

    /** `NowPlayingMore.svelte#loadAbout`: one request per artist, the device's copy first. */
    @Test
    fun the_artist_is_one_request_and_the_next_title_of_theirs_asks_nothing() = runTest {
        val service = FakeService()
        service.cachedArtists["42"] = FakeService.artistPage("42", name = "Copie")
        val gate = CompletableDeferred<Unit>()
        service.artistGates["42"] = gate
        val model = model(service, this)
        model.load("9001", "9001", "42")
        advanceUntilIdle()
        assertEquals("Copie", model.state.value.artist?.name)
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals("Artiste 42", model.state.value.artist?.name)
        assertEquals("five of the seven", 5, model.top().size)

        model.load("9002", "9002", "42")
        assertFalse("the card stays, theirs", model.state.value.artistStale)
        assertEquals("Artiste 42", model.state.value.artist?.name)
        advanceUntilIdle()
        assertEquals(listOf("42"), service.artistsAsked)
    }

    /** The previous artist is marked while the next is asked for, and never outlives a failure. */
    @Test
    fun the_previous_artist_never_sits_under_a_new_title() = runTest {
        val service = FakeService()
        val model = model(service, this)
        model.load("9001", "9001", "42")
        advanceUntilIdle()
        val gate = CompletableDeferred<Unit>()
        service.artistGates["43"] = gate
        service.failArtists += "43"
        model.load("9002", "9002", "43")
        advanceUntilIdle()
        assertTrue(model.state.value.artistStale)
        assertEquals("Artiste 42", model.state.value.artist?.name)
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(null, model.state.value.artist)

        // Two titles on: the late answer of an artist left behind is not shown.
        val late = CompletableDeferred<Unit>()
        service.artistGates["44"] = late
        model.load("9003", "9003", "44")
        advanceUntilIdle()
        model.load("9004", "9004", "45")
        late.complete(Unit)
        advanceUntilIdle()
        assertEquals("Artiste 45", model.state.value.artist?.name)
        // A title with no artist has no card.
        model.load("9005", "9005", null)
        assertEquals(null, model.state.value.artist)
    }

    /** A popular title plays the five shown, from it, as the artist's. */
    @Test
    fun a_popular_title_plays_the_artists_five() = runTest {
        val player = FakePlayerPort()
        val model = model(FakeService(), this)
        model.load("9001", "9001", "42")
        advanceUntilIdle()
        model.playTop(player, model.top()[2])
        val command = player.commands.single() as PlayerCommand.PlayQueue
        assertEquals(5, command.tracks.size)
        assertEquals(2u, command.start)
        assertEquals("artist" to "42", command.context?.let { it.kind to it.id })
    }
}
