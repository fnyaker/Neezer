package fr.neezer.mobile.feature.offline

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers

/**
 * MB15's state machine, on the JVM: what a click says BEFORE the core answers,
 * what a failure says after, and the counts a button prints.
 *
 * No emulator, no `.so`, no network: the port is a fake of the CONTRACT, so a
 * green test here is a statement about the code a phone runs. The numbers are
 * the acceptance's own — a warm open costs no extra `state()` call, and a
 * refused download prints its cause and offers « Réessayer ».
 *
 * JUnit 4's message argument comes FIRST (`assertEquals(message, expected,
 * actual)`); every assertion below is written that way.
 */
class DownloadsModelTest {
    private val port = FakeOfflinePort()

    /** How many times the model told the open windows to re-read their rows. */
    private var nudges = 0

    private fun model(): Pair<DownloadsModel, MutableList<Triple<String, String?, (() -> Unit)?>>> {
        val toasts = mutableListOf<Triple<String, String?, (() -> Unit)?>>()
        val model = DownloadsModel(
            port = port,
            scope = CoroutineScope(Dispatchers.Unconfined),
            io = Dispatchers.Unconfined,
            freeSpace = { 8L * 1024 * 1024 * 1024 },
            toast = { text, label, run -> toasts += Triple(text, label, run) },
            causeText = { error -> error.message ?: error::class.java.simpleName },
            rowsChanged = { nudges += 1 },
        )
        return model to toasts
    }

    /**
     * Fix 8 of the 2026-12-03 audit: the download button stuck at « 0 / 200 ».
     * The worker published the set COMPLETE (200 / 200, every file already on
     * the device) while `addSet` was still answering; `add` then wrote its
     * add-time row (0 / 200) over it, and the worker had nothing more to
     * publish. The listener's newer copy must win. Old code: done = 0.
     */
    @Test
    fun a_set_the_listener_published_complete_before_add_returned_stays_complete() {
        val (model, _) = model()
        model.start()
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        port.addGate = gate
        model.add("playlist:42", "", "Nuit", "")

        // The worker is faster than the answer: complete, version 0 -> 5.
        port.publish(offlineState(version = 5uL, done = 200u, failed = 0u, running = false))
        gate.complete(Unit) // addSet answers its add-time row: 0 / 200, running

        val set = requireNotNull(model.state.value.set("playlist:42"))
        assertEquals("the button reads the worker's 200, not the add-time 0", 200, set.done.toInt())
        assertEquals(200, set.total.toInt())
        assertFalse("nothing is left to fetch", set.running)
        assertTrue(model.state.value.pending.isEmpty())
    }

    /** Without a newer publish, the add's answer still paints (the optimistic row). */
    @Test
    fun with_no_newer_publish_the_adds_answer_paints() {
        port.stateFlow.value = offlineState(version = 3uL)
        val (model, _) = model()
        model.start()
        model.add("album:7", "", "Album", "")
        val set = requireNotNull(model.state.value.set("album:7"))
        assertEquals("the add's own row: 0 of 200", 0, set.done.toInt())
        assertTrue(set.running)
    }

    /**
     * Fix 8, second half: `subscribed` was set BEFORE the subscribe, so a first
     * one that failed (the core not bound yet) meant no live progress for the
     * whole process. Now the next `start()` (the next button that mounts)
     * subscribes again: 2 subscribe calls, then the worker's publishes paint.
     * Old code: 1 call, and the publish below never reached the model.
     */
    @Test
    fun a_failed_first_subscribe_is_tried_again_on_the_next_start() {
        port.failSubscribe = IllegalStateException("les téléchargements ne sont pas reliés")
        val (model, _) = model()
        model.start()
        assertEquals(1, port.calls.count { it == "subscribe" })
        assertNotNull("the cause is shown", model.state.value.failure)

        port.failSubscribe = null
        model.start()
        model.start() // a third mount must not subscribe a second listener
        assertEquals("one retry, then once is enough", 2, port.calls.count { it == "subscribe" })
        port.publish(offlineState(version = 9uL))
        assertEquals("live progress reaches the model", 9uL, model.state.value.version)
        assertNull(model.state.value.failure)
    }

