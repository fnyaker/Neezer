package fr.neezer.mobile.feature.playlist

import fr.neezer.mobile.feature.trackactions.ListPlayback
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.nz_ffi.Normalization
import uniffi.nz_ffi.PlaylistSharedData
import uniffi.nz_ffi.SharedChoices
import uniffi.nz_ffi.SharedFailure
import uniffi.nz_ffi.SharedSaved

/**
 * The public page's model (parity row 45, `routes/SharedPlaylist.svelte`): what
 * each press asks of the app's ONE player, when the page says why a title
 * stopped, its own listening choices, and « Télécharger » into the document the
 * person chose. The wire each call makes is `nz-core/tests/wire_shared.rs`'s.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class SharedModelTest {
    /** A player port that records every call, in order. */
    private class FakePlayback : SharedPlayback {
        val calls = mutableListOf<String>()
        var failureAnswer: SharedFailure? = null
        var stored = SharedChoices(level = Normalization.HIGH, volume = 1f, muted = false)
        val chosen = mutableListOf<SharedChoices>()

        override fun play(page: PlaylistSharedData, start: Int?, shuffle: Boolean): Boolean {
            calls += "play:${page.contextId}:$start:$shuffle"
            return true
        }

        override fun toggle(playing: Boolean) {
            calls += "toggle:$playing"
        }

        override fun jump(index: Int, key: String) {
            calls += "jump:$index:$key"
        }

        override fun retry() {
            calls += "retry"
        }

        override fun failure(): SharedFailure? = failureAnswer

        override fun choices(): SharedChoices = stored

        override fun setChoices(choices: SharedChoices) {
            chosen += choices
        }
    }

    /** The SAF document: what was copied into it, discarded, and its name. */
    private class FakeDocument : ArchiveDestination {
        val copies = mutableListOf<Pair<String, String>>()
        val discards = mutableListOf<String>()
        var named: String? = null

        override fun copy(from: String, to: String, progress: (Long) -> Unit) {
            copies += from to to
        }

        override fun name(to: String): String? = named

        override fun discard(to: String) {
            discards += to
        }
    }

    private class Bench(
        val model: SharedModel,
        val service: FakePlaylistService,
        val playback: FakePlayback,
        val feed: MutableStateFlow<ListPlayback?>,
        val document: FakeDocument,
        val toasts: MutableList<String>,
        val scratchDir: File,
        val scope: CoroutineScope,
    )

    private fun TestScope.bench(page: PlaylistSharedData = PlaylistFixtures.shared()): Bench {
        val scope = CoroutineScope(StandardTestDispatcher(testScheduler))
        val io = StandardTestDispatcher(testScheduler)
        val service = FakePlaylistService().apply { sharedPage = page }
        val playback = FakePlayback()
        val feed = MutableStateFlow<ListPlayback?>(null)
        val document = FakeDocument()
        val toasts = mutableListOf<String>()
        val scratchDir = Files.createTempDirectory("shared-titles").toFile()
        val model = SharedModel(
            service = service,
            scope = scope,
            io = io,
            playback = playback,
            feed = feed,
            scratch = FileArchiveScratch(scratchDir),
            destination = document,
            downloadScope = scope,
            toast = { toasts += it },
        )
        return Bench(model, service, playback, feed, document, toasts, scratchDir, scope)
    }

    /** The player plays THIS page, on the row of [key]. */
    private fun ours(page: PlaylistSharedData, key: String?, playing: Boolean = true, error: String? = null) =
        ListPlayback(
            kind = SHARED_KIND,
            id = page.contextId,
            hasCurrent = true,
            playing = playing,
            currentKey = key,
            error = error,
        )

    @Test
    fun lire_and_melanger_hand_the_page_to_the_player() = runTest {
        val b = bench()
        b.model.playAll() // the page is not read yet: nothing to play
        assertTrue(b.playback.calls.isEmpty())

        b.model.start("tok")
        advanceUntilIdle()
        b.model.playAll()
        b.model.shuffle()

        val id = PlaylistFixtures.shared().contextId
        assertEquals(listOf("play:$id:null:false", "play:$id:null:true"), b.playback.calls)
        assertEquals(listOf("cachedShared", "shared"), b.service.calls)
        b.scope.cancel()
    }

    /** `toggleRow`: the row heard pauses, another row of the page is jumped to, else the page plays from it. */
    @Test
    fun a_tap_plays_from_the_row_then_jumps_then_pauses() = runTest {
        // The first row is not archived: the queue holds rows 1 and 2 only.
        val fixture = PlaylistFixtures.shared()
        val page = fixture.copy(
            rows = fixture.rows.mapIndexed { index, row -> if (index == 0) row.copy(streamable = false) else row },
        )
        val b = bench(page)
        b.model.start("tok")
        advanceUntilIdle()
        val id = page.contextId

        b.model.tapRow(0) // not archived: listed, not playable
        b.model.tapRow(2) // nothing of the page plays: it plays from this row
        assertEquals(listOf("play:$id:2:false"), b.playback.calls)

        b.feed.value = ours(page, "shared_t2")
        runCurrent()
        assertTrue(b.model.state.value.isCurrent(page.rows[2]))
        assertFalse(b.model.state.value.isCurrent(page.rows[1]))
        b.model.tapRow(2) // the row heard: pause
        b.model.tapRow(1) // the page plays: jump, by the queue's index (the first streamable) and key
        assertEquals(listOf("play:$id:2:false", "toggle:true", "jump:0:shared_t1"), b.playback.calls)

        // Another list plays: a tap starts the page again, it never jumps into a foreign queue.
        b.feed.value = ListPlayback(kind = "playlist", id = "pl-1", hasCurrent = true, playing = true, currentKey = "shared_t1")
        runCurrent()
        assertFalse(b.model.state.value.ours)
        b.model.tapRow(1)
        assertEquals("play:$id:1:false", b.playback.calls.last())
        b.scope.cancel()
    }

    @Test
    fun the_cause_shows_only_while_this_page_stopped_on_it_and_retry_plays() = runTest {
        val b = bench()
        val page = PlaylistFixtures.shared()
        val gone = SharedFailure(text = "Ce titre n’est plus sur le serveur.", retry = false)
        b.playback.failureAnswer = gone
        b.model.start("tok")
        advanceUntilIdle()

        b.feed.value = ours(page, "shared_t0")
        runCurrent()
        assertNull("nothing failed", b.model.state.value.playFailure)

        b.feed.value = ours(page, "shared_t0", playing = false, error = "409")
        runCurrent()
        assertEquals(gone, b.model.state.value.playFailure)

        // The person's own list stopped on a cause: not the page's to say.
        b.feed.value = ListPlayback(kind = "album", id = "al-1", hasCurrent = true, playing = false, error = "x")
        runCurrent()
        assertNull(b.model.state.value.playFailure)

        b.feed.value = ours(page, "shared_t0", playing = false, error = "503")
        runCurrent()
        b.model.retryPlay()
        assertNull("« Réessayer » hides the cause at once", b.model.state.value.playFailure)
        assertEquals(listOf("retry"), b.playback.calls)
        b.scope.cancel()
    }

    /** `publicchain.js`: the bar un-mutes, a bar at 0 comes back at half, every choice reaches the player. */
    @Test
    fun the_pages_choices_reach_the_player_as_the_web_moves_them() = runTest {
        val b = bench()
        b.playback.stored = SharedChoices(level = Normalization.MEDIUM, volume = 0.7f, muted = true)
        b.model.start("tok")
        advanceUntilIdle()
        assertEquals("the device's kept choices paint first", b.playback.stored, b.model.state.value.choices)

        b.model.setVolume(0f)
        b.model.toggleMute()
        b.model.toggleMute()
        b.model.setVolume(1.4f)
        b.model.setLevel(Normalization.OFF)

        assertEquals(
            listOf(
                SharedChoices(Normalization.MEDIUM, 0f, false),
                SharedChoices(Normalization.MEDIUM, 0.5f, false),
                SharedChoices(Normalization.MEDIUM, 0.5f, true),
                SharedChoices(Normalization.MEDIUM, 1f, false),
                SharedChoices(Normalization.OFF, 1f, false),
            ),
            b.playback.chosen,
        )
        assertEquals(b.playback.chosen.last(), b.model.state.value.choices)
        b.scope.cancel()
    }

    @Test
    fun a_download_fills_the_chosen_document_and_says_so() = runTest {
        val b = bench()
        b.model.start("tok")
        advanceUntilIdle()

        b.model.download("t1", "content://doc/1")
        assertEquals("the button turns busy at once", setOf("t1"), b.model.state.value.downloading)
        b.model.download("t1", "content://doc/1") // a double tap asks once
        runCurrent()

        assertEquals(1, b.service.sharedDownloads.size)
        val (token, mid, path) = b.service.sharedDownloads.single()
        assertEquals("tok" to "t1", token to mid)
        assertTrue("the core writes into the scratch directory", path.startsWith(b.scratchDir.absolutePath))
        assertEquals(listOf(path to "content://doc/1"), b.document.copies)
        assertTrue(b.document.discards.isEmpty())
        assertEquals(listOf("Artiste 1 - Titre 1.mp3 enregistré"), b.toasts)
        assertFalse("the scratch copy is gone", File(path).exists())
        assertTrue(b.scratchDir.listFiles().orEmpty().isEmpty())
        assertEquals(emptySet<String>(), b.model.state.value.downloading)
        assertEquals("t1", b.model.state.value.saved)

        advanceTimeBy(SharedModel.SAVED_MS + 1)
        runCurrent()
        assertNull("the tick goes after the web's 2.6 s", b.model.state.value.saved)
        b.scope.cancel()
    }

    @Test
    fun the_providers_name_is_the_one_said() = runTest {
        val b = bench()
        b.document.named = "Artiste 1 - Titre 1 (1).mp3"
        b.model.start("tok")
        advanceUntilIdle()
        b.model.download("t1", "content://doc/1")
        advanceUntilIdle()
        assertEquals(listOf("Artiste 1 - Titre 1 (1).mp3 enregistré"), b.toasts)
        b.scope.cancel()
    }

    @Test
    fun a_refusal_removes_the_document_and_says_the_pages_words() = runTest {
        val b = bench()
        b.service.sharedSaved = SharedSaved(
            bytes = 0uL,
            failure = SharedFailure("Le téléchargement est désactivé sur ce serveur.", false),
        )
        b.model.start("tok")
        advanceUntilIdle()
        b.model.download("t2", "content://doc/2")
        advanceUntilIdle()

        assertTrue("nothing is copied", b.document.copies.isEmpty())
        assertEquals(listOf("content://doc/2"), b.document.discards)
        assertEquals(listOf("Le téléchargement est désactivé sur ce serveur."), b.toasts)
        assertNull(b.model.state.value.saved)
        assertEquals(emptySet<String>(), b.model.state.value.downloading)
        assertTrue("no scratch file is left", b.scratchDir.listFiles().orEmpty().isEmpty())
        b.scope.cancel()
    }

    @Test
    fun a_failure_removes_the_document_and_says_its_cause() = runTest {
        val b = bench()
        b.service.sharedDownloadFailure = RuntimeException("connexion coupée")
        b.model.start("tok")
        advanceUntilIdle()
        b.model.download("t0", "content://doc/0")
        advanceUntilIdle()

        assertEquals(listOf("content://doc/0"), b.document.discards)
        assertEquals(listOf("Le titre n'a pas pu être enregistré : connexion coupée"), b.toasts)
        assertEquals(emptySet<String>(), b.model.state.value.downloading)

        // The button works again: the second press asks again.
        b.service.sharedDownloadFailure = null
        b.model.download("t0", "content://doc/0b")
        advanceUntilIdle()
        assertEquals(2, b.service.sharedDownloads.size)
        assertEquals("Artiste 0 - Titre 0.mp3 enregistré", b.toasts.last())
        b.scope.cancel()
    }

    /** A picker answered after a recreated activity: the page is not read yet, the save still runs. */
    @Test
    fun a_download_before_the_page_is_read_again_still_saves() = runTest {
        val b = bench()
        b.model.start("tok") // the read is queued, not run
        b.model.download("t1", "content://doc/1")
        advanceUntilIdle()
        assertEquals(1, b.service.sharedDownloads.size)
        assertEquals(1, b.document.copies.size)
        assertEquals(listOf("Titre enregistré"), b.toasts)
        b.scope.cancel()
    }

    @Test
    fun the_byline_the_length_and_the_file_name_are_the_pages() {
        // 170 + 171 + 172 + 173 s = 686 s.
        assertEquals("bench · 4 titres · 11 min", sharedByline(PlaylistFixtures.shared()))
        assertEquals("42 min", listLength(42L * 60))
        assertEquals("1 h 05 min", listLength(3_900L))
        assertEquals("0 min", listLength(0L))

        val row = PlaylistFixtures.shared().rows[1]
        assertEquals("Artiste 1 - Titre 1.mp3", sharedFileName(row))
        val hostile = row.copy(row = row.row.copy(title = "AC/DC: Live?\u0001", artists = ""))
        assertEquals("AC_DC_ Live__.mp3", sharedFileName(hostile))
        val empty = row.copy(row = row.row.copy(title = " ", artists = ""))
        assertEquals("Titre.mp3", sharedFileName(empty))
    }
}
