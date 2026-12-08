package fr.neezer.mobile.feature.offline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.nz_ffi.RunningDownload
import uniffi.nz_ffi.SetProgress

/**
 * The transfer's notification words and the keep-alive decision (audit
 * 2026-12-04, defect 2), on the JVM: what the shade says while the queue works,
 * what it says once it settled (the causes, rule 2), and when the process is
 * kept alive.
 */
class TransferNotesTest {
    private fun set(context: String, done: UInt, total: UInt, failures: List<String>, running: Boolean) =
        SetProgress(
            context = context, title = context, kind = context.substringBefore(':'),
            id = context.substringAfter(':'), done = done, total = total,
            failed = failures.size.toUInt(), running = running, paused = false, failures = failures,
        )

    @Test
    fun the_summary_counts_only_the_sets_that_worked_and_names_each_failure() {
        val state = DownloadsModel.State(
            loading = false,
            sets = listOf(
                set("album:1", 9u, 10u, listOf("Titre 3 — HTTP 404 : introuvable"), running = false),
                set("playlist:2", 5u, 5u, emptyList(), running = false),
                // Downloaded last week: not part of this window's summary.
                set("album:old", 300u, 300u, emptyList(), running = false),
            ),
        )
        val summary = TransferNotes.summary(state, setOf("album:1", "playlist:2"))!!
        assertEquals("14/15 téléchargé(s), 1 échec(s)", summary.title)
        assertEquals(listOf("Titre 3 — HTTP 404 : introuvable"), summary.lines)

        val clean = TransferNotes.summary(state, setOf("playlist:2"))!!
        assertEquals("5 titre(s) téléchargé(s)", clean.title)
        assertTrue(clean.lines.isEmpty())
        assertNull("nothing worked, nothing to say", TransferNotes.summary(state, emptySet()))
    }

    @Test
    fun many_failures_are_listed_up_to_six_then_counted() {
        val failures = (1..9).map { "Titre $it — HTTP 404" }
        val state = DownloadsModel.State(loading = false, sets = listOf(set("album:1", 1u, 10u, failures, running = false)))
        val lines = TransferNotes.summary(state, setOf("album:1"))!!.lines
        assertEquals(7, lines.size)
        assertEquals("et 3 autre(s) échec(s)", lines.last())
    }

    @Test
    fun the_progress_says_what_and_how_far() {
        val running = RunningDownload("7", "Nuit blanche", listOf("album:1"), 3uL * 1024uL * 1024uL, 0uL)
        val state = DownloadsModel.State(
            loading = false,
            sets = listOf(set("album:1", 3u, 10u, emptyList(), running = true)),
            running = running,
        )
        assertEquals("Nuit blanche", TransferNotes.progressTitle(state))
        assertEquals("3 / 10 — 3,0 Mo", TransferNotes.progressText(state))
        val waiting = state.copy(running = null, note = "2 titre(s) en attente du serveur (nouvel essai dans 30 s)")
        assertEquals("Téléchargements hors ligne", TransferNotes.progressTitle(waiting))
        assertEquals(
            "3 / 10 — 2 titre(s) en attente du serveur (nouvel essai dans 30 s)",
            TransferNotes.progressText(waiting),
        )
        assertEquals("En pause — 3 / 10", TransferNotes.progressText(state.copy(paused = true)))
    }

    /** Kept alive only while there is work the person asked for and no pause. */
    @Test
    fun the_process_is_kept_alive_only_while_the_queue_works() {
        val working = DownloadsModel.State(loading = false, sets = listOf(set("album:1", 3u, 10u, emptyList(), true)))
        assertTrue(OfflineStartup.keepAlive(working))
        assertFalse(OfflineStartup.keepAlive(working.copy(paused = true)))
        assertFalse(OfflineStartup.keepAlive(working.copy(loading = true)))
        val settled = working.copy(sets = listOf(set("album:1", 9u, 10u, listOf("Titre 3 — HTTP 404"), false)))
        assertFalse("a set whose last title failed is settled", OfflineStartup.keepAlive(settled))
    }

    /** MOBILEKT06-A: a pause ends the foreground work (its sets stay `running` on the Rust side). */
    @Test
    fun a_pause_settles_the_transfer_even_though_its_sets_still_run() {
        val working = DownloadsModel.State(loading = false, sets = listOf(set("album:1", 3u, 10u, emptyList(), true)))
        assertFalse(OfflineTransfer.settled(working))
        assertTrue(OfflineTransfer.settled(working.copy(paused = true)))
        assertFalse(OfflineTransfer.settled(working.copy(loading = true, paused = true)))
        assertTrue(OfflineTransfer.settled(working.copy(sets = emptyList())))
    }
}