    /**
     * Fix 7's Kotlin half: when the core says its kept set moved
     * (`downloaded_version`), the open windows re-read their rows — once per
     * move, never for a publish that only moved a byte count.
     */
    @Test
    fun the_open_rows_are_reread_only_when_the_kept_set_moved() {
        val (model, _) = model()
        model.start()
        assertEquals("version 0 at subscribe: nothing to re-read", 0, nudges)
        port.publish(offlineState(version = 4uL, downloadedVersion = 1uL))
        assertEquals(1, nudges)
        port.publish(offlineState(version = 5uL, downloadedVersion = 1uL))
        assertEquals("a progress tick is not a landed title", 1, nudges)
        port.publish(offlineState(version = 6uL, downloadedVersion = 2uL))
        assertEquals(2, nudges)
        assertEquals(2uL, model.state.value.downloadedVersion)
    }

    /** The subscription's first value IS the screen: one `state()`, then events. */
    @Test
    fun a_warm_open_paints_the_subscribed_state_and_reads_the_store_once() {
        port.stateFlow.value = offlineState()
        val (model, _) = model()
        model.start()
        model.start() // a second composable mounting must not subscribe twice

        assertEquals("one subscription per process", 1, port.calls.count { it == "subscribe" })
        assertEquals(3uL, model.state.value.version)
        assertEquals("playlist:42", model.state.value.sets.single().context)
        assertEquals(194, model.state.value.sets.single().done.toInt())
        assertTrue("the device holds titles", model.state.value.hasDownloads)
        assertEquals(194u, model.state.value.storage?.tracks)
        // The warm open reads the state ONCE (the subscribe's own push) and the
        // play cache's size: no request, no poll.
        assertEquals("the state is read once", 1, port.calls.count { it == "state" })
    }

    /**
     * « Précharger les titres suivants » is on the play cache card, like the web:
     * the setting (`cache.prefetch`, `cache.prefetchCount`) existed since the
     * warmer, but no screen showed it (reported: « rien trouvé pour l'activer »).
     */
    @Test
    fun the_preload_switch_and_its_count_reach_the_core_and_paint_at_once() {
        port.stateFlow.value = offlineState()
        val (model, _) = model()
        model.start()
        assertEquals("on by default, like the SPA", true, model.state.value.settings?.prefetch)

        model.setPrefetch(true, 3)
        assertEquals(3u, model.state.value.settings?.prefetchCount)
        model.setPrefetch(false, 3)
        assertEquals(false, model.state.value.settings?.prefetch)
        model.setPrefetch(true, 42)
        assertEquals("ten at most", 10u, model.state.value.settings?.prefetchCount)
        assertEquals(
            listOf("setPrefetch:true:3", "setPrefetch:false:3", "setPrefetch:true:10"),
            port.calls.filter { it.startsWith("setPrefetch") },
        )
    }

    /** A queued set shows in the same frame, then the worker's row replaces it. */
    @Test
    fun queuing_a_set_answers_first_and_then_follows_the_worker() {
        val (model, toasts) = model()
        model.start()
        // The fake holds the answer, so the OPTIMISTIC row is observable: the
        // whole point is what the screen shows before the core answers.
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        port.addGate = gate
        model.add("playlist:42", "OPUS_128", "Nuit", "")

        assertEquals(listOf("playlist:42"), model.state.value.pending.toList())
        gate.complete(Unit)
        assertEquals("add:playlist:42:OPUS_128", port.calls.last { it.startsWith("add:") })
        // The fake answers at once: the optimistic row is replaced by the core's.
        assertTrue(model.state.value.pending.isEmpty())
        val set = requireNotNull(model.state.value.set("playlist:42"))
        assertEquals(200, set.total.toInt())
        assertTrue(set.running)
        assertTrue(
            "the person is told the set was queued: ${toasts.single()}",
            toasts.single().first.contains("« Nuit » ajouté"),
        )
    }

