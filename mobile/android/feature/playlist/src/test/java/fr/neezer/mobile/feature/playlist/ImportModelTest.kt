package fr.neezer.mobile.feature.playlist

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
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
        val model = ImportModel(service, FakePlayer(), scope, Dispatchers.Unconfined) { toasts += it }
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

    /** « Télécharger la liste » over the matched titles: the web's one request, its toast. */
    @Test
    fun the_matched_titles_are_archived_in_one_lot() = runTest {
        val scope = CoroutineScope(StandardTestDispatcher(testScheduler))
        val service = FakePlaylistService()
        val toasts = mutableListOf<String>()
        val model = ImportModel(service, FakePlayer(), scope, Dispatchers.Unconfined) { toasts += it }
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
}
