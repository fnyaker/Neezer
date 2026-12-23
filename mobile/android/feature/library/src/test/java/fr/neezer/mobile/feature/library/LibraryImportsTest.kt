package fr.neezer.mobile.feature.library

import fr.neezer.mobile.bridge.NzForeground
import kotlinx.coroutines.ExperimentalCoroutinesApi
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
import uniffi.nz_ffi.NzException
import uniffi.nz_ffi.UploadOutcomeData

/**
 * « Importer des fichiers audio » and « Synchroniser depuis Deezer »
 * (`LibraryImports`): one request per file, the web's toasts plus each failure's
 * cause, every staged copy removed, and the sync followed to its end.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LibraryImportsTest {
    private class FakePort : ImportPort {
        val uploads = mutableListOf<Pair<String, String>>()
        val answers = ArrayDeque<() -> UploadOutcomeData>()
        var starts = 0
        var statuses = 0
        var runningFor = 0

        override suspend fun uploadFile(path: String, name: String): UploadOutcomeData {
            uploads += path to name
            return answers.removeFirst()()
        }

        override suspend fun deezerSyncStart() {
            starts++
        }

        override suspend fun deezerSyncRunning(): Boolean {
            statuses++
            return statuses <= runningFor
        }
    }

    private class FakeStaging(private val unreadable: Set<Int> = emptySet()) : UploadStaging {
        val staged = mutableListOf<Staged>()
        val discarded = mutableListOf<Staged>()

        override suspend fun stage(ref: String, index: Int): Staged {
            if (index in unreadable) throw java.io.IOException("le fichier n'a pas pu être ouvert")
            return Staged("/cache/uploads/pick-$index", ref.substringAfterLast('/')).also { staged += it }
        }

        override fun discard(staged: Staged) {
            discarded += staged
        }
    }

    private fun TestScope.imports(toasts: MutableList<String>): LibraryImports {
        val dispatcher = StandardTestDispatcher(testScheduler)
        return LibraryImports(scope = this, io = dispatcher, toast = { toasts += it })
    }

    /**
     * Five files: three imported, one the server set aside (a format it does not
     * read), one refused at 413. Five requests, one per file; the toasts say
     * what was imported, what was set aside, and which file failed and why;
     * every staged copy is removed, the failed one too.
     */
    @Test
    fun fiveFilesAreFiveRequestsAndEachFailureSaysItsCause() = runTest {
        val toasts = mutableListOf<String>()
        val port = FakePort()
        val ok = { UploadOutcomeData(1u, emptyList(), false) }
        port.answers += listOf(
            ok,
            { UploadOutcomeData(0u, listOf("notes.txt"), false) },
            ok,
            { throw NzException.Server(413u, "too large") },
            ok,
        )
        val staging = FakeStaging()
        val imports = imports(toasts)
        val refs = listOf("a.flac", "notes.txt", "c.mp3", "big.flac", "e.ogg").map { "content://picker/$it" }

        imports.upload(port, staging, refs)
        assertEquals(LibraryImports.Upload(0, 5), imports.state.value.upload)
        advanceUntilIdle()

        assertEquals(5, port.uploads.size)
        assertEquals(listOf("a.flac", "notes.txt", "c.mp3", "big.flac", "e.ogg"), port.uploads.map { it.second })
        assertEquals(staging.staged, staging.discarded)
        assertEquals(
            listOf(
                "3 fichiers importés",
                "1 ignoré (format non géré)",
                "Échec de l'import de « big.flac » : fichier trop volumineux (limite du serveur)",
            ),
            toasts,
        )
        assertNull(imports.state.value.upload)
        assertEquals(LibraryImports.Change.Files, imports.state.value.lastChange?.first)
    }

    /** A file the picker's provider cannot open costs that file, not the run. */
    @Test
    fun anUnreadableFileIsNamedByItsCauseAndTheOthersGoOn() = runTest {
        val toasts = mutableListOf<String>()
        val port = FakePort()
        port.answers += { UploadOutcomeData(1u, emptyList(), false) }
        val imports = imports(toasts)

        imports.upload(port, FakeStaging(unreadable = setOf(0)), listOf("content://x/1", "content://x/2"))
        advanceUntilIdle()

        assertEquals(1, port.uploads.size)
        assertEquals(
            listOf("1 fichier importé", "Échec de l'import de le fichier n'a pas pu être ouvert"),
            toasts,
        )
    }

    /** MOBILEKT04-23: every failure is named, not only the first. */
    @Test
    fun everyFailureIsNamed() {
        assertEquals(
            listOf("Échec de l'import de 2 fichiers. « a.flac » : trop gros · « b.flac » : illisible"),
            uploadToasts(0, emptyList(), quotaExceeded = false, failures = listOf("« a.flac » : trop gros", "« b.flac » : illisible")),
        )
    }

    /**
     * MOBILEKT04-24: a status that cannot be read is not « Bibliothèque à jour »;
     * nor is it the end: the web asks again until five IN A ROW failed.
     */
    @Test
    fun aSyncSurvivesLostStatusesAndNeverClaimsToBeDone() = runTest {
        // What each status answers: null fails.
        fun port(vararg answers: Boolean?) = object : ImportPort {
            var asked = 0
            override suspend fun uploadFile(path: String, name: String) = error("unused")
            override suspend fun deezerSyncStart() = Unit
            override suspend fun deezerSyncRunning(): Boolean =
                answers[asked++] ?: throw IllegalStateException("réseau coupé")
        }
        val toasts = mutableListOf<String>()
        val lost = port(null, null, null, null, true, null, null, null, null, null)
        val unknown = imports(toasts)
        unknown.syncDeezer(lost)
        advanceUntilIdle()

        assertEquals("an answer starts the count again", 10, lost.asked)
        assertEquals("Synchronisation : état inconnu — réseau coupé", toasts.last())
        assertNull(unknown.state.value.lastChange)
        assertFalse(unknown.state.value.syncing)

        val weak = port(null, null, false)
        val done = imports(toasts)
        done.syncDeezer(weak)
        advanceUntilIdle()
        assertEquals("Bibliothèque à jour", toasts.last())
        assertEquals(LibraryImports.Change.Account, done.state.value.lastChange?.first)
    }

    /** The quota's own toast wins over the « ignored » one, as on the web. */
    @Test
    fun aQuotaHitSaysSo() {
        assertEquals(
            listOf("Quota d'upload atteint : certains fichiers ont été refusés."),
            uploadToasts(0, listOf("a.flac"), quotaExceeded = true, failures = emptyList()),
        )
    }

    /** A second press while files are going is ignored: one run, no double import. */
    @Test
    fun aSecondPressDuringAnUploadIsIgnored() = runTest {
        val port = FakePort()
        repeat(2) { port.answers += { UploadOutcomeData(1u, emptyList(), false) } }
        val imports = imports(mutableListOf())

        imports.upload(port, FakeStaging(), listOf("content://x/1"))
        imports.upload(port, FakeStaging(), listOf("content://x/2"))
        advanceUntilIdle()

        assertEquals(listOf("1"), port.uploads.map { it.second })
    }

    /**
     * The sync: one start, then one status every 3 s until the server says it
     * is done — a 9 s sync is 1 + 3 requests, never a tight loop — then « à jour ».
     */
    @Test
    fun aSyncIsFollowedEveryThreeSecondsToItsEnd() = runTest {
        val toasts = mutableListOf<String>()
        val port = FakePort().apply { runningFor = 2 }
        val imports = imports(toasts)

        imports.syncDeezer(port)
        runCurrent()
        assertTrue(imports.state.value.syncing)
        assertEquals(1, port.starts)
        advanceTimeBy(3_001)
        assertEquals(1, port.statuses)
        advanceUntilIdle()

        assertEquals(1, port.starts)
        assertEquals(3, port.statuses)
        assertEquals(listOf("Synchronisation Deezer lancée…", "Bibliothèque à jour"), toasts)
        assertFalse(imports.state.value.syncing)
        assertEquals(LibraryImports.Change.Account, imports.state.value.lastChange?.first)
    }

    /**
     * A refused start says its cause and changes nothing. (An `NzException`'s
     * words come from the core's `nzErrorText`, which a JVM test cannot load:
     * the cause here is a plain exception carrying the server's message.)
     */
    @Test
    fun aRefusedSyncSaysWhy() = runTest {
        val toasts = mutableListOf<String>()
        val port = object : ImportPort {
            override suspend fun uploadFile(path: String, name: String) = error("unused")
            override suspend fun deezerSyncStart() = throw IllegalStateException("aucun compte de synchronisation")
            override suspend fun deezerSyncRunning() = false
        }
        val imports = imports(toasts)

        imports.syncDeezer(port)
        advanceUntilIdle()

        assertEquals(listOf("Échec de la synchronisation : aucun compte de synchronisation"), toasts)
        assertFalse(imports.state.value.syncing)
        assertNull(imports.state.value.lastChange)
    }

    /** The sync is followed on screen only: away, no request; back, one read at once and its end said. */
    @Test
    fun aSyncIsNotPolledInTheBackground() = runTest {
        val toasts = mutableListOf<String>()
        val port = FakePort()
        val imports = imports(toasts)
        imports.syncDeezer(port)
        runCurrent()
        try {
            NzForeground.report(false)
            advanceTimeBy(10 * 60_000L)
            runCurrent()
            assertEquals("away (old: read, and its toast lost)", 0, port.statuses)
            assertEquals(listOf("Synchronisation Deezer lancée…"), toasts)
            NzForeground.report(true)
            runCurrent()
            assertEquals(1, port.statuses)
            assertEquals("Bibliothèque à jour", toasts.last())
        } finally {
            NzForeground.report(true)
        }
    }

    /**
     * The person signs out mid-upload: no request more, the head no longer says
     * « Import… » to the next one, nothing is said to them, no copy stays.
     */
    @Test
    fun anAccountThatLeavesTakesItsUploadAlong() = runTest {
        val toasts = mutableListOf<String>()
        val account = kotlinx.coroutines.CoroutineScope(StandardTestDispatcher(testScheduler))
        val imports = LibraryImports(account, StandardTestDispatcher(testScheduler), { toasts += it })
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        val asked = mutableListOf<String>()
        val port = object : ImportPort {
            override suspend fun uploadFile(path: String, name: String): UploadOutcomeData {
                asked += name
                gate.await()
                error("never answered")
            }

            override suspend fun deezerSyncStart() = Unit
            override suspend fun deezerSyncRunning() = true
        }
        val staging = FakeStaging()
        imports.upload(port, staging, listOf("content://a.flac", "content://b.flac"))
        imports.syncDeezer(port)
        runCurrent()
        assertTrue(imports.state.value.busy)
        toasts.clear()

        account.coroutineContext[kotlinx.coroutines.Job]!!.children.forEach { it.cancel() }
        advanceUntilIdle()
        assertFalse(imports.state.value.busy)
        assertNull(imports.state.value.upload)
        assertEquals(listOf("a.flac"), asked)
        assertEquals("the copy goes with it", staging.staged, staging.discarded)
        assertEquals(emptyList<String>(), toasts)
    }
}