    /** A refusal prints the CAUSE and offers « Réessayer », which runs it again. */
    @Test
    fun a_refused_download_names_its_cause_and_its_retry_runs_the_call_again() {
        val (model, toasts) = model()
        model.start()
        port.failAdd = IllegalStateException("Hors ligne")

        model.add("album:7", "", "Album", "")
        assertTrue("the optimistic row is rolled back", model.state.value.pending.isEmpty())
        val toast = toasts.single()
        assertTrue(
            "the cause is the person's words: ${toast.first}",
            toast.first.startsWith("Téléchargement refusé : Hors ligne"),
        )
        assertEquals("Réessayer", toast.second)

        port.failAdd = null
        toast.third?.invoke()
        assertEquals(
            "Réessayer runs the same call",
            2,
            port.calls.count { it.startsWith("add:album:7") },
        )
        assertNotNull(model.state.value.set("album:7"))
    }

    /** Removing a set answers first and comes BACK on a refusal (rule 4). */
    @Test
    fun a_refused_removal_puts_the_set_back() {
        port.stateFlow.value = offlineState()
        val (model, toasts) = model()
        model.start()
        port.failRemove = IllegalStateException("disque occupé")

        model.removeSet("playlist:42")
        assertEquals(
            "the set is back on screen",
            "playlist:42",
            model.state.value.set("playlist:42")?.context,
        )
        assertTrue(toasts.single().first.startsWith("Retrait impossible : disque occupé"))
        assertEquals("Réessayer", toasts.single().second)
    }

    /** « Retélécharger en » : one call naming the set and the rung, the set runs at once. */
    @Test
    fun a_redownload_runs_at_once_and_names_the_quality() {
        port.stateFlow.value = offlineState()
        val (model, toasts) = model()
        model.start()

        model.requalify("playlist:42", "FLAC")
        assertEquals(listOf("requalifySet:playlist:42:FLAC"), port.calls.filter { it.startsWith("requalifySet") })
        assertTrue("the button runs before the worker answers", model.state.value.set("playlist:42")!!.running)
        assertEquals("« Nuit » : nouveau téléchargement en FLAC", toasts.single().first)
    }

    /** The lower-copy choice is one call, painted first. */
    @Test
    fun the_lower_copy_choice_is_one_call() {
        port.stateFlow.value = offlineState()
        val (model, _) = model()
        model.start()

        model.setPreferServerQuality(true)
        assertEquals(listOf("setPreferServerQuality:true"), port.calls.filter { it.startsWith("setPrefer") })
    }

    /** « Tout effacer »: one call to the core, a toast that says it, the sets gone. */
    @Test
    fun clearing_everything_is_one_call_and_says_so() {
        port.stateFlow.value = offlineState()
        val (model, toasts) = model()
        model.start()

        model.removeAll()
        assertEquals(1, port.calls.count { it == "removeAllDownloads" })
        assertTrue("no set by set, no title by title", port.calls.none { it.startsWith("removeSet") || it.startsWith("removeDownload") })
        assertEquals("Téléchargements supprimés", toasts.first().first)
    }

    /** A refused « Tout effacer » puts every set back, with the cause and « Réessayer ». */
    @Test
    fun a_refused_clear_puts_everything_back() {
        port.stateFlow.value = offlineState()
        val (model, toasts) = model()
        model.start()
        port.failRemove = IllegalStateException("disque occupé")

        model.removeAll()
        assertEquals("playlist:42", model.state.value.set("playlist:42")?.context)
        assertTrue(toasts.single().first.startsWith("Suppression impossible : disque occupé"))
        assertEquals("Réessayer", toasts.single().second)
    }

