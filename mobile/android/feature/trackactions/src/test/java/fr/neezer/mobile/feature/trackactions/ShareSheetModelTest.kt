package fr.neezer.mobile.feature.trackactions

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.nz_ffi.NzException
import uniffi.nz_ffi.TrackShareData

/**
 * The share sheet's rules, counted (`ShareSheet.svelte`): opening it costs ONE
 * read and mints nothing, the first « Partager le lien » mints once, a revocation
 * asks first, a refusal says WHY in the web's words, and a whole file goes
 * through the process's job with the web's file name.
 */
class ShareSheetModelTest {

    class FakePort : SharePort {
        val calls = mutableListOf<String>()
        var live: TrackShareData? = null
        var failLink: Exception? = null
        var failCreate: Exception? = null
        var failRevoke: Exception? = null
        var failFile: Exception? = null
        val files = mutableListOf<Triple<String, String?, String>>()

        override suspend fun link(key: String): TrackShareData? {
            calls += "GET $key"
            failLink?.let { throw it }
            return live
        }

        override suspend fun createLink(key: String): TrackShareData {
            calls += "POST $key"
            failCreate?.let { throw it }
            return (live ?: sample("tok")).also { live = it }
        }

        override suspend fun revoke(linkId: String) {
            calls += "DELETE $linkId"
            failRevoke?.let { throw it }
            live = null
        }

        override suspend fun downloadFile(key: String, fmt: String?, path: String): Long {
            calls += "FILE $key ${fmt ?: "orig"}"
            failFile?.let { throw it }
            files += Triple(key, fmt, path)
            return 42
        }

        companion object {
            fun sample(token: String) = TrackShareData(
                id = "share-$token",
                url = "https://neezer.local/t/$token",
                expiry = "Sans expiration",
                listened = "Pas encore écouté",
            )
        }
    }

    class FakeFs : ShareFileSystem {
        val log = mutableListOf<String>()
        var sendable = true
        override fun scratch(): String = "/files/shares/scratch-1".also { log += "scratch" }
        override fun outbox(name: String): String = "/cache/shared/titles/$name".also { log += "outbox $name" }
        override fun copy(from: String, to: String) {
            log += "copy $from -> $to"
        }
        override fun discard(to: String) {
            log += "discard $to"
        }
        override fun delete(path: String) {
            log += "delete $path"
        }
        override fun send(path: String, mime: String, title: String): Boolean {
            log += "send $path $mime"
            return sendable
        }
    }

    private class Harness(
        val port: FakePort = FakePort(),
        val fs: FakeFs = FakeFs(),
        source: String = "deezer",
        val copies: Boolean = true,
    ) {
        val toasts = mutableListOf<String>()
        val copied = mutableListOf<String>()
        val sharer = RecordingSharer()
        val files = ShareFileJobs(
            scope = CoroutineScope(Dispatchers.Unconfined),
            fs = fs,
            io = Dispatchers.Unconfined,
            toast = { toasts += it },
            causeText = { it.message ?: it::class.java.simpleName },
        )
        val model = ShareSheetModel(
            row = TrackActionsFixtures.row(title = "Sinnerman", source = source),
            port = port,
            files = files,
            sharer = sharer,
            copy = { copied += it; copies },
            scope = CoroutineScope(Dispatchers.Unconfined),
            io = Dispatchers.Unconfined,
            toast = { toasts += it },
            causeText = { it.message ?: it::class.java.simpleName },
        )
    }

    @Test
    fun openingReadsTheLinkOnceAndMintsNothing() {
        val harness = Harness()
        val state = harness.model.state.value
        assertEquals(ShareSheetModel.Mode.Link, state.mode)
        assertEquals(listOf("GET ${TrackActionsFixtures.ID}"), harness.port.calls)
        assertNull("no link yet: « Ce titre n'a pas encore de lien public. »", state.link)
        assertFalse(state.linkLoading)
    }

    @Test
    fun theFirstShareMintsOnceAndTheSecondReusesIt() {
        val harness = Harness()
        harness.model.shareLink()
        harness.model.shareLink()
        assertEquals(
            listOf("GET ${TrackActionsFixtures.ID}", "POST ${TrackActionsFixtures.ID}"),
            harness.port.calls,
        )
        assertEquals(2, harness.sharer.shared.size)
        assertEquals("https://neezer.local/t/tok", harness.sharer.shared[0].first)
        assertEquals("Partager « Sinnerman »", harness.sharer.shared[0].second)
        assertEquals("share-tok", harness.model.state.value.link?.id)
    }

    @Test
    fun copyPutsTheAddressOnTheClipboardAndSaysSo() {
        val port = FakePort().apply { live = FakePort.sample("abc") }
        val harness = Harness(port = port)
        harness.model.copyLink()
        assertEquals(listOf("https://neezer.local/t/abc"), harness.copied)
        assertEquals("Lien copié", harness.toasts.last())
        val refused = Harness(port = FakePort().apply { live = FakePort.sample("abc") }, copies = false)
        refused.model.copyLink()
        assertEquals("Copie impossible", refused.toasts.last())
    }

    @Test
    fun aRevocationAsksFirstThenCutsTheLinkInOneRequest() {
        val port = FakePort().apply { live = FakePort.sample("abc") }
        val harness = Harness(port = port)
        harness.model.askRevoke()
        assertTrue(harness.model.state.value.confirmRevoke)
        assertEquals("nothing is sent before the confirmation", 1, port.calls.size)
        harness.model.cancelRevoke()
        assertFalse(harness.model.state.value.confirmRevoke)
        harness.model.askRevoke()
        harness.model.revoke()
        assertEquals("DELETE share-abc", port.calls.last())
        assertEquals(2, port.calls.size)
        assertNull(harness.model.state.value.link)
        assertFalse(harness.model.state.value.confirmRevoke)
        assertEquals("Lien révoqué", harness.toasts.last())
    }

