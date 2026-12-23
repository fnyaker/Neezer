package fr.neezer.mobile.feature.discovery

import fr.neezer.mobile.bridge.ScreenState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Nouveautés' rules, on the JVM: the cache-first read, the failure that keeps
 * what was painted, the badge posted once, the one release open at a time and the
 * commands a tap sends. No `.so`, no device — and nothing waits on a clock
 * (`runTest`'s virtual time, opened by `advanceUntilIdle`).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ReleasesModelTest {
    private fun TestScope.harness(
        service: FakeDiscoveryService = FakeDiscoveryService(),
        player: FakePlayPort = FakePlayPort(),
        toasts: Toasts = Toasts(),
        /** The page's scope, when a test leaves the page (cancels it). */
        page: CoroutineScope? = null,
        /** What the model talks to, when a test wraps [service]. */
        core: DiscoveryService = service,
        /** The albums played as such, the feed holding none of their titles. */
        albums: MutableList<String> = mutableListOf(),
    ): Triple<ReleasesModel, FakeDiscoveryService, FakePlayPort> {
        // UNCONFINED, and that is the point: a model's `launch` (a read, a
        // discovery) runs to completion EAGERLY, so a test never depends on how
        // many dispatch rounds a `channelFlow` needs — measured: the same six
        // `ExplorerModelTest` cases passed on this machine and failed on the CI
        // runner's JDK 17, because `advanceUntilIdle()` returned before a
        // `withContext` continuation had run.
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        val model = ReleasesModel(
            service = core,
            player = player,
            scope = page ?: CoroutineScope(dispatcher),
            // `Dispatchers.Unconfined`, NOT the test dispatcher: the model's
            // `io` seam exists so the app keeps FFI calls off the main thread,
            // and a `withContext` onto a TEST dispatcher is a task only
            // `advanceUntilIdle` can run — measured on the CI runner (JDK 17),
            // where the same six cases queued the continuation on a scheduler
            // the test never advanced and the panel stayed `pending` for five
            // seconds. Unconfined runs the block inline, on every machine.
            io = Dispatchers.Unconfined,
            toast = toasts::record,
            playAlbum = { albums += it },
            // The process's write scope (`NzWrites.scope`), stood in for.
            writes = CoroutineScope(SupervisorJob() + dispatcher),
        )
        return Triple(model, service, player)
    }

    /** The device's feed paints, then the server's replaces it: one screen open. */
    @Test
    fun theKeptFeedPaintsFirstThenTheServers() = runTest {
        val (model, service, _) = harness()
        model.load()
        advanceUntilIdle()
        assertEquals(1, service.cachedFeedReads)
        assertEquals(1, service.feedReads)
        val state = model.state.value
        assertEquals(3u, state.data?.count)
        assertEquals(2u, state.data?.unseen)
        assertEquals(2, state.shelves.size)
        assertFalse(state.stale)
    }

    /** « Je n'aime pas » accepted: the feed is read again behind what is drawn, once. */
    @Test
    fun aDislikeReadsTheFeedAgain() = runTest {
        val (model, service, _) = harness()
        model.load()
        advanceUntilIdle()
        fr.neezer.mobile.bridge.NzLibrary.changed(fr.neezer.mobile.bridge.NzShelf.Dislikes)
        advanceUntilIdle()
        assertEquals(2, service.feedReads)
        assertTrue(model.state.value.screen is fr.neezer.mobile.bridge.ScreenState.Ready)
        fr.neezer.mobile.bridge.NzLibrary.changed(fr.neezer.mobile.bridge.NzShelf.Playlists)
        advanceUntilIdle()
        assertEquals("only the dislikes", 2, service.feedReads)
    }

    /** A dead link keeps what was painted and says it is the kept copy. */
    @Test
    fun aDeadLinkKeepsTheKeptFeedAndFlagsIt() = runTest {
        val service = FakeDiscoveryService(
            failure = { RuntimeException("Hors ligne") },
        )
        val (model, _, _) = harness(service)
        model.load()
        advanceUntilIdle()
        val state = model.state.value
        assertTrue("the kept copy is what the person sees", state.stale)
        assertEquals(3u, state.data?.count)
    }

    /** With nothing kept, the cause and « Réessayer » — and the retry asks again. */
    @Test
    fun aFailureWithNothingKeptIsTheCauseAndARetry() = runTest {
        var attempts = 0
        val service = FakeDiscoveryService(
            cachedFeed = null,
            feed = {
                attempts++
                if (attempts < 2) throw RuntimeException("Le serveur ne répond pas") else DiscoveryFixtures.releases()
            },
        )
        val (model, _, _) = harness(service)
        model.load()
        advanceUntilIdle()
        val failed = model.state.value.screen as ScreenState.Failed
        assertEquals("Le serveur ne répond pas", failed.cause)

        model.retry()
        advanceUntilIdle()
        assertEquals(3u, model.state.value.data?.count)
    }

    /** « Retour » on the page (N26): what was open stays open, and nothing is asked again. */
    @Test
    fun comingBackKeepsWhatWasOpenAndAsksNothing() = runTest {
        val (model, service, _) = harness()
        model.load()
        advanceUntilIdle()
        model.toggle("501")
        advanceUntilIdle()
        model.load()
        advanceUntilIdle()
        assertEquals("501", model.state.value.opened)
        assertEquals("one read of the feed for the two visits", 1, service.feedReads)
    }

    /** One release is open at a time, and its titles are read from the kept feed ONCE. */
    @Test
    fun oneReleaseIsOpenAndItsTitlesAreReadOnce() = runTest {
        val (model, service, _) = harness()
        model.load()
        advanceUntilIdle()
        val before = service.groupReads

        model.toggle("501")
        advanceUntilIdle()
        assertEquals("501", model.state.value.opened)
        assertEquals(before + 1, service.groupReads)
        assertEquals(2, model.state.value.titles["501"]?.size)

        model.toggle("502")
        advanceUntilIdle()
        assertEquals("the other one closed", "502", model.state.value.opened)

        model.toggle("501")
        model.toggle("501")
        advanceUntilIdle()
        assertNull(model.state.value.opened)
        assertEquals("the rows stay in memory", before + 2, service.groupReads)
    }

    /** The open release's titles go under its whole row, once they are read. */
    @Test
    fun theTitlesGoUnderTheWholeRow() {
        val rows = DiscoveryFixtures.rows()
        fun keys(open: String, columns: Int, read: Boolean = true) = releaseCells(
            ReleasesModel.State(
                screen = ScreenState.Ready(DiscoveryFixtures.releases()),
                opened = open,
                titles = if (read) mapOf(open to rows) else emptyMap(),
            ),
            columns,
        ).map { it.key }
        assertEquals(listOf("release-501", "release-503", "titles-501", "release-502"), keys("501", 2))
        assertEquals("the last row is not full", listOf("release-501", "release-503", "release-502", "titles-502"), keys("502", 2))
        assertEquals(listOf("release-501", "release-503", "release-502", "titles-501"), keys("501", 4))
        assertEquals(listOf("release-501", "release-503", "release-502"), keys("501", 2, read = false))
    }

    /**
     * « Ajouter aux favoris » (`Releases.svelte#favoriteGroup`): the heart fills before the
     * write lands, ONE write with the album's own facts, and a second tap takes
     * it back (a wrong tap had no way back but the album's page).
     */
    @Test
    fun aReleasesHeartAnswersAtOnceAndBothWays() = runTest {
        val (model, service, _) = harness()
        model.load()
        advanceUntilIdle()
        val release = model.state.value.cards.first { it.key == "501" }

        model.favorite(release)
        assertTrue("501" in model.state.value.saved)
        advanceUntilIdle()

        assertEquals(1, service.favorited.size)
        assertEquals("Le matin", service.favorited[0].title)
        assertEquals("Ascenseur", service.favorited[0].artist)
        assertTrue("501" in model.state.value.saved)

        model.favorite(release)
        assertFalse("501" in model.state.value.saved)
        advanceUntilIdle()
        assertEquals(listOf("501"), service.unfavorited.map { it.key })
        assertEquals(1, service.favorited.size)
    }

    /**
     * « Ajouter aux favoris », then « retour » while the request flies: the
     * write still lands and says so (audit 2026-12-03, finding 3). Before: 0
     * writes and no toast — the call ran on the page's scope, cancelled under
     * the request after the core had flipped its copy.
     */
    @Test
    fun aFavouriteInFlightWhenThePageGoesStillLands() = runTest {
        val service = FakeDiscoveryService()
        val gate = CompletableDeferred<Unit>()
        val gated = object : DiscoveryService by service {
            override suspend fun favoriteRelease(release: uniffi.nz_ffi.ReleaseRowData, on: Boolean): uniffi.nz_ffi.HeartOutcome {
                gate.await()
                return service.favoriteRelease(release, on)
            }
        }
        val page = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher(testScheduler))
        val toasts = Toasts()
        val (model, _, _) = harness(service = service, toasts = toasts, page = page, core = gated)
        model.load()
        advanceUntilIdle()

        model.favorite(model.state.value.cards.first { it.key == "501" })
        advanceUntilIdle()
        assertEquals("the request is in flight", 0, service.favorited.size)
        page.cancel()
        gate.complete(Unit)
        advanceUntilIdle()

        assertEquals(1, service.favorited.size)
        assertEquals(listOf("Ajouté à tes favoris"), toasts.said)
    }

    /** A refused write empties the heart again and says so. */
    @Test
    fun aRefusedFavouriteEmptiesTheHeartAndSaysWhy() = runTest {
        val service = FakeDiscoveryService().apply {
            favoriteFailure = { IllegalStateException("hors ligne") }
        }
        val toasts = Toasts()
        val (model, _, _) = harness(service = service, toasts = toasts)
        model.load()
        advanceUntilIdle()

        model.favorite(model.state.value.cards.first { it.key == "501" })
        advanceUntilIdle()

        assertFalse("501" in model.state.value.saved)
        assertTrue(toasts.said.toString(), toasts.said.contains("Échec de la mise à jour : hors ligne"))
    }

    /** « Tout lire » queues the whole feed, and a release's « Lire » its own titles. */
    @Test
    fun playingQueuesTheFeedOrOneRelease() = runTest {
        val (model, _, player) = harness()
        model.load()
        advanceUntilIdle()

        model.playAll()
        advanceUntilIdle()
        assertEquals(1, player.played.size)
        assertEquals(3, player.played[0].rows.size)
        assertEquals(ReleasesModel.CONTEXT_RELEASES, player.played[0].kind)

        val release = model.state.value.cards.first()
        model.play(release)
        advanceUntilIdle()
        assertEquals(2, player.played.size)
        assertEquals(release.key, player.played[1].id)
        assertEquals(ReleasesModel.CONTEXT_ALBUM, player.played[1].kind)

        model.playAt(release, 1)
        advanceUntilIdle()
        assertEquals(1, player.played[2].start)
    }

    /** « Lire » of a release whose titles are not read yet plays the album. */
    @Test
    fun aReleaseNotReadYetPlaysAsTheAlbum() = runTest {
        val service = FakeDiscoveryService()
        val unread = object : DiscoveryService by service {
            override fun releaseGroupTracks(releaseId: String): DiscoveryRows = PlainRows(emptyList())
        }
        val albums = mutableListOf<String>()
        val toasts = Toasts()
        val (model, _, player) = harness(service = service, toasts = toasts, core = unread, albums = albums)
        model.load()
        advanceUntilIdle()

        model.play(model.state.value.cards.first { it.key == "503" })
        advanceUntilIdle()

        assertEquals(listOf("503"), albums)
        assertEquals(0, player.played.size)
        assertEquals(emptyList<String>(), toasts.said)
    }

    /**
     * The badge is the visit's READ's business (`core.releases()` posts
     * `/releases/seen` once when the feed carries one, `loadReleasesFeed`): the
     * screen itself never posts it, so opening a shelf costs nothing (contract
     * `search/release-shelf`: 0 requests; the phone posted it a second time).
     */
    @Test
    fun theScreenNeverPostsTheBadgeItself() = runTest {
        val (model, service, _) = harness()
        model.load()
        advanceUntilIdle()
        assertEquals(0, service.seenPosts)
    }

    /** An empty feed is the page's own "Rien de neuf", not a failure. */
    @Test
    fun anEmptyFeedIsNotAFailure() = runTest {
        val service = FakeDiscoveryService(
            cachedFeed = DiscoveryFixtures.emptyReleases(),
            feed = { DiscoveryFixtures.emptyReleases() },
        )
        val (model, _, _) = harness(service)
        model.load()
        advanceUntilIdle()
        assertEquals(true, model.state.value.data?.empty)
        assertNull(model.state.value.screen as? ScreenState.Failed)
    }
}
