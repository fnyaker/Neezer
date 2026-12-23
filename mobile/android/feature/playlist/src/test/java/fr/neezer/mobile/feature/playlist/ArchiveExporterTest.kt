package fr.neezer.mobile.feature.playlist

import java.io.File
import java.io.IOException
import java.nio.file.Files
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.nz_ffi.PlaylistExportFormats
import uniffi.nz_ffi.PlaylistExportJob
import uniffi.nz_ffi.PlaylistServices
import uniffi.nz_ffi.PlaylistShareLink

/**
 * « Télécharger le ZIP » on the JVM: the REAL [ArchiveExporter] over a REAL
 * scratch directory ([FileArchiveScratch] on a temp dir), a fake core that writes
 * `<path>.part` one 1 MiB chunk per virtual second and renames it when complete
 * (`nz-api`'s `download_to`), and a fake SAF document that records what reached it.
 *
 * Counts and bytes, on a VIRTUAL clock (worker rule 6): the poll is read at
 * 500 ms, 1 500 ms…, never slept.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ArchiveExporterTest {
    private val root: File = Files.createTempDirectory("nz-archive").toFile()
    private val scratchDir = File(root, "exports")
    private val documents = File(root, "documents").apply { mkdirs() }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    private inner class Harness(test: TestScope, chunks: Int = 3, failAfter: Int? = null) {
        val dispatcher = StandardTestDispatcher(test.testScheduler)
        val scope = CoroutineScope(dispatcher)
        val core = ChunkedCore(chunks, failAfter)
        val destination = FakeDocument()
        val toasts = mutableListOf<String>()
        var retry: (() -> Unit)? = null
        val exporter = ArchiveExporter(
            scratch = FileArchiveScratch(scratchDir),
            destination = destination,
            scope = scope,
            io = dispatcher,
            toast = { text, action ->
                toasts += text
                retry = action
            },
        )

        fun close() = scope.cancel()
    }

    /** The core: one 1 MiB chunk into `<path>.part` per virtual second, then the rename. */
    private class ChunkedCore(private val chunks: Int, private val failAfter: Int?) : ExportService {
        val calls = mutableListOf<String>()
        var paths = mutableListOf<String>()

        override suspend fun exportArchive(kind: String, id: String, fmt: String, path: String): ULong {
            calls += "$kind|$id|$fmt"
            paths += path
            val part = File("$path.part")
            repeat(chunks) { index ->
                part.appendBytes(ByteArray(CHUNK) { (index + 1).toByte() })
                if (failAfter != null && index + 1 == failAfter) throw IOException("disque plein")
                delay(1_000)
            }
            check(part.renameTo(File(path)))
            return (chunks.toLong() * CHUNK).toULong()
        }

        override suspend fun exportFormats(): PlaylistExportFormats = error("unused")
        override suspend fun services(): PlaylistServices = error("unused")
        override suspend fun export(service: String, kind: String, id: String, name: String, isPublic: Boolean): String =
            error("unused")
        override suspend fun exportJob(job: String): PlaylistExportJob = error("unused")
        override suspend fun exportListFile(kind: String, id: String, fmt: String): String = error("unused")
        override suspend fun shareLink(id: String): PlaylistShareLink? = error("unused")
        override suspend fun createShare(id: String): PlaylistShareLink = error("unused")
        override suspend fun revokeShare(id: String) = error("unused")
    }

    /** The SAF document: a file under `documents/`, named by the `Uri` string. */
    private inner class FakeDocument : ArchiveDestination {
        val discarded = mutableListOf<String>()
        val progress = mutableListOf<Long>()

        fun file(to: String) = File(documents, to.substringAfterLast('/'))

        override fun copy(from: String, to: String, progress: (Long) -> Unit) {
            val bytes = File(from).readBytes()
            file(to).writeBytes(bytes)
            this.progress += bytes.size.toLong()
            progress(bytes.size.toLong())
        }

        override fun name(to: String): String = file(to).name

        override fun discard(to: String) {
            discarded += to
        }
    }

    private fun scratchLeft(): List<String> = scratchDir.listFiles()?.map { it.name }.orEmpty()

    @Test
    fun oneJobWritesTheScratchThenCopiesItIntoTheDocument() = runTest {
        val h = Harness(this)
        try {
            assertTrue(h.exporter.start(h.core, ExportTarget.Favorites, "opus320", "content://docs/Favoris.zip"))
            advanceUntilIdle()

            assertEquals(listOf("favorites|me|opus320"), h.core.calls)
            // The core wrote into filesDir/exports, never into the document.
            assertTrue(h.core.paths.single().startsWith(scratchDir.absolutePath))
            val saved = h.destination.file("content://docs/Favoris.zip").readBytes()
            assertEquals(3 * CHUNK, saved.size)
            assertArrayEquals(ByteArray(CHUNK) { 3 }, saved.copyOfRange(2 * CHUNK, 3 * CHUNK))
            assertEquals(listOf("Favoris.zip enregistré"), h.toasts)
            assertNull(h.retry)
            assertEquals("no scratch file is left", emptyList<String>(), scratchLeft())
            assertNull(h.exporter.state.value)
            assertTrue(h.destination.discarded.isEmpty())
        } finally {
            h.close()
        }
    }

    /**
     * Any ZIP the core writes goes the same way: a show's transcripts through a
     * fetch of their own, into the same scratch, then the document, then the
     * toast — and the retry repeats THAT fetch, not a list's audio.
     */
    @Test
    fun aFetchOfItsOwnTakesTheSamePathAndItsRetryRepeatsIt() = runTest {
        val h = Harness(this)
        try {
            val asked = mutableListOf<String>()
            var fail = true
            val target = ExportTarget(kind = "transcripts", id = "7", title = "Les Histoires — Saison 1")
            assertTrue(
                h.exporter.start(target, "s1:srt", "content://docs/Histoires.zip") { path ->
                    asked += path
                    if (fail) throw IOException("hors ligne")
                    File(path).writeBytes(ByteArray(CHUNK) { 7 })
                    CHUNK.toULong()
                },
            )
            advanceUntilIdle()
            assertEquals(1, asked.size)
            assertTrue(asked.single().startsWith(scratchDir.absolutePath))
            assertEquals(listOf("Le ZIP n'a pas pu être enregistré : hors ligne"), h.toasts)
            assertTrue("a list's audio was never asked for", h.core.calls.isEmpty())

            fail = false
            h.retry!!.invoke()
            advanceUntilIdle()
            assertEquals(2, asked.size)
            assertEquals(CHUNK, h.destination.file("content://docs/Histoires.zip").readBytes().size)
            assertEquals("Histoires.zip enregistré", h.toasts.last())
            assertEquals(emptyList<String>(), scratchLeft())
        } finally {
            h.close()
        }
    }

    @Test
    fun theProgressLineReadsThePartFileEveryHalfSecond() = runTest {
        val h = Harness(this, chunks = 4)
        try {
            h.exporter.start(h.core, ExportTarget.Favorites, "flac", "content://docs/Favoris.zip")
            runCurrent()
            val first = h.exporter.state.value
            assertNotNull(first)
            assertEquals("Préparation du ZIP…", first!!.label)
            assertEquals(ArchiveJob.Stage.Receiving, first.stage)

            advanceTimeBy(501)
            assertEquals(CHUNK.toLong(), h.exporter.state.value!!.bytes)
            assertEquals("1,0 Mo reçus", h.exporter.state.value!!.label)

            advanceTimeBy(2_000) // t = 2 501: three chunks written, the 2 500 poll read them
            assertEquals(3L * CHUNK, h.exporter.state.value!!.bytes)
            assertEquals("3,0 Mo reçus", h.exporter.state.value!!.label)

            advanceUntilIdle()
            assertEquals(listOf(4L * CHUNK), h.destination.progress)
            assertNull(h.exporter.state.value)
        } finally {
            h.close()
        }
    }

    @Test
    fun cancelDropsTheScratchAndThePartAndWritesNothingToTheDocument() = runTest {
        val h = Harness(this, chunks = 10)
        try {
            h.exporter.start(h.core, ExportTarget.Favorites, "opus320", "content://docs/Favoris.zip")
            advanceTimeBy(2_501)
            val part = File(h.core.paths.single() + ".part")
            assertTrue("the core is mid-download", part.length() >= 2L * CHUNK)

            h.exporter.cancel()
            advanceUntilIdle()

            assertFalse(part.exists())
            assertFalse(File(h.core.paths.single()).exists())
            assertEquals(emptyList<String>(), scratchLeft())
            assertFalse("nothing reached the document", h.destination.file("content://docs/Favoris.zip").exists())
            assertEquals("the picker's empty document is removed", listOf("content://docs/Favoris.zip"), h.destination.discarded)
            assertEquals("a cancel is not a failure", emptyList<String>(), h.toasts)
            assertNull(h.exporter.state.value)
        } finally {
            h.close()
        }
    }

    @Test
    fun aFailureToastsItsCauseWithRetryAndLeavesNoScratch() = runTest {
        val h = Harness(this, chunks = 3, failAfter = 2)
        try {
            h.exporter.start(h.core, ExportTarget.Favorites, "opus320", "content://docs/Favoris.zip")
            advanceUntilIdle()

            assertEquals(listOf("Le ZIP n'a pas pu être enregistré : disque plein"), h.toasts)
            assertNotNull("« Réessayer »", h.retry)
            assertEquals(emptyList<String>(), scratchLeft())
            assertFalse(h.destination.file("content://docs/Favoris.zip").exists())
            assertNull(h.exporter.state.value)
            // G10: nobody tapped « Réessayer » while its toast was there.
            assertEquals(listOf("content://docs/Favoris.zip"), h.destination.discarded)

            // « Réessayer » runs the same export into the same document.
            h.retry!!.invoke()
            advanceUntilIdle()
            assertEquals(2, h.core.calls.size)
            assertEquals(2, h.toasts.size)
        } finally {
            h.close()
        }
    }

    @Test
    fun aSecondStartWhileOneRunsIsRefused() = runTest {
        val h = Harness(this)
        try {
            val playlist = ExportTarget(kind = "playlist", id = "42", title = "Route")
            assertTrue(h.exporter.start(h.core, ExportTarget.Favorites, "opus320", "content://docs/Favoris.zip"))
            runCurrent()
            assertFalse(h.exporter.start(h.core, playlist, "flac", "content://docs/Route.zip"))
            assertFalse(h.exporter.start(h.core, ExportTarget.Favorites, "flac", "content://docs/Favoris2.zip"))
            advanceUntilIdle()
            assertEquals("one Bulk export at a time", listOf("favorites|me|opus320"), h.core.calls)

            // Once it is done, the next one may start.
            assertTrue(h.exporter.start(h.core, playlist, "flac", "content://docs/Route.zip"))
            advanceUntilIdle()
            assertEquals(2, h.core.calls.size)
        } finally {
            h.close()
        }
    }

    @Test
    fun aKilledProcessLeftoverIsSweptBeforeTheNextJob() = runTest {
        scratchDir.mkdirs()
        File(scratchDir, "old.zip.part").writeBytes(ByteArray(10))
        val h = Harness(this, chunks = 1)
        try {
            h.exporter.start(h.core, ExportTarget.Favorites, "opus320", "content://docs/Favoris.zip")
            advanceUntilIdle()
            assertEquals(emptyList<String>(), scratchLeft())
        } finally {
            h.close()
        }
    }

    @Test
    fun theSuggestedNameIsTheTitleWithoutWhatAProviderRefuses() {
        assertEquals("Favoris.zip", archiveFileName("Favoris"))
        assertEquals("AC_DC _ Live_.zip", archiveFileName("AC/DC : Live?"))
        assertEquals("Export.zip", archiveFileName("  ..  "))
        assertEquals(124, archiveFileName("x".repeat(400)).length)
    }

    @Test
    fun theJobFollowsItsListNotItsTitle() {
        val job = ArchiveJob(target = ExportTarget("playlist", "42", "Route"), fmt = "flac", fileName = "Route.zip")
        assertTrue(job.isFor(ExportTarget("playlist", "42", "Route du soir")))
        assertFalse(job.isFor(ExportTarget.Favorites))
        assertEquals(
            "Enregistrement · 5,0 Mo sur 12 Mo",
            job.copy(stage = ArchiveJob.Stage.Saving, bytes = 5L * CHUNK, total = 12L * CHUNK).label,
        )
    }

    private companion object {
        const val CHUNK = 1024 * 1024
    }

    /** G10: a retry tapped in time keeps the document and writes it again. */
    @Test
    fun aRetryInTimeKeepsTheDocument() = runTest {
        val h = Harness(this, chunks = 3, failAfter = 2)
        try {
            h.exporter.start(h.core, ExportTarget.Favorites, "opus320", "content://docs/Favoris.zip")
            advanceTimeBy(2_000)
            assertNotNull("« Réessayer »", h.retry)
            h.retry!!.invoke()
            advanceTimeBy(1_000)
            assertEquals(2, h.core.calls.size)
            assertEquals(emptyList<String>(), h.destination.discarded)
            advanceUntilIdle()
            assertEquals("the second failure left alone goes", 1, h.destination.discarded.size)
        } finally {
            h.close()
        }
    }

    /**
     * The account leaves: the export stops wherever it is, its document and its
     * scratch go, and the next person's sheet shows no job.
     */
    @Test
    fun anAccountThatLeavesTakesItsExportAlong() = runTest {
        // While it receives, and once it failed (the document waits for a
        // « Réessayer » nobody will tap).
        for (failAfter in listOf(null, 1)) {
            val h = Harness(this, failAfter = failAfter)
            assertTrue(h.exporter.start(h.core, ExportTarget("playlist", "7", "Favoris"), "flac", "content://doc/F.zip"))
            advanceTimeBy(1_200)
            runCurrent()
            h.toasts.clear()
            h.scope.coroutineContext[kotlinx.coroutines.Job]!!.children.forEach { it.cancel() }
            runCurrent()
            assertNull("failed after $failAfter", h.exporter.state.value)
            assertEquals("failed after $failAfter", listOf("content://doc/F.zip"), h.destination.discarded)
            assertEquals("failed after $failAfter", emptyList<String>(), scratchLeft())
            assertEquals("failed after $failAfter", emptyList<String>(), h.toasts)
            h.close()
        }
    }
}