    @Test
    fun aRefusedLinkSaysWhyInTheWebsWords() {
        val notArchived = Harness(port = FakePort().apply { failLink = NzException.Server(409u, "not archived") })
        assertEquals(
            "Ce titre n'est pas encore archivé : lancez-le une fois, puis réessayez.",
            notArchived.model.state.value.linkError,
        )
        val busy = Harness()
        busy.port.failCreate = NzException.Server(429u, "slow down")
        busy.model.shareLink()
        assertEquals("Trop de demandes — réessayez dans un instant.", busy.toasts.last())
        assertEquals(0, busy.sharer.shared.size)
        assertFalse(busy.model.state.value.linkBusy)
        assertEquals("Ce titre ne vous est plus accessible.", shareFailure(NzException.Server(404u, "")))
        assertEquals(
            "Le serveur n'a pas pu préparer le titre. Réessayez plus tard.",
            shareFailure(NzException.Server(503u, "")),
        )
        assertNull(shareFailure(IllegalStateException("x")))
    }

    @Test
    fun anEpisodeOpensOnTheFileWithoutAReadAndOffersNoMp3Transcode() {
        val harness = Harness(source = "podcast")
        assertEquals(ShareSheetModel.Mode.Full, harness.model.state.value.mode)
        assertEquals(emptyList<String>(), harness.port.calls)
        assertEquals(listOf("MP3 d'origine", "AAC"), harness.model.formats.map { it.label })
        harness.model.setMode(ShareSheetModel.Mode.Link)
        assertEquals(ShareSheetModel.Mode.Full, harness.model.state.value.mode)
        assertEquals("Ascenseur - Sinnerman.mp3", harness.model.fileName())
    }

    @Test
    fun theFileNameIsTheWebsWithoutWhatAFileSystemRefuses() {
        val row = TrackActionsFixtures.row(title = "A/B: \"live\"?")
        assertEquals("Ascenseur - A_B_ _live__.flac", shareFileName(row, null))
        assertEquals("Ascenseur - A_B_ _live__.m4a", shareFileName(row, "m4a"))
        assertEquals("audio/flac", shareMime("x.flac"))
        assertEquals("audio/mpeg", shareMime("x.mp3"))
        assertEquals("audio/mp4", shareMime("x.m4a"))
    }

    @Test
    fun aSavedFileIsFetchedCopiedThenItsScratchRemoved() {
        val harness = Harness()
        harness.model.setFormat(harness.model.formats[1])
        harness.model.save("content://docs/1")
        assertEquals("FILE ${TrackActionsFixtures.ID} mp3", harness.port.calls.last())
        assertEquals(
            listOf(
                "scratch",
                "copy /files/shares/scratch-1 -> content://docs/1",
                "delete /files/shares/scratch-1",
                "delete /files/shares/scratch-1.part",
            ),
            harness.fs.log,
        )
        assertEquals(listOf("Téléchargement lancé", "« Ascenseur - Sinnerman.mp3 » enregistré"), harness.toasts)
        assertNull("the job ended", harness.files.state.value)
    }

    @Test
    fun aFailedSaveRemovesTheEmptyDocumentAndSaysWhy() {
        val harness = Harness()
        harness.port.failFile = NzException.Server(409u, "not archived")
        harness.model.save("content://docs/2")
        assertTrue(harness.fs.log.contains("discard content://docs/2"))
        assertFalse(harness.fs.log.any { it.startsWith("copy") })
        assertEquals(
            "Échec du téléchargement : Ce titre n'est pas encore archivé : lancez-le une fois, puis réessayez.",
            harness.toasts.last(),
        )
        assertNull(harness.files.state.value)
    }

    @Test
    fun aSentFileTravelsUnderItsOwnNameAndType() {
        val harness = Harness()
        harness.model.setFormat(harness.model.formats[2])
        harness.model.send()
        assertEquals("FILE ${TrackActionsFixtures.ID} m4a", harness.port.calls.last())
        assertEquals(
            listOf(
                "outbox Ascenseur - Sinnerman.m4a",
                "send /cache/shared/titles/Ascenseur - Sinnerman.m4a audio/mp4",
            ),
            harness.fs.log,
        )
        assertTrue("no toast on a send the system took", harness.toasts.isEmpty())
        harness.fs.sendable = false
        harness.model.send()
        assertEquals("Aucune application ne peut recevoir ce fichier.", harness.toasts.last())
    }

    @Test
    fun aSecondPressWhileAFileIsPreparedIsIgnored() {
        val port = FakePort()
        val jobs = ShareFileJobs(
            scope = CoroutineScope(Dispatchers.Unconfined),
            fs = FakeFs(),
            io = Dispatchers.Unconfined,
            toast = {},
            causeText = { "" },
        )
        // A job that never ends: the download suspends forever.
        val stuck = object : SharePort by port {
            override suspend fun downloadFile(key: String, fmt: String?, path: String): Long {
                port.calls += "FILE"
                kotlinx.coroutines.awaitCancellation()
            }
        }
        jobs.send(stuck, "1", null, "a.flac", "t")
        jobs.send(stuck, "1", null, "a.flac", "t")
        jobs.save(stuck, "1", null, "a.flac", "content://x")
        assertEquals(listOf("FILE"), port.calls)
        val running: StateFlow<ShareFileJobs.Running?> = jobs.state
        assertEquals(ShareFileJobs.Running("1", send = true, fileName = "a.flac"), running.value)
    }
}
