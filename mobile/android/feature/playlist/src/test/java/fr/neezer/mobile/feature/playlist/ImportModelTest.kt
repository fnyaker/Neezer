package fr.neezer.mobile.feature.playlist

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import uniffi.nz_ffi.NzException
import org.junit.Test

/** The import sheet's state machine (audit MOBILEKT06-U): « Enregistrer » is followed to « saved ». */
@OptIn(ExperimentalCoroutinesApi::class)
class ImportModelTest {
    @Test
    fun a_save_is_followed_until_saved_and_keeps_the_list() = runTest {
        val scope = CoroutineScope(StandardTestDispatcher(testScheduler))
        val service = FakePlaylistService()
        val toasts = mutableListOf<String>()
        val done = PlaylistFixtures.importDone()
        val saving = done.copy(state = "saving", running = true, items = emptyList(), playlistId = null)
        service.importSaveAnswer = saving
        val model = ImportModel(service, FakePlayer(), scope, Dispatchers.Unconfined, toast = { toasts += it })
        model.onLink("https://open.spotify.com/playlist/abc")
        model.submit()
        advanceUntilIdle()
        assertEquals("done", model.state.value.job!!.state)

        service.importStatusQueue.add(saving)
        service.importStatusQueue.add(done.copy(state = "saved", running = false, items = emptyList(), playlistId = "pl-importee"))
        model.onTitle("Ma playlist")
        model.save()
        model.save() // a double tap sends once
        advanceUntilIdle()

        val job = model.state.value.job!!
        assertEquals("saved", job.state)
        assertEquals("pl-importee", job.playlistId)
        assertEquals(done.items.size, job.items.size)
        assertEquals(1, service.calls.count { it == "importSave" })
        assertTrue(toasts.toString(), toasts.any { it.startsWith("Playlist enregistrée") })
        scope.cancel()
    }

    /** Pasting IS the request here: one start, without a second tap; typing waits for the button. */
    @Test
    fun a_pasted_link_starts_at_once_and_a_typed_one_waits() = runTest {
        val scope = CoroutineScope(StandardTestDispatcher(testScheduler))
        val service = FakePlaylistService()
        fun starts() = service.calls.count { it == "importStart" }
        val link = "https://open.spotify.com/playlist/37i9dQZF1DXcBWIGoYBM5M"
        val pasted = ImportModel(service, FakePlayer(), scope, Dispatchers.Unconfined, toast = {})
        pasted.onLink(link)
        pasted.submit() // the button, pressed out of habit
        advanceUntilIdle()
        assertEquals(1, starts())

        val typed = ImportModel(service, FakePlayer(), scope, Dispatchers.Unconfined, toast = {})
        for (n in 1..link.length) typed.onLink(link.take(n))
        typed.onLink("https://example.org/playlist/1")
        advanceUntilIdle()
        assertEquals(1, starts())
        scope.cancel()
    }

    /** The links the web recognises (`linkimport.js`): albums and the apps' short links too. */
    @Test
    fun every_link_the_web_recognises_is_recognised() {
        val id = "37i9dQZF1DXcBWIGoYBM5M"
        mapOf(
            "https://www.deezer.com/fr/playlist/908622995" to "Deezer",
            "https://www.deezer.com/album/302127?utm=x" to "Deezer",
            "Écoute https://link.deezer.com/s/31abc" to "Deezer",
            "https://open.spotify.com/album/$id?si=1" to "Spotify",
            "https://spotify.link/abc" to "Spotify",
            "spotify:playlist:$id" to "Spotify",
            "https://music.youtube.com/playlist?list=PL1" to "YouTube",
            "https://www.youtube.com/watch?v=a&list=PL1" to "YouTube",
            "https://music.apple.com/fr/album/x/1" to "Apple Music",
            "https://open.spotify.com/track/$id" to null,
            "https://deezer.com.example.org/playlist/1" to null,
            "https://example.org/?u=deezer.com/playlist/1" to null,
            "deezer" to null,
        ).forEach { (text, source) -> assertEquals(text, source, detectSource(text)) }
    }

    /** « Télécharger la liste » over the matched titles: the web's one request, its toast. */
    @Test
    fun the_matched_titles_are_archived_in_one_lot() = runTest {
        val scope = CoroutineScope(StandardTestDispatcher(testScheduler))
        val service = FakePlaylistService()
        val toasts = mutableListOf<String>()
        val model = ImportModel(service, FakePlayer(), scope, Dispatchers.Unconfined, toast = { toasts += it })
        model.onLink("https://open.spotify.com/playlist/abc")
        model.submit()
        advanceUntilIdle()

        model.archiveAll()
        model.archiveAll() // a double tap sends once
        advanceUntilIdle()
        assertEquals(listOf(listOf("t0", "t1")), service.archived)
        assertEquals(listOf("Téléchargement de 2 titres lancé"), toasts)
        assertEquals(false, model.state.value.archiving)
        scope.cancel()
    }

    // -- the polls (row 47: `Import.svelte#poll`, `lib/pollbackoff.js`) -----------

    private fun TestScope.at(ms: Long) {
        advanceTimeBy(ms - testScheduler.currentTime)
        runCurrent()
    }

    private fun FakePlaylistService.polls() = calls.count { it == "importStatus" }