    /** The quality answers at once and rolls back with the cause. */
    @Test
    fun the_quality_answers_first_and_rolls_back_when_the_core_refuses_it() {
        port.stateFlow.value = offlineState()
        val (model, toasts) = model()
        model.start()
        port.failQuality = IllegalStateException("qualité inconnue : « X »")

        model.setQuality("OPUS_64")
        assertEquals(
            "the rollback restores what the core last said",
            "OPUS_320",
            model.state.value.settings?.quality,
        )
        assertTrue(toasts.single().first.startsWith("Qualité non enregistrée"))

        port.failQuality = null
        model.setQuality("OPUS_64")
        assertEquals("OPUS_64", model.state.value.settings?.quality)
        assertEquals("setQuality:OPUS_64", port.calls.last())
    }

    /** A failure the worker reports is a toast with its cause, in French. */
    @Test
    fun a_failed_title_reaches_the_person_with_its_cause() {
        val (model, toasts) = model()
        model.start()
        port.listener?.onFailure("3135556", "le serveur prépare ce titre (réessai dans 30 s)")
        assertEquals(
            "Téléchargement impossible : le serveur prépare ce titre (réessai dans 30 s)",
            toasts.single().first,
        )
    }

    /** The play cache clears optimistically, and a refusal puts its size back. */
    @Test
    fun clearing_the_play_cache_answers_first_and_rolls_back() {
        port.playCache = 12L * 1024 * 1024
        val (model, _) = model()
        model.start()
        assertEquals(12L * 1024 * 1024, model.state.value.playCacheBytes)
        port.failClear = IllegalStateException("cache verrouillé")
        model.clearPlayCache()
        assertEquals(12L * 1024 * 1024, model.state.value.playCacheBytes)
    }

    /** The French words the SPA prints: `1,5 Go`, `812 ko`, `Opus 320`. */
    @Test
    fun the_bytes_and_the_rungs_are_read_the_french_way() {
        assertEquals("0 o", DownloadsModel.bytesLabel(0))
        assertEquals("512 o", DownloadsModel.bytesLabel(512))
        assertEquals("1,5 Go", DownloadsModel.bytesLabel(1536L * 1024 * 1024))
        assertEquals("1,4 Go", DownloadsModel.bytesLabel((1480L * 1024 * 1024)))
        assertEquals("812 Ko", DownloadsModel.bytesLabel(812L * 1024))
        assertEquals("FLAC", DownloadsModel.qualityLabel("FLAC"))
        assertEquals("Opus 320", DownloadsModel.qualityLabel("OPUS_320"))
        assertEquals("", DownloadsModel.qualityLabel(""))
    }

    /** The button's own reading: a running set is not "Téléchargé". */
    @Test
    fun a_running_set_is_not_a_finished_one() {
        port.stateFlow.value = offlineState(done = 12u, failed = 0u, running = true)
        val (model, _) = model()
        model.start()
        val set = requireNotNull(model.state.value.set("playlist:42"))
        assertTrue("still fetching", set.running)
        assertEquals(0u, set.failed)
        assertFalse("an unfinished set is not complete", set.done >= set.total)

        port.publish(offlineState(done = 200u, failed = 0u, running = false))
        assertFalse(model.state.value.set("playlist:42")!!.running)
        assertNull("a context nobody queued has no row", model.state.value.set("album:7"))
    }

    /** `kind:id` splits on the FIRST colon; a context without one says so. */
    @Test
    fun a_context_is_split_once_and_a_malformed_one_says_so() {
        assertEquals("playlist" to "42", splitContext("playlist:42"))
        assertEquals("track" to "a:b", splitContext("track:a:b"))
        val error = runCatching { splitContext("42") }.exceptionOrNull()
        assertTrue(error is IllegalArgumentException)
        assertTrue(error!!.message!!.contains("contexte de téléchargement invalide"))
    }

