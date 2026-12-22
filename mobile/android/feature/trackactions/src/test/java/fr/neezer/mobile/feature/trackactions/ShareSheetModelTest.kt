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
import uniffi.nz_ffi.ShareWaveformData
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

        override suspend fun revoke(key: String) {
            calls += "DELETE $key"
            failRevoke?.let { throw it }
            live = null
        }

        override suspend fun downloadFile(key: String, fmt: String?, path: String): Long {
            calls += "FILE $key ${fmt ?: "orig"}"
            failFile?.let { throw it }
            files += Triple(key, fmt, path)
            return 42
        }

        var wave = ShareWaveformData(peaks = listOf(0f, 0.5f, 1f, 0.25f), duration = 181.5)
        var failWave: Exception? = null
        var failClip: Exception? = null
        val clips = mutableListOf<String>()

        override suspend fun waveform(key: String): ShareWaveformData {
            calls += "WAVE $key"
            failWave?.let { throw it }
            return wave
        }

        /** An episode's markers, in seconds (the FFI's milliseconds, converted). */
        var marks: List<Double> = listOf(12.0, 95.5)
        var failMarks: Exception? = null

        override suspend fun episodeMarkers(episodeId: String): List<Double> {
            calls += "MARKS $episodeId"
            failMarks?.let { throw it }
            return marks
        }

        override suspend fun downloadClip(
            key: String,
            start: Double,
            end: Double,
            fmt: String,
            path: String,
            preview: Boolean,
        ): Long {
            val line = "CLIP $key ${"%.1f".format(java.util.Locale.ROOT, start)}-${"%.1f".format(java.util.Locale.ROOT, end)} $fmt ${if (preview) "user" else "bulk"} $path"
            calls += line
            clips += line
            failClip?.let { throw it }
            return 7
        }

        var failAudition: Exception? = null
        val auditions = mutableListOf<FakeSource>()

        override suspend fun openAudition(key: String, scratch: String): PreviewSource {
            calls += "STREAM $key $scratch"
            failAudition?.let { throw it }
            return FakeSource().also { auditions += it }
        }

        var gainAnswer: Double? = -9.0

        override suspend fun previewGain(key: String): Double? {
            calls += "GAIN $key"
            return gainAnswer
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

    class FakeSource : PreviewSource {
        var closed = 0
        override fun size(): Long = 1000
        override fun readAt(position: Long, size: Int): ByteArray = ByteArray(0)
        override fun close() {
            closed++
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
        override fun previewFile(): String = "/cache/preview/audition.part"
    }

    /** The preview's player, scripted: positions it reports, then the end. */
    open class FakePreview : ClipPreview {
        val log = mutableListOf<String>()
        var starts = true
        val positions = ArrayDeque<Double>()
        var released = 0
        override fun play(source: PreviewSource, fromSeconds: Double, volume: Float): Boolean {
            log += "play from ${"%.1f".format(java.util.Locale.ROOT, fromSeconds)} at ${"%.2f".format(java.util.Locale.ROOT, volume)}"
            return starts
        }
        override fun setVolume(volume: Float) {
            log += "volume ${"%.2f".format(java.util.Locale.ROOT, volume)}"
        }
        override fun pause() {
            log += "pause"
        }
        override open fun position(): Double? = positions.removeFirstOrNull()
        override fun release() {
            released++
        }
    }

    private class Harness(
        val port: FakePort = FakePort(),
        val fs: FakeFs = FakeFs(),
        source: String = "deezer",
        val copies: Boolean = true,
        val preview: FakePreview = FakePreview(),
        playhead: Double? = null,
        duration: UInt = 181u,
        tickMs: Long = 0,
        normalized: Boolean = false,
        choices: LastChoices = NoLastChoices,
    ) {
        val levels = mutableListOf<Double?>()
        var paused = 0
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
            row = TrackActionsFixtures.row(title = "Sinnerman", source = source).copy(durationS = duration),
            port = port,
            files = files,
            sharer = sharer,
            copy = { copied += it; copies },
            scope = CoroutineScope(Dispatchers.Unconfined),
            io = Dispatchers.Unconfined,
            toast = { toasts += it },
            causeText = { it.message ?: it::class.java.simpleName },
            preview = preview,
            choices = choices,
            playhead = { playhead },
            pauseMain = { paused++ },
            previewTickMs = tickMs,
            normalized = { normalized },
            level = { gain -> levels += gain; if (gain == null) 1f else 0.5f },
        )
    }

    /** The formats last used come back, per tab, and only while this title offers them. */
    @Test
    fun theLastFormatsComeBackAmongThoseTheTitleOffers() {
        val kept = mutableMapOf<String, String>()
        val choices = object : LastChoices {
            override fun read(name: String) = kept[name]
            override fun keep(name: String, value: String) {
                kept[name] = value
            }
        }
        fun formats(source: String) = Harness(source = source, choices = choices).model.state.value
            .let { it.format.fmt to it.clip.format.fmt }
        val first = Harness(choices = choices).model
        assertEquals("nothing kept: the archive, an MP3 clip", null to "mp3", formats("deezer"))
        first.setFormat(first.formats[1])
        first.setClipFormat(first.clipFormats[2])
        assertEquals("mp3" to "flac", formats("deezer"))
        assertEquals("an episode has no « MP3 320 »", null to "flac", formats("podcast"))
        first.setFormat(first.formats[0])
        assertEquals("orig", kept[LastChoices.SHARE_FULL])
        assertEquals(null to "flac", formats("deezer"))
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
        assertEquals("the title is named, the SPA's route", "DELETE ${TrackActionsFixtures.ID}", port.calls.last())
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
    fun anEpisodeOpensOnTheClipWithOneTimelineReadAndOffersNoMp3Transcode() {
        val harness = Harness(source = "podcast")
        assertEquals(ShareSheetModel.Mode.Clip, harness.model.state.value.mode)
        assertEquals(
            "no link read, one timeline, the markers once (`ShareSheet.svelte#loadEpisodeMarkers`)",
            listOf("WAVE ${TrackActionsFixtures.ID}", "MARKS ${TrackActionsFixtures.ID}"),
            harness.port.calls,
        )
        assertEquals(listOf(12.0, 95.5), harness.model.state.value.clip.markers)
        assertEquals(listOf("MP3 d'origine", "AAC"), harness.model.formats.map { it.label })
        harness.model.setMode(ShareSheetModel.Mode.Link)
        assertEquals(ShareSheetModel.Mode.Clip, harness.model.state.value.mode)
        harness.model.setMode(ShareSheetModel.Mode.Full)
        assertEquals("Ascenseur - Sinnerman.mp3", harness.model.fileName())
        harness.model.setMode(ShareSheetModel.Mode.Clip)
        assertEquals("the timeline is read once", 1, harness.port.calls.count { it.startsWith("WAVE") })
    }

    /** A title is not an episode: no markers read. A failed read leaves the timeline bare, silently. */
    @Test
    fun markersAreAnEpisodesOnlyAndANicety() {
        val title = Harness()
        title.model.setMode(ShareSheetModel.Mode.Clip)
        assertTrue(title.port.calls.none { it.startsWith("MARKS") })
        val failed = Harness(source = "podcast", port = FakePort().apply { failMarks = NzException.Offline() })
        assertEquals(emptyList<Double>(), failed.model.state.value.clip.markers)
        assertTrue("no toast for a nicety", failed.toasts.isEmpty())
    }

    @Test
    fun theClipTabReadsItsTimelineOnceAndAdoptsTheServersDuration() {
        val harness = Harness()
        harness.model.setMode(ShareSheetModel.Mode.Clip)
        harness.model.setMode(ShareSheetModel.Mode.Full)
        harness.model.setMode(ShareSheetModel.Mode.Clip)
        assertEquals(1, harness.port.calls.count { it.startsWith("WAVE") })
        val clip = harness.model.state.value.clip
        assertEquals(listOf(0f, 0.5f, 1f, 0.25f), clip.peaks)
        assertEquals(181.5, clip.selection.duration, 1e-9)
        assertEquals("the first 30 s", 0.0, clip.selection.start, 1e-9)
        assertEquals(30.0, clip.selection.end, 1e-9)
        assertFalse(clip.waveLoading)

        val failed = Harness(port = FakePort().apply { failWave = NzException.Server(503u, "") })
        failed.model.setMode(ShareSheetModel.Mode.Clip)
        assertTrue("« Forme d'onde indisponible. »", failed.model.state.value.clip.waveError)
    }

    @Test
    fun theDefaultClipSitsAroundThePlayheadWhenThisTitlePlays() {
        val harness = Harness(playhead = 100.0)
        val clip = harness.model.state.value.clip
        assertEquals(85.0, clip.selection.start, 1e-9)
        assertEquals(115.0, clip.selection.end, 1e-9)
        assertEquals("« Début » / « Fin » snap to it", 100.0, clip.cursor!!, 1e-9)
        harness.model.setMode(ShareSheetModel.Mode.Clip)
        harness.model.edgeToCursor(start = false)
        assertEquals(100.0, harness.model.state.value.clip.selection.end, 1e-9)
    }

    @Test
    fun aClipIsSavedAndSentUnderItsRangeAsTheFileItIs() {
        val harness = Harness()
        harness.model.setMode(ShareSheetModel.Mode.Clip)
        harness.model.setSelection(harness.model.state.value.clip.selection.withEnd(95.0).withStart(62.0))
        harness.model.setClipFormat(harness.model.clipFormats[2])
        assertEquals("Ascenseur - Sinnerman (1m02s-1m35s).flac", harness.model.fileName())
        harness.model.save("content://docs/9")
        assertEquals(
            "CLIP ${TrackActionsFixtures.ID} 62.0-95.0 flac bulk /files/shares/scratch-1",
            harness.port.calls.last(),
        )
        harness.model.send()
        assertEquals(
            "CLIP ${TrackActionsFixtures.ID} 62.0-95.0 flac bulk /cache/shared/titles/Ascenseur - Sinnerman (1m02s-1m35s).flac",
            harness.port.calls.last(),
        )
        assertTrue(harness.fs.log.contains("send /cache/shared/titles/Ascenseur - Sinnerman (1m02s-1m35s).flac audio/flac"))
    }

    /**
     * Row 26: the preview streams the TITLE (`GET /api/stream/<id>`, the web's
     * own element), never a server-cut clip — opened by the first press, kept
     * for the sheet's life: a second listen, a moved playhead or a new range
     * open nothing more.
     */
    @Test
    fun thePreviewStreamsTheTitleOnceAndFollowsItsPlayhead() {
        val preview = FakePreview().apply { positions.addAll(listOf(1.0, 2.5)) }
        val harness = Harness(preview = preview)
        harness.model.setMode(ShareSheetModel.Mode.Clip)
        harness.model.togglePreview()
        assertEquals("the app's player paused first", 1, harness.paused)
        assertEquals(
            listOf("STREAM ${TrackActionsFixtures.ID} /cache/preview/audition.part"),
            harness.port.calls.filter { it.startsWith("STREAM") },
        )
        assertTrue("never a cut clip", harness.port.clips.isEmpty())
        assertTrue(preview.log.contains("play from 0.0 at 1.00"))
        val clip = harness.model.state.value.clip
        assertFalse(clip.previewing)
        assertEquals("the playhead stays where the title stopped", 2.5, clip.cursor!!, 1e-9)

        // From a playhead inside the clip; then a new range: the same stream.
        harness.model.setCursor(10.0)
        harness.model.togglePreview()
        assertTrue(preview.log.contains("play from 10.0 at 1.00"))
        harness.model.setSelection(clip.selection.withEnd(40.0))
        harness.model.togglePreview()
        assertEquals("one stream for the sheet", 1, harness.port.auditions.size)
        harness.model.close()
        assertEquals(1, preview.released)
        assertEquals("the stream stops with the sheet", 1, harness.port.auditions[0].closed)
    }

    /** `previewStopAt`: « Extrait » stops at the clip's end; « Fichier complet » plays on. */
    @Test
    fun theClipStopsAtItsEndAndTheWholeFilePlaysOn() {
        val preview = FakePreview().apply { positions.addAll(listOf(12.0, 29.9, 30.1, 31.0)) }
        val harness = Harness(preview = preview)
        harness.model.setMode(ShareSheetModel.Mode.Clip)
        harness.model.togglePreview()
        assertEquals("paused at the clip's end", "pause", preview.log.last())
        assertEquals(30.0, harness.model.state.value.clip.cursor!!, 1e-9)
        assertEquals("31.0 was never read", 1, preview.positions.size)

        val whole = FakePreview().apply { positions.addAll(listOf(29.9, 30.1, 31.0)) }
        val full = Harness(preview = whole)
        full.model.setMode(ShareSheetModel.Mode.Full)
        full.model.togglePreview()
        assertTrue(whole.log.contains("play from 0.0 at 1.00"))
        assertEquals("the whole title plays past 30 s", 31.0, full.model.state.value.clip.cursor!!, 1e-9)
    }

    @Test
    fun aPreviewThatCannotStartOrOpenSaysSo() {
        val silent = Harness(preview = FakePreview().apply { starts = false })
        silent.model.setMode(ShareSheetModel.Mode.Clip)
        silent.model.togglePreview()
        assertEquals("Pré-écoute impossible : le fichier n'a pas pu être lu", silent.toasts.last())
        assertFalse(silent.model.state.value.clip.previewLoading)

        val refused = Harness()
        refused.port.failAudition = NzException.Server(409u, "not archived")
        refused.model.setMode(ShareSheetModel.Mode.Clip)
        refused.model.togglePreview()
        assertEquals(
            "Pré-écoute impossible : Ce titre n'est pas encore archivé : lancez-le une fois, puis réessayez.",
            refused.toasts.last(),
        )
        // A failed opening is not kept: the next press asks again.
        refused.port.failAudition = null
        refused.model.togglePreview()
        assertEquals(2, refused.port.calls.count { it.startsWith("STREAM") })
    }

    /**
     * `ensurePreviewGain`: with normalization on, the first tab that previews asks
     * the title's loudness ONCE, before its timeline (the web's order), and the
     * preview plays at the level it gives. Off (the web's default): never asked.
     */
    @Test
    fun aNormalizedPreviewLearnsItsLoudnessOnceWithTheTimeline() {
        val harness = Harness(normalized = true)
        harness.model.setMode(ShareSheetModel.Mode.Clip)
        harness.model.setMode(ShareSheetModel.Mode.Full)
        assertEquals(
            listOf("GET ${TrackActionsFixtures.ID}", "GAIN ${TrackActionsFixtures.ID}", "WAVE ${TrackActionsFixtures.ID}"),
            harness.port.calls,
        )
        harness.model.togglePreview()
        assertTrue(harness.preview.log.toString(), harness.preview.log.contains("play from 0.0 at 0.50"))
        assertEquals(-9.0, harness.levels.last()!!, 1e-9)

        val off = Harness()
        off.model.setMode(ShareSheetModel.Mode.Clip)
        assertTrue(off.port.calls.none { it.startsWith("GAIN") })
    }

    @Test
    fun movingTheRangeKeepsAPlayingPreviewAndMovesItsEnd() {
        // A preview that never ends; the next position read is a minute away.
        val live = object : FakePreview() {
            override fun position(): Double? = 1.0
        }
        val harness = Harness(preview = live, tickMs = 60_000)
        harness.model.setMode(ShareSheetModel.Mode.Clip)
        harness.model.togglePreview()
        assertTrue(harness.model.state.value.clip.previewing)
        // The stream holds the whole title: a zoom or a new range leaves it playing.
        harness.model.setSelection(harness.model.state.value.clip.selection.zoomedIn())
        harness.model.setSelection(harness.model.state.value.clip.selection.withEnd(20.0))
        assertTrue(harness.model.state.value.clip.previewing)
        assertFalse(live.log.contains("pause"))
        // A press while it plays stops it; « Lien » too.
        harness.model.togglePreview()
        assertFalse(harness.model.state.value.clip.previewing)
        harness.model.togglePreview()
        assertTrue(harness.model.state.value.clip.previewing)
        harness.model.setMode(ShareSheetModel.Mode.Link)
        assertFalse(harness.model.state.value.clip.previewing)
        harness.model.close()
    }

    /** Rows 27/28: the file tab reads the timeline too (the web's tab draws it). */
    @Test
    fun theFileTabReadsTheTimelineLikeTheWeb() {
        val harness = Harness()
        harness.model.setMode(ShareSheetModel.Mode.Full)
        assertEquals(
            listOf("GET ${TrackActionsFixtures.ID}", "WAVE ${TrackActionsFixtures.ID}"),
            harness.port.calls,
        )
    }

    /**
     * MOBILEKT09-04: a stop that comes while `play` is still blocked reached a player
     * that did not exist yet. The clip started afterwards must be paused too.
     */
    @Test
    fun aStopDuringPlayLeavesNothingPlaying() {
        lateinit var harness: Harness
        val preview = object : FakePreview() {
            override fun play(source: PreviewSource, fromSeconds: Double, volume: Float): Boolean {
                // The person leaves « Extrait »: stopPreview pauses a player that is not there.
                harness.model.setMode(ShareSheetModel.Mode.Link)
                return super.play(source, fromSeconds, volume)
            }
        }
        harness = Harness(preview = preview)
        harness.model.setMode(ShareSheetModel.Mode.Clip)
        harness.model.togglePreview()
        val playAt = preview.log.indexOfFirst { it.startsWith("play ") }
        assertTrue(preview.log.toString(), playAt >= 0)
        assertEquals("the clip that started is paused", "pause", preview.log.last())
        assertFalse(harness.model.state.value.clip.previewing)
    }

    /** And a second tap while the first is still opening is a stop, never a second play. */
    @Test
    fun aSecondTapWhileOpeningDoesNotPlayTwice() {
        lateinit var harness: Harness
        var taps = 0
        val preview = object : FakePreview() {
            override fun play(source: PreviewSource, fromSeconds: Double, volume: Float): Boolean {
                if (taps++ == 0) harness.model.togglePreview()
                return super.play(source, fromSeconds, volume)
            }
        }
        harness = Harness(preview = preview)
        harness.model.setMode(ShareSheetModel.Mode.Clip)
        harness.model.togglePreview()
        assertEquals(1, preview.log.count { it.startsWith("play ") })
    }

    /** MOBILEKT09-05: a failed timeline can be asked again. */
    @Test
    fun aFailedWaveformIsRetried() {
        val port = FakePort().apply { failWave = IllegalStateException("réseau coupé") }
        val harness = Harness(port = port)
        harness.model.setMode(ShareSheetModel.Mode.Clip)
        assertTrue(harness.model.state.value.clip.waveError)
        port.failWave = null
        harness.model.retryWave()
        assertFalse(harness.model.state.value.clip.waveError)
        assertEquals(2, port.calls.count { it.startsWith("WAVE") })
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
        jobs.send("1", "a.flac", "t") { stuck.downloadFile("1", null, it) }
        jobs.send("1", "a.flac", "t") { stuck.downloadFile("1", null, it) }
        jobs.save("1", "a.flac", "content://x") { stuck.downloadFile("1", null, it) }
        assertEquals(listOf("FILE"), port.calls)
        val running: StateFlow<ShareFileJobs.Running?> = jobs.state
        assertEquals(ShareFileJobs.Running("1", send = true, fileName = "a.flac"), running.value)
    }

    /**
     * Closing on a dead link: the stream stops BEFORE its player is let go (a
     * decoder blocked in `readAt` holds the player up to 20 s). Old: after.
     */
    @Test
    fun closingStopsTheStreamBeforeThePlayer() {
        lateinit var harness: Harness
        val closedAt = mutableListOf<String>()
        val preview = object : FakePreview() {
            override fun position(): Double? = 1.0
            override fun release() {
                closedAt += "release, stream closed ${harness.port.auditions.single().closed}"
                super.release()
            }
        }
        harness = Harness(preview = preview, tickMs = 60_000)
        harness.model.setMode(ShareSheetModel.Mode.Clip)
        harness.model.togglePreview()
        harness.model.close()
        assertEquals(listOf("release, stream closed 1"), closedAt)
    }
}