    private fun running() = PlaylistFixtures.importDone().copy(state = "matching", running = true)

    /**
     * A dead link: the web waits 2 s, 4 s, 8 s, 16 s then 30 s between failed
     * polls, and says why from the second one. The old model retried every
     * 2.1 s for ever (29 requests in the first minute instead of 6).
     */
    @Test
    fun failed_polls_back_off_like_the_web_and_say_why_from_the_second() = runTest {
        val scope = CoroutineScope(StandardTestDispatcher(testScheduler))
        val service = FakePlaylistService()
        service.importStatus = running()
        repeat(6) { service.importStatusFailures.add(RuntimeException("hors ligne")) }
        val model = ImportModel(service, FakePlayer(), scope, Dispatchers.Unconfined, toast = {})
        model.onLink("https://open.spotify.com/playlist/abc")
        model.submit()
        runCurrent()
        assertEquals("the first poll leaves at once", 1, service.polls())
        assertNull("one failure is a blip", model.state.value.pollCause)

        at(1_999)
        assertEquals(1, service.polls())
        at(2_000)
        assertEquals(2, service.polls())
        assertNotNull("two failures in a row are said", model.state.value.pollCause)
        at(5_999)
        assertEquals(2, service.polls())
        at(6_000)
        assertEquals(3, service.polls())
        at(14_000)
        assertEquals(4, service.polls())
        at(30_000)
        assertEquals(5, service.polls())
        at(60_000)
        assertEquals("6 polls in the first minute of a dead link", 6, service.polls())
        at(89_999)
        assertEquals("the wait is capped at 30 s", 6, service.polls())
        at(90_000)
        assertEquals(7, service.polls())
        assertNull("an answer clears the cause", model.state.value.pollCause)
        at(90_700)
        assertEquals("answers again: back to 700 ms", 8, service.polls())
        scope.cancel()
    }

    /** `document.hidden`: no poll while the app is in the background, one at once on return. */
    @Test
    fun no_poll_leaves_while_the_screen_is_not_seen() = runTest {
        val scope = CoroutineScope(StandardTestDispatcher(testScheduler))
        val service = FakePlaylistService()
        service.importStatus = running()
        val model = ImportModel(service, FakePlayer(), scope, Dispatchers.Unconfined, toast = {})
        model.setVisible(true)
        model.onLink("https://open.spotify.com/playlist/abc")
        model.submit()
        runCurrent()
        assertEquals(1, service.polls())
        at(700)
        assertEquals(2, service.polls())

        model.setVisible(false)
        at(60_000)
        assertEquals("nothing is sent in the background", 2, service.polls())

        model.setVisible(true)
        runCurrent()
        assertEquals("back in front: one poll at once", 3, service.polls())
        at(60_700)
        assertEquals(4, service.polls())
        scope.cancel()
    }

    /** « Réessayer » under « Suivi interrompu »: one poll now, the count starts over. */
    @Test
    fun retry_polls_at_once_and_starts_the_count_over() = runTest {
        val scope = CoroutineScope(StandardTestDispatcher(testScheduler))
        val service = FakePlaylistService()
        service.importStatus = running()
        repeat(3) { service.importStatusFailures.add(RuntimeException("hors ligne")) }
        val model = ImportModel(service, FakePlayer(), scope, Dispatchers.Unconfined, toast = {})
        model.onLink("https://open.spotify.com/playlist/abc")
        model.submit()
        runCurrent()
        at(2_000)
        assertEquals(2, service.polls())
        assertNotNull(model.state.value.pollCause)

        model.retryPoll()
        runCurrent()
        assertEquals("one poll at once", 3, service.polls())
        assertNull("the count started over: one failure says nothing", model.state.value.pollCause)
        at(2_000 + 1_999)
        assertEquals(3, service.polls())
        at(2_000 + 2_000)
        assertEquals("the first wait again, not the third", 4, service.polls())
        scope.cancel()
    }

    /** A `404`: the job is gone, the screen says so, and nothing more is sent. */
    @Test
    fun an_expired_job_stops_the_polls() = runTest {
        val scope = CoroutineScope(StandardTestDispatcher(testScheduler))
        val service = FakePlaylistService()
        service.importStatusFailures.add(NzException.Server(404u, "introuvable"))
        val model = ImportModel(service, FakePlayer(), scope, Dispatchers.Unconfined, toast = {})
        model.onLink("https://open.spotify.com/playlist/abc")
        model.submit()
        runCurrent()
        at(120_000)
        assertEquals(1, service.polls())
        assertNull(model.state.value.job)
        assertEquals("Cet import a expiré : relancez-le.", model.state.value.failure)
        scope.cancel()
    }

    /** G12: a link cleared while it is sent never comes back over the empty screen. */
    @Test
    fun a_cleared_link_never_comes_back() = runTest {
        val scope = CoroutineScope(StandardTestDispatcher(testScheduler))
        val service = FakePlaylistService()
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        service.importStartGate = gate
        val model = ImportModel(service, FakePlayer(), scope, Dispatchers.Unconfined, toast = {})
        model.onLink("https://open.spotify.com/playlist/abc")
        model.submit()
        testScheduler.runCurrent()
        model.clear()
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(ImportModel.State(), model.state.value)
        assertEquals(0, service.calls.count { it == "importStatus" })
        scope.cancel()
    }
}
