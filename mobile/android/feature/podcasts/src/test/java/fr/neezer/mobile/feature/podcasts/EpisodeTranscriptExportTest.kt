package fr.neezer.mobile.feature.podcasts

import fr.neezer.mobile.feature.playlist.ArchiveDestination
import fr.neezer.mobile.feature.playlist.FileArchiveScratch
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * One episode's « Exporter » (`TranscriptPanel.svelte`) on the JVM: the web's
 * four formats in its words, the file named after the episode, and the REAL
 * [EpisodeTranscriptExporter] over a REAL scratch directory with a fake core
 * that writes `<path>.part` then renames it (`nz-api`'s `download_to`) and a
 * fake SAF document. Counts, not times: ONE core call per choice, nothing left
 * in the scratch, the web's refusal toast with its cause.
 * Failed before: the native episode panel had no per-episode export.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class EpisodeTranscriptExportTest {
    private val root: File = Files.createTempDirectory("nz-episode-transcript").toFile()
    private val scratchDir = File(root, "transcript-exports")
    private val documents = File(root, "documents").apply { mkdirs() }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    /** The core: the rendered text into `<path>.part`, then the rename. */
    private class FakeCore(
        private val body: ByteArray = SRT,
        private val failure: Exception? = null,
        private val gate: CompletableDeferred<Unit>? = null,
    ) : EpisodeTranscriptExportService {
        val calls = mutableListOf<String>()

        override suspend fun export(episodeId: String, fmt: String, path: String): ULong {
            calls += "$episodeId|$fmt"
            gate?.await()
            failure?.let { throw it }
            val part = File("$path.part")
            part.writeBytes(body)
            check(part.renameTo(File(path)))
            return body.size.toULong()
        }
    }

    /** The SAF document: a file under `documents/`, named by the `Uri` string. */
    private inner class FakeDocument : ArchiveDestination {
        val discarded = mutableListOf<String>()

        fun file(to: String) = File(documents, to.substringAfterLast('/'))

        override fun copy(from: String, to: String, progress: (Long) -> Unit) {
            val bytes = File(from).readBytes()
            file(to).writeBytes(bytes)
            progress(bytes.size.toLong())
        }

        override fun name(to: String): String = file(to).name

        override fun discard(to: String) {
            discarded += to
            file(to).delete()
        }
    }

    private inner class Harness(test: TestScope) {
        val dispatcher = StandardTestDispatcher(test.testScheduler)
        val scope = CoroutineScope(dispatcher)
        val document = FakeDocument()
        val toasts = mutableListOf<String>()
        val exporter = EpisodeTranscriptExporter(
            scratch = FileArchiveScratch(scratchDir),
            destination = document,
            scope = scope,
            io = dispatcher,
            toast = { toasts += it },
        )

        fun close() = scope.cancel()
    }

    private fun scratchLeft(): List<String> = scratchDir.listFiles()?.map { it.name }.orEmpty()

    @Test
    fun theMenuOffersTheWebsFourFormatsInItsWords() {
        val root = System.getProperty("nz.repoRoot") ?: error("nz.repoRoot is not set (see build.gradle.kts)")
        val panel = File(root, "webapp/src/components/TranscriptPanel.svelte").readText()
        val block = panel.substringAfter("const EXPORT_FORMATS = [").substringBefore("];")
        val web = Regex("""\{\s*id:\s*"([a-z]+)",\s*label:\s*"([^"]+)"\s*\}""")
            .findAll(block)
            .map { EpisodeTranscriptFormat(it.groupValues[1], it.groupValues[2]) }
            .toList()
        assertEquals(4, web.size)
        assertEquals(web, EPISODE_TRANSCRIPT_FORMATS)
    }

    @Test
    fun theFileIsNamedAfterTheEpisodeWithTheChosenExtension() {
        assertEquals(
            "Épisode 1 · La maison des histoires.srt",
            episodeTranscriptFileName("Épisode 1 · La maison des histoires", "srt"),
        )
        assertEquals("Avant_après_ « 2 ».vtt", episodeTranscriptFileName("Avant/après: « 2 »", "vtt"))
        assertEquals("Export.md", episodeTranscriptFileName("  ", "md"))
        assertEquals("Le podcast.zip.txt", episodeTranscriptFileName("Le podcast.zip", "txt"))
        assertEquals("application/octet-stream", TRANSCRIPT_FILE_MIME)
    }

    @Test
    fun aRefusalSaysTheWebsSentenceWithItsCause() {
        assertEquals(
            "Export impossible : pas encore de transcription.",
            episodeTranscriptRefusal("pas encore de transcription"),
        )
        assertEquals("Export impossible : serveur injoignable.", episodeTranscriptRefusal("serveur injoignable."))
        assertEquals("Export impossible : refusé par le serveur.", episodeTranscriptRefusal(" "))
    }

    @Test
    fun aChosenFormatIsOneCoreCallSavedIntoTheDocumentAndNothingLeftBehind() = runTest {
        val harness = Harness(this)
        val core = FakeCore()
        val to = "content://documents/document/Episode.srt"
        assertTrue(harness.exporter.start(core, "ep-1", "srt", "Episode.srt", to))
        assertNotNull(harness.exporter.state.value)
        advanceUntilIdle()
        assertEquals(listOf("ep-1|srt"), core.calls)
        assertEquals(SRT.decodeToString(), harness.document.file(to).readText())
        assertEquals(listOf("Episode.srt enregistré"), harness.toasts)
        assertTrue(harness.document.discarded.isEmpty())
        assertEquals(emptyList<String>(), scratchLeft())
        assertNull(harness.exporter.state.value)
        harness.close()
    }

    @Test
    fun aRefusalToastsItsCauseAndDropsTheEmptyDocument() = runTest {
        val harness = Harness(this)
        val core = FakeCore(failure = IllegalStateException("pas encore de transcription"))
        val to = "content://documents/document/Episode.txt"
        harness.document.file(to).writeText("")
        assertTrue(harness.exporter.start(core, "ep-2", "txt", "Episode.txt", to))
        advanceUntilIdle()
        assertEquals(1, core.calls.size)
        assertEquals(listOf("Export impossible : pas encore de transcription."), harness.toasts)
        assertEquals(listOf(to), harness.document.discarded)
        assertFalse(harness.document.file(to).exists())
        assertEquals(emptyList<String>(), scratchLeft())
        assertNull(harness.exporter.state.value)
        harness.close()
    }

    @Test
    fun aSecondChoiceWhileOneIsWrittenIsRefusedWithoutARequest() = runTest {
        val harness = Harness(this)
        val gate = CompletableDeferred<Unit>()
        val core = FakeCore(gate = gate)
        assertTrue(harness.exporter.start(core, "ep-3", "md", "A.md", "content://d/A.md"))
        runCurrent()
        assertFalse(harness.exporter.start(core, "ep-3", "vtt", "A.vtt", "content://d/A.vtt"))
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf("ep-3|md"), core.calls)
        assertEquals(listOf("A.md enregistré"), harness.toasts)
        assertTrue(harness.exporter.start(core, "ep-3", "vtt", "A.vtt", "content://d/A.vtt"))
        advanceUntilIdle()
        assertEquals(listOf("ep-3|md", "ep-3|vtt"), core.calls)
        harness.close()
    }

    private companion object {
        val SRT = "1\n00:00:00,000 --> 00:00:15,000\nLigne 1.\n".encodeToByteArray()
    }
}
