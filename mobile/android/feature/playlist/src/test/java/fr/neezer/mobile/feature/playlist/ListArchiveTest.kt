package fr.neezer.mobile.feature.playlist

import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.nz_ffi.ArchiveLot
import uniffi.nz_ffi.PlaylistRole

/**
 * « Télécharger la liste » of a list the person reads, ported from
 * `TrackBrowser.svelte#downloadAll`: the SAME requests (one `POST /api/download`
 * per lot of 2 000, in order, a full queue stops the loop) and the SAME French
 * toasts. Counts and texts only — no clock.
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class ListArchiveTest {
    private fun lot(queued: Int, dropped: Int = 0, busy: Boolean = false) =
        ArchiveLot(queued = queued.toUInt(), dropped = dropped.toUInt(), busy = busy)

    private val ids = (1..4_500).map { "t$it" }

    @Test
    fun a_4500_title_list_is_three_lots_of_the_servers_size_in_order() = runTest {
        val sent = mutableListOf<List<String>>()
        val outcome = archiveInLots(ids, send = { sent += it.toList(); lot(it.size) }, cause = { "?" })
        assertEquals(listOf(2_000, 2_000, 500), sent.map { it.size })
        assertEquals("the lots keep the list's order", ids, sent.flatten())
        assertEquals("Téléchargement de 4\u202F500 titres lancé", outcome.text)
        assertFalse(outcome.failed)
    }

    @Test
    fun a_full_queue_stops_the_loop_and_counts_every_title_left_as_refused() = runTest {
        val sent = mutableListOf<List<String>>()
        val outcome = archiveInLots(
            ids,
            send = { sent += it.toList(); lot(queued = 1_200, dropped = 800, busy = true) },
            cause = { "?" },
        )
        assertEquals("the next lot would be refused too: one request", 1, sent.size)
        assertEquals(
            "Archivage : 1\u202F200 titres en file, 3\u202F300 titres refusés (file d'archivage pleine)",
            outcome.text,
        )
        assertTrue(outcome.failed)
    }

    @Test
    fun a_failure_says_what_was_already_queued_and_why() = runTest {
        var calls = 0
        val outcome = archiveInLots(
            ids,
            send = { calls += 1; if (calls == 2) error("hors ligne") else lot(it.size) },
            cause = { it.message.orEmpty() },
        )
        assertEquals(2, calls)
        assertEquals("Téléchargement impossible (2000 déjà en file) : hors ligne", outcome.text)
        assertTrue(outcome.failed)
        val first = archiveInLots(listOf("t1"), send = { error("x") }, cause = { "" })
        assertEquals("an empty cause is the web's own", "Téléchargement impossible : le serveur ne répond pas", first.text)
    }

    @Test
    fun nothing_to_archive_sends_nothing_and_one_title_is_singular() = runTest {
        var calls = 0
        val empty = archiveInLots(emptyList(), send = { calls += 1; lot(0) }, cause = { "?" })
        assertEquals(0, calls)
        assertEquals("Rien à archiver (fichiers déjà locaux)", empty.text)
        assertFalse(empty.failed)
        val one = archiveInLots(listOf("t1"), send = { lot(1) }, cause = { "?" })
        assertEquals("Téléchargement de 1 titre lancé", one.text)
    }

    /** The port's default rule: uploads, local files and YouTube fallbacks are already on the server. */
    @Test
    fun the_refs_are_the_deezer_titles_by_their_ref() {
        val rows = PlaylistFixtures.tracks(5).mapIndexed { index, row ->
            when (index) {
                1 -> row.copy(source = "upload")
                2 -> row.copy(source = "youtube")
                3 -> row.copy(source = "local")
                else -> row
            }
        }
        assertEquals(listOf("t0", "t4"), FakePlaylistService().archiveRefsOf(rows))
    }

    // -- the playlist model ------------------------------------------------------

    private class Harness(test: kotlinx.coroutines.test.TestScope) {
        val scope = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.test.StandardTestDispatcher(test.testScheduler),
        )
        val writes = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.test.StandardTestDispatcher(test.testScheduler),
        )
        val service = FakePlaylistService(
            page = PlaylistFixtures.page(
                rows = FakeRows(PlaylistFixtures.tracks(4_500)),
                role = PlaylistRole.VIEWER,
                editable = false,
                canManage = false,
            ),
        )
        val toasts = mutableListOf<String>()
        var retry: (() -> Unit)? = null
        val model = PlaylistModel(
            service = service,
            player = FakePlayer(),
            sharer = FakeSharer(),
            scope = scope,
            io = kotlinx.coroutines.Dispatchers.Unconfined,
            toast = { text, again ->
                toasts += text
                retry = again
            },
            writeScope = writes,
            changedElsewhere = { 0L },
        )

        fun close() {
            scope.cancel()
            writes.cancel()
        }
    }

    @Test
    fun a_read_only_playlist_archives_its_whole_list_once_whatever_the_search() = runTest {
        val harness = Harness(this)
        try {
            val model = harness.model
            model.start("pl-1")
            advanceUntilIdle()
            // A search narrows what is SHOWN, never what is archived (`data.tracks`).
            model.onQuery("Titre 1")
            harness.service.archiveGate = kotlinx.coroutines.CompletableDeferred()

            model.archiveAll()
            runCurrent()
            assertTrue("the button is busy while the lots fly", model.state.value.archiving)
            model.archiveAll()
            runCurrent()
            assertEquals("a second press sends nothing", 1, harness.service.calls.count { it == "archiveRefs" })

            harness.service.archiveGate!!.complete(Unit)
            advanceUntilIdle()
            assertFalse(model.state.value.archiving)
            assertEquals(listOf(2_000, 2_000, 500), harness.service.archived.map { it.size })
            assertEquals(PlaylistFixtures.tracks(4_500).map { it.id }, harness.service.archived.flatten())
            assertEquals(listOf("Téléchargement de 4\u202F500 titres lancé"), harness.toasts)
            assertEquals("a success offers nothing to retry", null, harness.retry)
        } finally {
            harness.close()
        }
    }

    @Test
    fun a_refused_lot_offers_to_retry_with_its_cause() = runTest {
        val harness = Harness(this)
        try {
            val model = harness.model
            model.start("pl-1")
            advanceUntilIdle()
            harness.service.archiveFailureAt = 0 to RuntimeException("Deezer est désactivé sur le serveur")
            model.archiveAll()
            advanceUntilIdle()
            assertEquals(1, harness.service.archived.size)
            assertEquals(
                listOf("Téléchargement impossible : Deezer est désactivé sur le serveur"),
                harness.toasts,
            )
            assertTrue("« Réessayer » is offered (rule 3)", harness.retry != null)
            assertFalse(model.state.value.archiving)
        } finally {
            harness.close()
        }
    }
}