    /**
     * Defect 9 of the 2026-12-04 audit: the open « Titres téléchargés » list was
     * re-opened on EVERY published `version`, and the worker publishes one per
     * progress tick (about one a second while a title downloads). Only a title
     * landing or going (`downloadedVersion`) changes its rows.
     *
     * Measured: 10 progress ticks then one landing = **2** opens (the first and
     * the landing's). Old code: 12.
     */
    @Test
    fun progress_ticks_do_not_reopen_the_downloads_list() {
        port.stateFlow.value = offlineState(version = 1uL, done = 10u, failed = 0u, running = true)
        port.handle = uniffi.nz_ffi.ListHandle(uniffi.nz_ffi.NoHandle)
        val (model, _) = model()
        model.start()
        model.openDownloads()
        for (tick in 2uL..11uL) {
            port.publish(offlineState(version = tick, done = 10u, failed = 0u, running = true))
        }
        assertEquals("ten ticks, the list opened once", 1, port.calls.count { it == "downloads" })
        port.publish(
            offlineState(version = 12uL, done = 11u, failed = 0u, running = true, downloadedVersion = 1uL),
        )
        assertEquals("a title landed: re-read once", 2, port.calls.count { it == "downloads" })
    }

    /**
     * Defect 3: a set that was running and settles SAYS what it did, in the
     * SPA's words (`lib/actions.js`): one title « « X » disponible hors-ligne »,
     * a set « N titre(s) téléchargé(s) », and a failure « ok/N téléchargé(s) »
     * with its cause and « Réessayer » (which retries that set). A pause says
     * nothing, and neither does the first state read. Old code: no toast at all.
     */
    @Test
    fun a_set_that_settles_says_what_it_did() {
        port.stateFlow.value = offlineState(version = 1uL, done = 10u, failed = 0u, running = true)
        val (model, toasts) = model()
        model.start()
        assertTrue("the first read says nothing", toasts.isEmpty())

        port.publish(offlineState(version = 2uL, done = 199u, failed = 1u, running = false))
        val (text, label, run) = toasts.single()
        assertEquals("199/200 téléchargé(s) : Titre 7 — le serveur prépare ce titre", text)
        assertEquals("Réessayer", label)
        run!!.invoke()
        assertEquals("retry:playlist:42", port.calls.last { it.startsWith("retry") })

        toasts.clear()
        port.publish(offlineState(version = 3uL, done = 199u, failed = 0u, running = true))
        port.publish(offlineState(version = 4uL, done = 200u, failed = 0u, running = false))
        assertEquals("200 titre(s) téléchargé(s)", toasts.single().first)

        toasts.clear()
        val one = { running: Boolean, done: UInt ->
            emptyState().copy(
                version = if (running) 5uL else 6uL,
                sets = listOf(
                    uniffi.nz_ffi.SetProgress(
                        context = "track:3135556", title = "Nuit blanche", kind = "track", id = "3135556",
                        done = done, total = 1u, failed = 0u, running = running, paused = false,
                        failures = emptyList(),
                    ),
                ),
            )
        }
        port.publish(one(true, 0u))
        port.publish(one(false, 1u))
        assertEquals("« Nuit blanche » disponible hors-ligne", toasts.single().first)
    }

    /** The running title's bytes reach the state, for its button (defect 3). */
    @Test
    fun the_running_title_reaches_its_context() {
        val running = uniffi.nz_ffi.RunningDownload("3135556", "Nuit blanche", listOf("track:3135556"), 512uL * 1024u, 0uL)
        port.stateFlow.value = offlineState(version = 1uL, running = true).copy(running = running)
        val (model, _) = model()
        model.start()
        assertEquals(running, model.state.value.runningFor("track:3135556"))
        assertNull("another context does not wait for it", model.state.value.runningFor("album:7"))
        assertEquals("512 Ko", bytesText(running))
        assertEquals("42 %", bytesText(running.copy(bytes = 42uL, total = 100uL)))
    }
}
