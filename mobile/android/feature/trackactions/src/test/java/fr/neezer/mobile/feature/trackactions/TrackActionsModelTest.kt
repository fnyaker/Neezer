package fr.neezer.mobile.feature.trackactions

import fr.neezer.mobile.bridge.NzForeground
import fr.neezer.mobile.bridge.NzLikes
import fr.neezer.mobile.bridge.NzNavigator
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import uniffi.nz_ffi.ArtistDislikeOutcome
import uniffi.nz_ffi.HeartState
import uniffi.nz_ffi.AppLink
import uniffi.nz_ffi.DislikeArtistHint
import uniffi.nz_ffi.MenuAction
import uniffi.nz_ffi.MenuActor
import uniffi.nz_ffi.MenuContext
import uniffi.nz_ffi.MenuEntry
import uniffi.nz_ffi.MutationReport
import uniffi.nz_ffi.NzException
import uniffi.nz_ffi.PlaylistChoice
import uniffi.nz_ffi.ReplaceAnswer
import uniffi.nz_ffi.TrackRow
import uniffi.nz_ffi.UploadReplacement

/**
 * The track menu's logic, on the JVM: the menu's own spec (0 requests), the
 * optimistic writes with their rollback, the picker's copy-then-answer, the
 * replacement's one read and one commit, and every player command a tap sends.
 *
 * Fakes stand in for the core and the player, so "the menu costs no request" is a
 * COUNT of calls, not a hope — the screen standard's own measure
 * (`webapp/test/menu/run.mjs` holds the SPA to the same 0).
 */
private fun menuContextOf(context: TrackActionsContext): MenuContext = menuContext(
    surface = context.surface,
    index = context.index,
    currentIndex = context.currentIndex,
    canKeep = context.canKeep,
    canBrowse = context.canBrowse,
    remote = context.remote,
    downloaded = context.downloaded,
    episode = context.episode,
    episodePlaying = context.episodePlaying,
    channelId = context.channelId,
    offline = context.offline,
    genreTag = context.genreTag,
    markers = context.markPosition != null,
    episodeHeard = context.episodeHeard.takeIf { context.markHeard != null },
    removable = context.removeFromPlaylist != null,
)

/**
 * An `io` that runs its block inline but marks it: a call made under it ran "on
 * io", one made without it ran on the caller's thread (the main thread, on a
 * device).
 */
private object InlineIo : CoroutineDispatcher() {
    val active: ThreadLocal<Boolean> = ThreadLocal.withInitial { false }

    override fun isDispatchNeeded(context: CoroutineContext): Boolean = true

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        val was = active.get()
        active.set(true)
        try {
            block.run()
        } finally {
            active.set(was)
        }
    }
}

/** An `io` whose blocks wait for [release]: a server that has not answered. */
private class HeldIo : CoroutineDispatcher() {
    private val waiting = ArrayDeque<Runnable>()

    override fun dispatch(context: CoroutineContext, block: Runnable) {
        waiting += block
    }

    fun release() {
        while (true) (waiting.removeFirstOrNull() ?: return).run()
    }
}

class TrackActionsModelTest {

    // The hearts' truth is process-wide: every test starts from no tap.
    @Before
    fun clearHearts() = NzLikes.forget()

    @After
    fun clearHeartsAfter() = NzLikes.forget()

    // -- fakes -----------------------------------------------------------------

    private class FakeService : TrackActionsService {
        var menuCalls = 0
        var playlistCalls = 0
        var cachedPlaylistCalls = 0
        var entries: List<MenuEntry> = TrackActionsFixtures.entries()
        var cached: List<PlaylistChoice>? = null
        var lists: List<PlaylistChoice> = listOf(
            TrackActionsFixtures.choice(),
            TrackActionsFixtures.choice(
                id = TrackActionsFixtures.OTHER_PLAYLIST_ID,
                title = "Le matin",
                nbTracks = 1,
            ),
            TrackActionsFixtures.choice(
                id = "33333333-3333-4333-8333-333333333333",
                title = "Celle de June",
                editable = false,
                role = "viewer",
                owner = "June",
            ),
        )
        var failLists: Exception? = null
        var failLike: Exception? = null
        var failDislike: Exception? = null
        var failAdd: Exception? = null
        var failCreate: Exception? = null
        var failCandidates: Exception? = null
        var failReplace: Exception? = null
        var failDelete: Exception? = null
        var failShare: Exception? = null
        var shareCalls = 0
        var admin = false
        var lastPlaylist: uniffi.nz_ffi.LastPlaylist? = null
        val likes = mutableListOf<Pair<String, Boolean>>()
        val dislikes = mutableListOf<Pair<String, Boolean>>()

        /** What `/api/dislike` answers: the artist of a third dislike, or none. */
        var hint: DislikeArtistHint? = null
        var failMute: Exception? = null
        val mutes = mutableListOf<Pair<String, Boolean>>()
        val adds = mutableListOf<Triple<String, String, List<String>>>()
        val creates = mutableListOf<Pair<String, List<String>>>()
        val candidateQueries = mutableListOf<Triple<String, String, Boolean>>()
        val replaces = mutableListOf<Pair<String, String>>()
        val statuses = mutableListOf<String>()
        val deletes = mutableListOf<List<String>>()
        var candidates = listOf(TrackActionsFixtures.candidate())
        var fallbackCandidates = listOf(
            TrackActionsFixtures.candidate(
                key = "youtube:abc",
                id = "abc",
                title = "Ouverture (live)",
                source = "youtube",
                local = false,
            ),
        )
        var fallbackAuto: String? = null
        var query = "Ascenseur Ouverture"
        var jobsLeft = 1
        /** An add that waits for the test: the sheet can be dismissed meanwhile. */
        var addGate: CompletableDeferred<Unit>? = null
        /** A job status that waits for the test: the sheet closes meanwhile. */
        var statusGate: CompletableDeferred<Unit>? = null
        var jobOk = true
        var jobError: String? = null
        var keptTitles: List<uniffi.nz_ffi.KeptTitle> = emptyList()
        var deletedKeys: List<String> = emptyList()
        /** Polls of a job status that fail before one answers. */
        var statusFailures = 0
        /** What every status read throws (a forgotten job, say), when set. */
        var statusError: Exception? = null
        val deleteStatuses = mutableListOf<String>()
        /** Whether each read of the picker's copy ran on the `io` dispatcher. */
        val cachedOnIo = mutableListOf<Boolean>()

        override fun actor(): MenuActor = MenuActor(admin = admin, lastPlaylist = lastPlaylist)

        override fun menu(row: TrackRow, ctx: MenuContext): List<MenuEntry> {
            menuCalls++
            return if (row.liked) TrackActionsFixtures.entries(liked = true) else entries
        }

        override fun cachedPlaylists(): List<PlaylistChoice>? {
            cachedPlaylistCalls++
            cachedOnIo += InlineIo.active.get() == true
            return cached
        }

        override suspend fun playlists(): List<PlaylistChoice> {
            playlistCalls++
            failLists?.let { throw it }
            return lists
        }

        /** Which lists already hold the title; `null` is a server that cannot say. */
        var holding: Set<String>? = emptySet()
        val holdingAsked = mutableListOf<String>()

        override suspend fun playlistsHolding(key: String): Set<String> {
            holdingAsked += key
            return holding ?: throw TrackActionsFixtures.offline()
        }

        override suspend fun addToPlaylist(
            playlistId: String,
            title: String,
            keys: List<String>,
        ): Int {
            addGate?.await()
            failAdd?.let { throw it }
            adds += Triple(playlistId, title, keys)
            return keys.size
        }

        override suspend fun createPlaylist(title: String, keys: List<String>): PlaylistChoice {
            failCreate?.let { throw it }
            creates += title to keys
            return TrackActionsFixtures.choice(id = "55555555-5555-4555-8555-555555555555", title = title)
        }

        override suspend fun like(key: String) {
            failLike?.let { throw it }
            likes += key to true
        }

        override suspend fun unlike(key: String) {
            failLike?.let { throw it }
            likes += key to false
        }

        override suspend fun dislike(key: String): DislikeArtistHint? {
            failDislike?.let { throw it }
            dislikes += key to true
            return hint
        }

        override suspend fun dislikeArtist(id: String, on: Boolean, name: String, follow: Boolean): ArtistDislikeOutcome {
            failMute?.let { throw it }
            mutes += id to on
            return ArtistDislikeOutcome(HeartState.DONE, on, false, listOf(id), null)
        }

        override suspend fun undislike(key: String) {
            failDislike?.let { throw it }
            dislikes += key to false
        }

        override suspend fun replaceCandidates(
            key: String,
            query: String,
            fallbacks: Boolean,
        ): ReplaceAnswer {
            candidateQueries += Triple(key, query, fallbacks)
            failCandidates?.let { throw it }
            return if (fallbacks) {
                ReplaceAnswer(
                    query = this.query,
                    candidates = fallbackCandidates,
                    fallbackAuto = "youtube",
                )
            } else {
                ReplaceAnswer(
                    query = if (query.isEmpty()) this.query else query,
                    candidates = if (query.isEmpty()) candidates else listOf(TrackActionsFixtures.candidate(title = "Version de $query")),
                    fallbackAuto = fallbackAuto,
                )
            }
        }

        override suspend fun replace(key: String, candidate: String): MutationReport {
            failReplace?.let { throw it }
            replaces += key to candidate
            return MutationReport(
                job = "job-replace",
                running = true,
                ok = false,
                playlists = 0u,
                favorites = 0u,
                deleted = emptyList(),
                kept = emptyList(),
                missing = emptyList(),
                done = 0u,
                total = 0u,
                error = null,
            )
        }

        override suspend fun replaceStatus(job: String): MutationReport {
            statuses += job
            return status(job)
        }

        /** Every « Écouter »: (key, q, scratch). */
        val auditions = mutableListOf<Triple<String, String?, String>>()
        val sources = mutableListOf<FakeSource>()
        var failAudition: Exception? = null

        override suspend fun openAudition(key: String, quality: String?, scratch: String): PreviewSource {
            auditions += Triple(key, quality, scratch)
            failAudition?.let { throw it }
            return FakeSource().also { sources += it }
        }

        /** Every « Importer mon fichier »: (key, path, name). */
        val uploads = mutableListOf<Triple<String, String, String>>()
        var failUpload: Exception? = null

        override suspend fun replaceWithUpload(key: String, path: String, name: String): UploadReplacement {
            failUpload?.let { throw it }
            uploads += Triple(key, path, name)
            return UploadReplacement(title = "Mon titre", report = replace(key, "55555555-5555-4555-8555-555555555555"))
        }

        private suspend fun status(job: String): MutationReport {
            statusGate?.await()
            statusError?.let { throw it }
            if (statusFailures > 0) {
                statusFailures--
                throw java.io.IOException("réseau coupé")
            }
            jobsLeft--
            return MutationReport(
                job = job,
                running = jobsLeft > 0,
                ok = jobOk,
                playlists = 2u,
                favorites = 1u,
                deleted = deletedKeys,
                kept = keptTitles,
                missing = emptyList(),
                done = 0u,
                total = 0u,
                error = jobError,
            )
        }

        override suspend fun deleteTracks(keys: List<String>): MutationReport {
            failDelete?.let { throw it }
            deletes += keys
            return MutationReport(
                job = "job-delete",
                running = true,
                ok = false,
                playlists = 0u,
                favorites = 0u,
                deleted = emptyList(),
                kept = emptyList(),
                missing = emptyList(),
                done = 0u,
                total = 1u,
                error = null,
            )
        }

        /** Every `DELETE /api/track/<id>` the sheet sent, by key. */
        val singleDeletes = mutableListOf<String>()

        override suspend fun deleteTrack(key: String): MutationReport {
            failDelete?.let { throw it }
            singleDeletes += key
            return MutationReport(
                job = "job-delete-one",
                running = true,
                ok = false,
                playlists = 0u,
                favorites = 0u,
                deleted = emptyList(),
                kept = emptyList(),
                missing = emptyList(),
                done = 0u,
                total = 0u,
                error = null,
            )
        }

        override suspend fun deleteStatus(job: String): MutationReport {
            deleteStatuses += job
            return status(job)
        }

        override suspend fun deleteUploads(keys: List<String>): MutationReport = deleteTracks(keys)

        override suspend fun shareLink(kind: String, id: String): String {
            shareCalls++
            failShare?.let { throw it }
            // A title is the public page; an episode is still the archived file.
            return if (kind == "episode") {
                "https://neezer.local/api/share/file/$id"
            } else {
                "https://neezer.local/t/track-token"
            }
        }
    }

    private class FakePlayer : TrackActionPlayer {
        val next = mutableListOf<String>()
        val queued = mutableListOf<String>()
        val removed = mutableListOf<Pair<String, Int>>()
        val radios = mutableListOf<String>()
        /** The title tapped is the one playing in the Flow (a generated queue). */
        var playingGenerated = false
        val skipped = mutableListOf<String>()

        override fun skipIfGenerated(row: TrackRow): Boolean {
            if (!playingGenerated) return false
            skipped += row.key
            return true
        }

        override fun playNext(row: TrackRow) {
            next += row.key
        }

        override fun addToQueue(row: TrackRow) {
            queued += row.key
        }

        override fun removeFromQueue(key: String, index: Int) {
            removed += key to index
        }

        override fun startRadio(row: TrackRow) {
            radios += row.key
        }
    }

    private class RecordingNav : NzNavigator {
        val visited = mutableListOf<AppLink>()

        override fun go(link: AppLink) {
            visited += link
        }

        override fun back() = Unit

        override fun openPlayer() = Unit

        override fun openQueue() = Unit
    }

    /** One toast, as a test reads it: its sentence, its action, and the action's body. */
    private class FakeSource : PreviewSource {
        var closed = 0
        override fun size(): Long = 1000
        override fun readAt(position: Long, size: Int): ByteArray = ByteArray(0)
        override fun close() {
            closed++
        }
    }

    /** « Écouter »'s player: what it was asked to play, and at which level. */
    private open class FakeAudition : ClipPreview {
        val log = mutableListOf<String>()
        var starts = true
        var playing = false
        override fun play(source: PreviewSource, fromSeconds: Double, volume: Float): Boolean {
            log += "play from $fromSeconds at ${"%.2f".format(java.util.Locale.ROOT, volume)}"
            playing = starts
            return starts
        }
        override fun pause() {
            log += "pause"
            playing = false
        }
        override fun position(): Double? = if (playing) 1.0 else null
        override fun release() {
            log += "release"
            playing = false
        }
    }

    private class FakePicked : PickedFiles {
        val deleted = mutableListOf<String>()
        override fun copy(document: String): PickedFile = PickedFile("/cache/upload/mon-titre.flac", "mon-titre.flac")
        override fun delete(path: String) {
            deleted += path
        }
    }

    private class ToastLog {
        data class Entry(val text: String, val action: String?, val run: (() -> Unit)?)

        val entries = mutableListOf<Entry>()

        fun last(): Entry = entries.last()

        fun texts(): List<String> = entries.map { it.text }
    }

    private class FakeDownloads : TrackDownloads {
        val queued = mutableListOf<Pair<String, String>>()
        val removed = mutableListOf<String>()
        var failure: Exception? = null
        override fun isDownloaded(id: String): Boolean = false
        override suspend fun download(row: TrackRow, quality: String) {
            failure?.let { throw it }
            queued += row.id to quality
        }
        override suspend fun remove(id: String) {
            failure?.let { throw it }
            removed += id
        }
    }

    private class Harness(
        val service: FakeService = FakeService(),
        val downloads: FakeDownloads = FakeDownloads(),
        val player: FakePlayer = FakePlayer(),
        val nav: RecordingNav = RecordingNav(),
        val sharer: RecordingSharer = RecordingSharer(),
        val context: TrackActionsContext = TrackActionsContext(),
        val creditsDoor: Boolean = true,
        val closeHost: () -> Unit = {},
        val genreDoor: Boolean = false,
        val io: CoroutineDispatcher = Dispatchers.Unconfined,
        val audition: ClipPreview = NoClipPreview,
        val quality: String? = null,
        val normalized: Boolean = false,
        val picked: PickedFiles = NoPickedFiles,
    ) {
        val toasts = ToastLog()
        var closed = 0

        /**
         * The sheet's `rememberCoroutineScope()`. Like the real host, it is
         * CANCELLED when the sheet closes: `TrackActionsHost` returns before its
         * scope the next frame, and the scope dies with it.
         */
        val host = CoroutineScope(Job() + Dispatchers.Unconfined)

        /** `NzWrites.scope`'s stand-in: it outlives every sheet. */
        val writes = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

        val model = TrackActionsModel(
            service = service,
            player = player,
            nav = nav,
            sharer = sharer,
            context = menuContextOf(context),
            scope = host,
            io = io,
            writes = writes,
            toast = { text, label, run -> toasts.entries += ToastLog.Entry(text, label, run) },
            // The real one is `NzErrors.text` → `nz_error_text`, which reads the
            // native library; a JVM test cannot load it, so the cause's sentence
            // is the fake's own (the SHAPE of a failure is what is under test).
            causeText = { it.message ?: it::class.java.simpleName },
            creditsDoor = creditsDoor,
            closeHost = {
                closed++
                host.cancel()
                closeHost()
            },
            downloads = downloads,
            markPosition = context.markPosition,
            markHeard = context.markHeard,
            removeFromPlaylist = context.removeFromPlaylist,
            genreDoor = genreDoor,
            watchBeatMs = 0L,
            audition = audition,
            auditionQuality = { quality },
            normalized = { normalized },
            auditionScratch = { "/cache/preview/candidate.part" },
            pickedFiles = picked,
            // A long beat: a test ends the listen itself.
            auditionTickMs = 60_000L,
        )

        init {
            model.open(TrackActionsFixtures.row())
        }
    }

    // -- the menu itself -------------------------------------------------------

    /// The sheet draws what the CORE built, exactly once, and opening it costs no
    /// request (`menu/run.mjs`'s own measure).
    @Test
    fun opening_the_menu_asks_the_core_once_and_no_request() {
        val harness = Harness()
        assertEquals(1, harness.service.menuCalls)
        assertEquals(0, harness.service.playlistCalls)
        assertEquals(0, harness.service.candidateQueries.size)
        assertTrue(harness.model.state.value.entries.contains(MenuEntry.Divider))
        assertEquals(
            "Lire ensuite",
            (harness.model.state.value.entries.first() as MenuEntry.Item).item.label,
        )
    }

    /// A like flips the ROW the builder reads, so the next opening says "Retirer
    /// des favoris" — without a second call into the builder being a request.
    @Test
    fun the_heart_reads_the_rows_own_flag() {
        val harness = Harness()
        harness.model.setFavorite(true)
        assertEquals(listOf(TrackActionsFixtures.KEY to true), harness.service.likes)
        assertTrue(harness.model.state.value.liked)
        // One toast says it worked; the sheet is closed (an entry did its job).
        assertEquals("Ajouté aux favoris", harness.toasts.last().text)
        assertEquals(1, harness.closed)
    }

    /// A title liked from the player, then its ⋯ opened in the list behind it
    /// (whose row still says « pas aimé »): the menu says « aimé », and a like
    /// from the menu lights every other heart of the title in the same frame
    /// (reported 2026-12-03: « le bouton like ne se met pas bien à jour »).
    @Test
    fun the_menu_follows_a_heart_flipped_elsewhere_and_flips_the_others() {
        NzLikes.touch(TrackActionsFixtures.KEY, true)
        val harness = Harness()
        harness.model.open(TrackActionsFixtures.row(liked = false))
        assertTrue("the hearts' truth, not the row's stale flag", harness.model.state.value.liked)

        NzLikes.forget()
        harness.model.open(TrackActionsFixtures.row(liked = false))
        harness.model.setFavorite(true)
        assertTrue("the list's heart follows the menu", NzLikes.liked(TrackActionsFixtures.KEY, false))
    }

    /// A refused like rolls back and offers ONE « Réessayer », which runs the very
    /// same call again (one click = one request).
    @Test
    fun a_refused_like_rolls_back_and_its_retry_asks_again() {
        val service = FakeService()
        service.failLike = NzException.Offline()
        val harness = Harness(service = service)
        harness.model.setFavorite(true)
        assertFalse("rolled back", harness.model.state.value.liked)
        assertFalse("every heart rolled back", NzLikes.liked(TrackActionsFixtures.KEY, false))
        val toast = harness.toasts.last()
        assertEquals("Réessayer", toast.action)
        assertTrue(toast.text.contains("Échec de la mise à jour du favori"))

        service.failLike = null
        toast.run?.invoke()
        assertTrue(harness.model.state.value.liked)
        assertEquals(1, service.likes.size)
    }

    /// "Je n'aime pas" is a different store: it never touches the heart, and its
    /// toast offers to undo it (`toggleDislike`'s "Annuler").
    @Test
    fun the_thumb_is_its_own_write_with_an_undo() {
        val harness = Harness()
        harness.model.setDislike(true)
        assertEquals(listOf(TrackActionsFixtures.KEY to true), harness.service.dislikes)
        assertTrue(harness.model.state.value.disliked)
        assertFalse(harness.model.state.value.liked)
        val undo = harness.toasts.last()
        assertEquals("Annuler", undo.action)
        val said = harness.toasts.entries.size
        undo.run?.invoke()
        assertEquals(
            "the undo is the opposite write, not a second dislike",
            listOf(true, false),
            harness.service.dislikes.map { it.second },
        )
        assertFalse(harness.model.state.value.disliked)
        // `toggleDislike(track, { quiet: true })`: the undo says nothing. Old: a
        // second toast, « Ce titre peut de nouveau être proposé ».
        assertEquals(said, harness.toasts.entries.size)
        assertTrue("nothing was skipped: nothing plays", harness.player.skipped.isEmpty())
    }

    /// `toggleDislike`'s `GENERATED`: the title PLAYING in the Flow (or a radio, a
    /// mix) is skipped at once, before the request, and the toast says it was;
    /// the undo skips nothing back. Old: it played on until its end.
    @Test
    fun a_dislike_of_the_title_playing_in_the_flow_skips_it() {
        val harness = Harness()
        harness.player.playingGenerated = true
        harness.model.setDislike(true)
        assertEquals(listOf(TrackActionsFixtures.KEY), harness.player.skipped)
        assertEquals(listOf(TrackActionsFixtures.KEY to true), harness.service.dislikes)
        val toast = harness.toasts.last()
        assertEquals("Titre passé, il ne sera plus proposé", toast.text)
        assertEquals("Annuler", toast.action)
        toast.run!!.invoke()
        assertEquals("the undo is no second skip", 1, harness.player.skipped.size)
        assertEquals(listOf(true, false), harness.service.dislikes.map { it.second })
    }

    /// A refused undo still says so, in the SPA's sentence (`toggleDislike`'s
    /// catch, whatever `quiet`), and its « Réessayer » sends the undo again.
    @Test
    fun a_refused_undo_names_its_cause() {
        val harness = Harness()
        harness.model.setDislike(true)
        val undo = harness.toasts.last()
        harness.service.failDislike = RuntimeException("réseau coupé")
        undo.run!!.invoke()
        val toast = harness.toasts.last()
        assertEquals("Le titre n'a pas pu être rétabli : réseau coupé.", toast.text)
        assertTrue("rolled back to disliked", harness.model.state.value.disliked)
        harness.service.failDislike = null
        toast.run!!.invoke()
        assertEquals(listOf(true, false), harness.service.dislikes.map { it.second })
    }

    /// `lib/actions.js#toggleDislike`: the third title of one artist names the
    /// artist, and the toast offers « Ne plus le recommander », which is « Je
    /// n'aime pas cet artiste » (the SPA's two requests). A refusal says why and
    /// offers to try again.
    @Test
    fun a_third_dislike_offers_to_mute_its_artist() {
        val harness = Harness()
        harness.service.hint = DislikeArtistHint(provider = "deezer", id = "42", name = "Ascenseur", count = 3u)
        harness.service.failMute = NzException.Offline()
        harness.model.setDislike(true)
        val offer = harness.toasts.last()
        assertEquals("3 titres de Ascenseur que tu n'aimes pas", offer.text)
        assertEquals("Ne plus le recommander", offer.action)
        offer.run?.invoke()
        assertTrue("a refused mute sends nothing more", harness.service.mutes.isEmpty())
        val failed = harness.toasts.last()
        assertTrue(failed.text, failed.text.startsWith("L'artiste n'a pas pu être écarté : "))
        assertEquals("Réessayer", failed.action)
        harness.service.failMute = null
        failed.run?.invoke()
        assertEquals(listOf("42" to true), harness.service.mutes)
        assertEquals("Cet artiste ne sera plus proposé", harness.toasts.last().text)
        assertEquals("Annuler", harness.toasts.last().action)
        assertEquals("one dislike, never a second", 1, harness.service.dislikes.size)
    }

    /// The transport verbs are PLAYER commands: no request of this lot at all.
    @Test
    fun the_transport_verbs_are_player_commands() {
        val harness = Harness()
        harness.model.run(MenuAction.PlayNext)
        harness.model.run(MenuAction.AddToQueue)
        harness.model.run(MenuAction.StartRadio)
        assertEquals(listOf(TrackActionsFixtures.KEY), harness.player.next)
        assertEquals(listOf(TrackActionsFixtures.KEY), harness.player.queued)
        assertEquals(listOf(TrackActionsFixtures.KEY), harness.player.radios)
        assertEquals("the title being heard goes on: said, or nothing shows", "Radio lancée", harness.toasts.last().text)
        assertEquals(0, harness.service.playlistCalls)
        assertEquals(0, harness.service.candidateQueries.size)
    }

    /// During a remote-control loan, « Lire ensuite sur le lecteur de Léa » and
    /// « Ajouter à la file de Léa » go to the OWNER's queue through the loan's
    /// door, never the phone's own player; a loan that ended says so.
    @Test
    fun the_loan_entries_fill_the_owners_queue_not_the_phones() {
        val sent = mutableListOf<Pair<String, Boolean>>()
        fr.neezer.mobile.bridge.NzLoan.open("Léa") { tracks, next -> sent += tracks.single().key to next }
        try {
            val harness = Harness()
            assertEquals("Léa", harness.model.mergedContext().loanOwner)
            harness.model.run(MenuAction.LoanPlayNext)
            harness.model.run(MenuAction.LoanAddToQueue)
            assertEquals(listOf(TrackActionsFixtures.KEY to true, TrackActionsFixtures.KEY to false), sent)
            assertTrue("the phone's own queue is untouched", harness.player.next.isEmpty() && harness.player.queued.isEmpty())
            assertEquals(
                listOf("Lira ensuite « ${TrackActionsFixtures.row().title} » chez Léa", "Ajouté à la file de Léa"),
                harness.toasts.texts(),
            )
            fr.neezer.mobile.bridge.NzLoan.close()
            harness.model.run(MenuAction.LoanPlayNext)
            assertEquals(2, sent.size)
            assertEquals("Le contrôle du lecteur de Léa est terminé", harness.toasts.texts().last())
        } finally {
            fr.neezer.mobile.bridge.NzLoan.close()
        }
    }

    /// A queue row is removed BY KEY at its own index, so a playhead that moved
    /// under an open menu cannot remove the wrong row.
    @Test
    fun a_queue_row_is_removed_by_key_at_its_index() {
        val harness = Harness(context = TrackActionsContext(surface = "queue", index = 3, currentIndex = 1))
        harness.model.run(MenuAction.RemoveFromQueue(TrackActionsFixtures.KEY))
        assertEquals(listOf(TrackActionsFixtures.KEY to 3), harness.player.removed)
    }

    /// The links are the shell's routes: artist, album, show.
    @Test
    fun the_links_go_through_the_shells_routes() {
        val harness = Harness()
        harness.model.run(MenuAction.GoToArtist("aaaaaaaa-1111-4111-8111-111111111111"))
        harness.model.run(MenuAction.GoToAlbum("501"))
        harness.model.run(MenuAction.OpenPodcast("dddddddd-1111-4111-8111-111111111111"))
        assertEquals(
            listOf(
                AppLink.Artist("aaaaaaaa-1111-4111-8111-111111111111"),
                AppLink.Album("501"),
                AppLink.Podcast("dddddddd-1111-4111-8111-111111111111"),
            ),
            harness.nav.visited,
        )
    }

    /// « Télécharger » queues the title's own `track:` set at the rung asked (an
    /// empty one is the settings' rung), says so at once and closes; « Retirer le
    /// téléchargement » takes it back. Before, both toasted « Cette action
    /// arrivera dans une prochaine version ».
    @Test
    fun the_download_entries_queue_and_take_back_the_title() {
        val harness = Harness()
        harness.model.run(MenuAction.Download(quality = null))
        harness.model.run(MenuAction.Download(quality = "FLAC"))
        assertEquals(
            listOf(TrackActionsFixtures.row().id to "", TrackActionsFixtures.row().id to "FLAC"),
            harness.downloads.queued,
        )
        assertTrue(harness.toasts.texts().all { it.startsWith("Téléchargement de « ") })
        assertEquals(2, harness.closed)

        harness.model.run(MenuAction.Undownload)
        assertEquals(listOf(TrackActionsFixtures.row().id), harness.downloads.removed)
        assertEquals("Téléchargement retiré", harness.toasts.last().text)
        assertTrue(harness.toasts.texts().none { it.contains("prochaine version") })
    }

    /// A refused queueing names its cause and offers the same call again.
    @Test
    fun a_refused_download_says_why_and_retries() {
        val harness = Harness()
        harness.downloads.failure = IllegalStateException("aucune session")
        harness.model.run(MenuAction.Download(quality = null))
        val last = harness.toasts.last()
        assertEquals("Téléchargement refusé : aucune session", last.text)
        assertEquals("Réessayer", last.action)

        harness.downloads.failure = null
        last.run!!.invoke()
        assertEquals(1, harness.downloads.queued.size)
    }

    /// "Voir les crédits" sets the subject MB7's sheet draws; without its door the
    /// entry says so instead of opening nothing.
    @Test
    fun the_credits_entry_needs_its_door() {
        val withDoor = Harness()
        withDoor.model.run(MenuAction.OpenCredits)
        assertEquals(TrackActionsFixtures.KEY, withDoor.model.state.value.credits?.key)
        assertEquals(0, withDoor.closed)

        val without = Harness(creditsDoor = false)
        without.model.run(MenuAction.OpenCredits)
        assertNull(without.model.state.value.credits)
        assertTrue(without.toasts.last().text.contains("crédits"))
    }

    /// The accordion: one submenu open at a time, a second tap closes it.
    @Test
    fun a_submenu_opens_and_closes_in_place() {
        val harness = Harness()
        val parent = TrackActionsFixtures.item(
            "Aller à l'artiste",
            MenuAction.GoToArtist("a"),
            sub = listOf(TrackActionsFixtures.item("June", MenuAction.GoToArtist("b"))),
        )
        harness.model.toggleSub(parent)
        assertEquals("Aller à l'artiste", harness.model.state.value.expanded)
        harness.model.toggleSub(parent)
        assertNull(harness.model.state.value.expanded)
    }

    // -- the picker ------------------------------------------------------------

    /// The copy paints first, the answer replaces it: a warm opening costs the
    /// copy's read and ONE request, and the sheet says « mémorisée » until then.
    @Test
    fun the_picker_paints_the_copy_then_the_answer() {
        val service = FakeService()
        service.cached = listOf(TrackActionsFixtures.choice(title = "Route du soir (copie)"))
        val harness = Harness(service = service)
        harness.model.openPicker()
        assertEquals(1, service.cachedPlaylistCalls)
        assertEquals(1, service.playlistCalls)
        assertEquals(TrackActionsModel.Sheet.Picker, harness.model.state.value.sheet)
        val picker = harness.model.state.value.picker!!
        assertEquals(3, picker.lists?.size)
        assertFalse(picker.stale)
    }

    /// A dead link with a copy keeps it and says so; with NO copy it is a cause and
    /// a working « Réessayer » (never a spinner).
    @Test
    fun a_dead_link_keeps_the_copy_or_names_the_cause() {
        val service = FakeService()
        service.cached = listOf(TrackActionsFixtures.choice())
        service.failLists = TrackActionsFixtures.offline()
        val kept = Harness(service = service)
        kept.model.openPicker()
        val picker = kept.model.state.value.picker!!
        assertEquals(1, picker.lists?.size)
        assertTrue(picker.stale)
        assertNull(picker.error)

        val empty = FakeService()
        empty.failLists = TrackActionsFixtures.offline()
        val failed = Harness(service = empty)
        failed.model.openPicker()
        val broken = failed.model.state.value.picker!!
        assertNull(broken.lists)
        assertNotNull(broken.error)
        assertTrue(broken.error!!.contains("Hors ligne"))

        empty.failLists = null
        failed.model.loadPicker()
        assertEquals(3, failed.model.state.value.picker?.lists?.size)
        assertEquals(2, empty.playlistCalls)
    }

    /// Only a writable list is a target, the filter narrows them, and the last one
    /// used is pinned first.
    @Test
    fun the_picker_offers_only_writable_lists_and_pins_the_last_one() {
        val service = FakeService()
        service.lists = listOf(
            TrackActionsFixtures.choice(id = "a", title = "Zèbre"),
            TrackActionsFixtures.choice(id = "b", title = "Ascenseur", recent = true),
            TrackActionsFixtures.choice(id = "c", title = "Celle de June", editable = false, role = "viewer"),
        )
        val harness = Harness(service = service)
        harness.model.openPicker()
        val picker = harness.model.state.value.picker!!
        assertEquals(listOf("b", "a"), picker.shown.map { it.id })
        harness.model.filter("asc")
        assertEquals(listOf("b"), harness.model.state.value.picker!!.shown.map { it.id })
        // Six lists is the threshold of the SPA's filter box.
        assertFalse(picker.filterShown)
    }

    /// A tick adds ONCE, and a refusal unticks it with « Réessayer ».
    @Test
    fun a_tick_adds_once_and_a_refusal_unticks_it() {
        val service = FakeService()
        val harness = Harness(service = service)
        harness.model.openPicker()
        harness.model.addToPlaylist(TrackActionsFixtures.PLAYLIST_ID, "Route du soir")
        harness.model.addToPlaylist(TrackActionsFixtures.PLAYLIST_ID, "Route du soir")
        assertEquals(1, service.adds.size)
        assertEquals(listOf(TrackActionsFixtures.KEY), service.adds[0].third)
        // Old: closed on the answer, a second playlist cost the whole way back.
        assertEquals("the picker stays for another playlist", 0, harness.closed)
        val ticked = harness.model.state.value.picker!!
        assertEquals(setOf(TrackActionsFixtures.PLAYLIST_ID), ticked.added)
        assertEquals("the count follows the box", 5u, ticked.lists!!.first { it.id == TrackActionsFixtures.PLAYLIST_ID }.nbTracks)
        harness.model.leavePicker(whole = false)
        assertEquals("« Terminé » after a tick closes the menu behind too", 1, harness.closed)

        val failing = FakeService()
        failing.failAdd = TrackActionsFixtures.offline()
        val refused = Harness(service = failing)
        refused.model.openPicker()
        refused.model.addToPlaylist(TrackActionsFixtures.OTHER_PLAYLIST_ID, "Le matin")
        assertFalse(
            refused.model.state.value.picker!!.added.contains(TrackActionsFixtures.OTHER_PLAYLIST_ID),
        )
        assertEquals("Réessayer", refused.toasts.last().action)
        assertEquals(service.lists.map { it.nbTracks }, refused.model.state.value.picker!!.lists!!.map { it.nbTracks })

        failing.failAdd = null
        refused.toasts.last().run?.invoke()
        assertTrue(
            refused.model.state.value.picker!!.added.contains(TrackActionsFixtures.OTHER_PLAYLIST_ID),
        )
    }

    /// A list that already holds the title is marked (ONE request per opening) and
    /// still takes it; a server that cannot say leaves plain boxes and no message.
    @Test
    fun a_list_that_holds_the_title_is_marked_and_still_takes_it() {
        val service = FakeService()
        service.holding = setOf(TrackActionsFixtures.PLAYLIST_ID)
        val harness = Harness(service = service)
        harness.model.openPicker()
        assertEquals(listOf(TrackActionsFixtures.KEY), service.holdingAsked)
        assertEquals(setOf(TrackActionsFixtures.PLAYLIST_ID), harness.model.state.value.picker!!.holding)
        harness.model.addToPlaylist(TrackActionsFixtures.PLAYLIST_ID, "Route du soir")
        assertEquals("a held title is added again", 1, service.adds.size)
        assertEquals(setOf(TrackActionsFixtures.PLAYLIST_ID), harness.model.state.value.picker!!.added)

        val old = FakeService()
        old.holding = null
        val plain = Harness(service = old)
        plain.model.openPicker()
        assertEquals(emptySet<String>(), plain.model.state.value.picker!!.holding)
        assertEquals(3, plain.model.state.value.picker!!.lists?.size)
        assertTrue("a mark that is missing is not a failure to tell", plain.toasts.entries.isEmpty())
    }

    /// The create form: the suggested name is the next "Ma playlist N", and only
    /// the server's answer closes the sheet.
    @Test
    fun creating_a_playlist_waits_for_the_servers_answer() {
        val service = FakeService()
        service.lists = listOf(
            TrackActionsFixtures.choice(id = "a", title = "Ma playlist 1"),
            TrackActionsFixtures.choice(id = "b", title = "Ma playlist 2"),
        )
        val harness = Harness(service = service)
        harness.model.openPicker()
        assertEquals("Ma playlist 3", harness.model.state.value.picker!!.suggestion)
        harness.model.startCreating()
        harness.model.createPlaylist()
        assertEquals("Ma playlist 3", service.creates.single().first)
        assertEquals(listOf(TrackActionsFixtures.KEY), service.creates.single().second)
        assertEquals("Ajouté à « Ma playlist 3 »", harness.toasts.last().text)
        assertEquals(1, harness.closed)
    }

    /// « Enregistrer la file en playlist » (`PlaylistPicker.svelte`'s `queue`
    /// mode): the name form at once, the suggestion over the person's lists, the
    /// whole queue IN ORDER in ONE request, and the web's toast. A refusal keeps
    /// the sheet and offers « Réessayer », which sends the same request again.
    @Test
    fun saving_the_queue_creates_one_playlist_with_its_titles_in_order() {
        val service = FakeService()
        service.lists = listOf(TrackActionsFixtures.choice(id = "a", title = "Ma playlist 1"))
        val harness = Harness(service = service)
        val keys = listOf("k3", "k1", "k2", "k1")
        harness.model.openQueueSave(keys)
        val picker = harness.model.state.value.picker!!
        assertTrue("the queue mode opens on the name form", picker.creating)
        assertEquals(keys, picker.queue)
        assertEquals("Ma playlist 2", picker.suggestion)

        service.failCreate = IllegalStateException("hors ligne")
        harness.model.createPlaylist()
        val refused = harness.toasts.last()
        assertEquals("Impossible d'enregistrer la file dans « Ma playlist 2 » : hors ligne", refused.text)
        assertEquals("Réessayer", refused.action)
        assertEquals(0, harness.closed)
        assertFalse(harness.model.state.value.picker!!.busy)

        service.failCreate = null
        refused.run?.invoke()
        assertEquals("one request, the queue as it was", "Ma playlist 2" to keys, service.creates.single())
        assertEquals("File enregistrée dans « Ma playlist 2 » · 4 titres", harness.toasts.last().text)
        assertEquals(1, harness.closed)
    }

    /// An empty queue sends nothing (the web disables « Créer »).
    @Test
    fun an_empty_queue_is_never_saved() {
        val service = FakeService()
        val harness = Harness(service = service)
        harness.model.openQueueSave(emptyList())
        harness.model.createPlaylist()
        assertTrue(service.creates.isEmpty())
        assertEquals(0, harness.closed)
    }

    // -- the replacement sheet -------------------------------------------------

    /// One read for the candidates, and a typed query REPLACES the list rather
    /// than appending to it (`ReplaceSheet.svelte#load`).
    @Test
    fun the_replacement_sheet_reads_once_and_a_typed_search_replaces_it() {
        val service = FakeService()
        val harness = Harness(service = service)
        harness.model.openReplace()
        assertEquals(1, service.candidateQueries.size)
        assertEquals(TrackActionsFixtures.KEY, service.candidateQueries[0].first)
        assertEquals("", service.candidateQueries[0].second)
        assertEquals("Ascenseur Ouverture", harness.model.state.value.replace!!.query)
        assertEquals(1, harness.model.state.value.replace!!.candidates.size)

        harness.model.searchReplace("June")
        assertEquals(Triple(TrackActionsFixtures.KEY, "June", false), service.candidateQueries[1])
        assertEquals(
            listOf("Version de June"),
            harness.model.state.value.replace!!.candidates.map { it.title },
        )
        // `submitSearch`: the same words again are on screen already.
        harness.model.searchReplace(" June ")
        assertEquals(2, service.candidateQueries.size)
    }

    /// `activeQ`: « Chercher aussi ailleurs » repeats what the PERSON typed, or
    /// nothing. The server's own words sent back as `q` made it a typed search,
    /// which leaves out the file of the same title already in the library.
    @Test
    fun the_fallback_search_asks_what_the_person_typed_and_nothing_else() {
        val service = FakeService()
        val harness = Harness(service = service)
        harness.model.openReplace()
        harness.model.searchFallbacks()
        assertEquals("", service.candidateQueries.last().second)

        // Another search may ask the other sources again (`load` → `yt = "idle"`).
        harness.model.searchReplace("June")
        assertFalse(harness.model.state.value.replace!!.fallbacksAsked)
        harness.model.searchFallbacks()
        assertEquals(Triple(TrackActionsFixtures.KEY, "June", true), service.candidateQueries.last())
    }

    /// The fallback search APPENDS what is new and never duplicates a candidate.
    @Test
    fun the_fallback_search_appends_and_never_duplicates() {
        val service = FakeService()
        val harness = Harness(service = service)
        harness.model.openReplace()
        harness.model.searchFallbacks()
        assertEquals(true, service.candidateQueries.last().third)
        val replace = harness.model.state.value.replace!!
        assertEquals(2, replace.candidates.size)
        assertEquals("youtube", replace.fallbackAuto)
        // A second press is not a second search.
        harness.model.searchFallbacks()
        assertEquals(2, service.candidateQueries.size)
    }

    /// A candidates read that failed names its cause and retries from the sheet.
    @Test
    fun a_failed_candidates_read_retries_from_the_sheet() {
        val service = FakeService()
        service.failCandidates = TrackActionsFixtures.offline()
        val harness = Harness(service = service)
        harness.model.openReplace()
        val broken = harness.model.state.value.replace!!
        assertNotNull(broken.error)
        assertFalse(broken.loading)

        service.failCandidates = null
        harness.model.retryCandidates()
        assertNull(harness.model.state.value.replace!!.error)
        assertEquals(1, harness.model.state.value.replace!!.candidates.size)
    }

    /// "Remplacer" is ONE request, then the server's job says what it changed.
    @Test
    fun replacing_commits_one_request_then_watches_the_job() {
        val service = FakeService()
        service.jobsLeft = 1
        val harness = Harness(service = service)
        harness.model.openReplace()
        val candidate = TrackActionsFixtures.candidate()
        harness.model.commitReplace(candidate)
        assertEquals(listOf(TrackActionsFixtures.KEY to candidate.id), service.replaces)
        assertEquals(1, harness.closed)
        assertEquals("Remplacement en cours…", harness.toasts.texts().first())
    }

    /// "Supprimer ce titre" asks twice, then sends what the web sends: ONE
    /// `DELETE /api/track/<id>` (`ReplaceSheet.svelte#removeTrack`), never the
    /// bulk route. Its success IS the removal: said at once, then the job's
    /// changes.
    @Test
    fun deleting_asks_twice_then_sends_one_delete_of_the_title() {
        val service = FakeService()
        val harness = Harness(service = service)
        harness.model.openReplace()
        harness.model.deleteTarget()
        assertTrue(harness.model.state.value.replace!!.confirming)
        assertTrue(service.singleDeletes.isEmpty())
        harness.model.deleteTarget()
        assertEquals(listOf(TrackActionsFixtures.KEY), service.singleDeletes)
        assertTrue("never the bulk route", service.deletes.isEmpty())
        assertEquals(1, harness.closed)
        assertEquals(
            listOf("« Ouverture » retiré de la bibliothèque", "Mis à jour dans 2 playlists et favoris"),
            harness.toasts.texts(),
        )
        // The job is read on the status route the web reads (`replaceStatus`).
        assertEquals(listOf("job-delete-one"), service.deleteStatuses)
        // A third tap while nothing is open sends nothing more.
        harness.model.deleteTarget()
        assertEquals(1, service.singleDeletes.size)
    }

    /// A `409` is the server finding the title playable: the web's sentence, and
    /// the sheet stays, unarmed.
    @Test
    fun a_refused_deletion_names_a_playable_title() {
        val refused = FakeService()
        refused.failDelete = NzException.Conflict("track is available", null)
        val harness = Harness(service = refused)
        harness.model.openReplace()
        harness.model.deleteTarget()
        harness.model.deleteTarget()
        assertEquals("Ce titre est en fait disponible — rien n'a été supprimé", harness.toasts.last().text)
        assertEquals(0, harness.closed)
        val replace = harness.model.state.value.replace!!
        assertFalse(replace.busy)
        assertFalse(replace.confirming)
        assertTrue(refused.deleteStatuses.isEmpty())
    }

    /// Any other refusal says its cause (`Suppression impossible : …`).
    @Test
    fun a_failed_deletion_says_its_cause() {
        val service = FakeService()
        service.failDelete = java.io.IOException("réseau coupé")
        val harness = Harness(service = service)
        harness.model.openReplace()
        harness.model.deleteTarget()
        harness.model.deleteTarget()
        assertEquals("Suppression impossible : réseau coupé", harness.toasts.last().text)
    }

    /// MOBILEKT09-03: one dropped poll does not end the watch; six do (`pollJob`'s
    /// `maxFailures`), and it says so.
    @Test
    fun a_dropped_poll_is_tolerated_and_a_dead_link_is_named() {
        val service = FakeService()
        service.statusFailures = 2
        val harness = Harness(service = service)
        harness.model.openReplace()
        harness.model.commitReplace(TrackActionsFixtures.candidate())
        assertEquals("Mis à jour dans 2 playlists et favoris", harness.toasts.last().text)

        val dead = FakeService()
        dead.statusFailures = 10
        val deadHarness = Harness(service = dead)
        deadHarness.model.openReplace()
        deadHarness.model.commitReplace(TrackActionsFixtures.candidate())
        assertEquals(
            "Le résultat n'a pas pu être lu : réseau coupé",
            deadHarness.toasts.last().text,
        )
    }

    /// A slow link: the menu goes with the tap (`ContextMenu.svelte`) and the
    /// add is said at once (`addTrackToPlaylist`), before the server answers.
    @Test
    fun a_write_from_the_menu_closes_it_before_the_answer() {
        val service = FakeService()
        service.addGate = CompletableDeferred()
        val harness = Harness(service = service)
        harness.model.run(MenuAction.AddToLastPlaylist(TrackActionsFixtures.PLAYLIST_ID, "Route du soir"))
        // Old: 0 closed and no toast until the server's answer.
        assertEquals(1, harness.closed)
        assertEquals(listOf("Ajouté à « Route du soir »"), harness.toasts.texts())

        for (action in listOf(MenuAction.Favorite(on = true), MenuAction.Dislike(on = true))) {
            val held = HeldIo()
            val slow = Harness(io = held)
            slow.model.run(action)
            assertEquals("$action", 1, slow.closed)
            assertTrue("nothing answered yet", slow.toasts.entries.isEmpty())
            held.release()
            assertEquals(1, slow.toasts.entries.size)
        }
    }

    /// MOBILEKT09-02: the same tap twice is ONE request.
    @Test
    fun the_last_playlist_entry_pressed_twice_adds_once() {
        val service = FakeService()
        val gate = CompletableDeferred<Unit>()
        service.addGate = gate
        val harness = Harness(service = service)
        val action = MenuAction.AddToLastPlaylist(TrackActionsFixtures.PLAYLIST_ID, "Route du soir")
        harness.model.run(action)
        harness.model.run(action)
        gate.complete(Unit)
        assertEquals(1, service.adds.size)
        assertEquals(listOf("Ajouté à « Route du soir »"), harness.toasts.texts())
    }

    // -- sharing ---------------------------------------------------------------

    /// « Partager… » opens the share sheet (`ShareSheet.svelte`) and sends
    /// nothing from the menu: the sheet reads the link itself, once.
    @Test
    fun sharing_opens_the_share_sheet_and_sends_nothing() {
        val service = FakeService()
        val harness = Harness(service = service)
        harness.model.share()
        assertEquals(TrackActionsModel.Sheet.Share, harness.model.state.value.sheet)
        assertEquals(0, service.shareCalls)
        assertEquals(0, harness.sharer.shared.size)
        assertEquals("the host stays open under the share sheet", 0, harness.closed)
    }

    // -- what the host does ----------------------------------------------------

    /// Closing the menu closes the HOST, once, whatever the path.
    @Test
    fun closing_the_sheet_tells_the_host_once() {
        val harness = Harness()
        harness.model.close()
        assertTrue(harness.model.state.value.closed)
        assertEquals(1, harness.closed)
    }

    /// A surface's own facts reach the builder: a queue passes its surface and
    /// its playhead, so the menu is the queue's own.
    @Test
    fun the_surfaces_facts_reach_the_builder() {
        val harness = Harness(
            context = TrackActionsContext(surface = "queue", index = 4, currentIndex = 2),
        )
        val built = harness.model.mergedContext()
        assertEquals("queue", built.surface)
        assertEquals(4, built.index?.toInt())
    }

    // -- « Marquer cette position » ---------------------------------------------

    /// The show page hands its writer: the entry marks once, says nothing of its
    /// own (the page says « Marqueur ajouté à 12:34 ») and closes the menu.
    @Test
    fun marking_the_position_runs_the_surfaces_writer_once() {
        var marks = 0
        val harness = Harness(
            context = TrackActionsContext(episode = true, episodePlaying = true, markPosition = { marks++ }),
        )
        assertTrue(harness.model.mergedContext().markers)
        harness.model.run(MenuAction.MarkPosition)
        assertEquals(1, marks)
        assertTrue(harness.toasts.entries.isEmpty())
        assertEquals(1, harness.closed)
    }

    /// Without a writer the builder is told there is none, so the entry is not
    /// offered at all.
    @Test
    fun no_writer_means_no_mark_entry() {
        val harness = Harness(context = TrackActionsContext(episode = true, episodePlaying = true))
        assertEquals(false, harness.model.mergedContext().markers)
    }

    // -- « Marquer comme écouté » ----------------------------------------------

    /// The show page hands its writer and the row's state: the core is told
    /// which verb to offer, the entry runs the writer ONCE with the value to
    /// write, and the menu closes without a toast of its own (the row repaints).
    @Test
    fun marking_an_episode_heard_runs_the_surfaces_writer_once() {
        val writes = mutableListOf<Boolean>()
        val harness = Harness(
            context = TrackActionsContext(episode = true, episodeHeard = false, markHeard = { writes += it }),
        )
        assertEquals(false, harness.model.mergedContext().episodeHeard)
        harness.model.run(MenuAction.MarkHeard(on = true))
        assertEquals(listOf(true), writes)
        assertTrue(harness.toasts.entries.isEmpty())
        assertEquals(1, harness.closed)

        val heard = Harness(
            context = TrackActionsContext(episode = true, episodeHeard = true, markHeard = { writes += it }),
        )
        assertEquals(true, heard.model.mergedContext().episodeHeard)
    }

    /// A surface that would not show the change hands no writer: neither verb.
    @Test
    fun no_writer_means_no_heard_entry() {
        val harness = Harness(context = TrackActionsContext(episode = true, episodeHeard = true))
        assertNull(harness.model.mergedContext().episodeHeard)
    }

    // -- « Retirer de la playlist » ----------------------------------------------

    /// A playlist one may edit hands its own removal: offered there only, run once.
    @Test
    fun a_playlists_page_hands_its_own_removal() {
        var removed = 0
        val harness = Harness(context = TrackActionsContext(surface = "playlist", removeFromPlaylist = { removed += 1 }))
        assertTrue(harness.model.mergedContext().removable)
        harness.model.run(MenuAction.RemoveFromPlaylist)
        assertEquals(1, removed)
        assertEquals(1, harness.closed)
        assertFalse(Harness(context = TrackActionsContext(surface = "playlist")).model.mergedContext().removable)
    }

    // -- « Étiqueter le genre… » ------------------------------------------------

    /// With the shell's door, the entry hands THIS row to the genre sheet and the
    /// menu steps aside; dismissing the sheet closes the host once.
    @Test
    fun tagging_the_genre_opens_the_door_with_the_row() {
        val harness = Harness(context = TrackActionsContext(genreTag = true), genreDoor = true)
        assertTrue(harness.model.mergedContext().genreTag)
        harness.model.run(MenuAction.TagGenre)
        assertEquals(TrackActionsFixtures.row().id, harness.model.state.value.genre?.id)
        assertEquals(0, harness.closed)
        harness.model.dismissGenre()
        assertEquals(1, harness.closed)
    }

    /// No door, no entry: the builder is told the genre sheet is not there.
    @Test
    fun no_genre_door_means_no_entry() {
        val harness = Harness(context = TrackActionsContext(genreTag = true))
        assertEquals(false, harness.model.mergedContext().genreTag)
    }

    // -- a write outlives its sheet (audit 2026-12-03, finding 4) ----------------
    //
    // The harness's `host` scope is cancelled by `close()`, as the real host's
    // `rememberCoroutineScope()` is the frame after. Every write used to run on
    // it; each test below counts what the old code did next to the new count.

    /// « Je n'aime pas » closes the sheet, THEN its toast offers « Annuler »: the
    /// undo is tapped seconds later, with the sheet long gone.
    @Test
    fun the_dislike_undo_still_writes_once_the_sheet_is_gone() {
        val harness = Harness()
        harness.model.setDislike(true)
        assertFalse("the sheet's scope died with it", harness.host.isActive)
        val undo = harness.toasts.last()
        assertEquals("Annuler", undo.action)
        undo.run!!.invoke()
        // Old: [true] — the undo launched on the dead sheet scope and never ran.
        // New: [true, false].
        assertEquals(listOf(true, false), harness.service.dislikes.map { it.second })
        // Quiet, like `toggleDislike(track, { quiet: true })`: the last word is still the dislike's.
        assertEquals("Ce titre ne sera plus proposé", harness.toasts.last().text)
    }

    /// A tick in the picker, then a swipe down before the server answers: the
    /// add still lands and still says so.
    @Test
    fun a_tick_then_a_dismissed_picker_still_adds() {
        val service = FakeService()
        val gate = CompletableDeferred<Unit>()
        service.addGate = gate
        val harness = Harness(service = service)
        harness.model.openPicker()
        harness.model.addToPlaylist(TrackActionsFixtures.PLAYLIST_ID, "Route du soir")
        harness.model.close()
        assertFalse(harness.host.isActive)
        gate.complete(Unit)
        // Old: 0 adds (the add was cancelled with the sheet). New: 1; its box said it.
        assertEquals(1, service.adds.size)
    }

    /// « Télécharger » closes the sheet FIRST: the queueing, and the « Réessayer »
    /// of its refusal, run after it.
    @Test
    fun a_download_and_its_retry_run_after_the_sheet_closed() {
        val harness = Harness()
        harness.downloads.failure = IllegalStateException("aucune session")
        harness.model.run(MenuAction.Download(quality = null))
        assertFalse(harness.host.isActive)
        val refused = harness.toasts.last()
        // Old: no refusal toast at all (the launch came after the close: 1 toast,
        // « Téléchargement de… »). New: 2, the second with « Réessayer ».
        assertEquals(2, harness.toasts.entries.size)
        assertEquals("Réessayer", refused.action)

        harness.downloads.failure = null
        refused.run!!.invoke()
        // Old: 0 queued. New: 1.
        assertEquals(1, harness.downloads.queued.size)

        harness.model.run(MenuAction.Undownload)
        // Old: 0 removed. New: 1.
        assertEquals(listOf(TrackActionsFixtures.ID), harness.downloads.removed)
    }

    /// « Remplacer » closes the sheet while the server's job runs; the job is
    /// still watched and still says what it changed (rule 2).
    @Test
    fun the_replacement_job_reports_after_the_sheet_closed() {
        val service = FakeService()
        val gate = CompletableDeferred<Unit>()
        service.statusGate = gate
        val harness = Harness(service = service)
        harness.model.openReplace()
        harness.model.commitReplace(TrackActionsFixtures.candidate())
        assertEquals(1, harness.closed)
        assertFalse(harness.host.isActive)
        gate.complete(Unit)
        // Old: close() cancelled the watch → 1 toast (« Remplacement en cours… »).
        // New: 2, the second naming what changed.
        assertEquals(
            listOf("Remplacement en cours…", "Mis à jour dans 2 playlists et favoris"),
            harness.toasts.texts(),
        )
        assertEquals(listOf("job-replace"), service.statuses)
    }

    /// A deletion's job is read after the sheet closed, and its end is said.
    @Test
    fun a_deletion_job_is_read_after_the_sheet_closed() {
        val service = FakeService()
        val gate = CompletableDeferred<Unit>()
        service.statusGate = gate
        val harness = Harness(service = service)
        harness.model.openReplace()
        harness.model.deleteTarget()
        harness.model.deleteTarget()
        assertFalse(harness.host.isActive)
        gate.complete(Unit)
        assertEquals(listOf("job-delete-one"), service.deleteStatuses)
        assertTrue(service.statuses.isEmpty())
        assertEquals(
            listOf("« Ouverture » retiré de la bibliothèque", "Mis à jour dans 2 playlists et favoris"),
            harness.toasts.texts(),
        )
    }

    /// A job that failed on the server says its cause, not only that it failed.
    @Test
    fun a_failed_job_names_its_cause() {
        val service = FakeService()
        service.jobOk = false
        service.jobError = "le serveur a redémarré"
        val harness = Harness(service = service)
        harness.model.openReplace()
        harness.model.commitReplace(TrackActionsFixtures.candidate())
        // Old: « Le remplacement a échoué côté serveur » (no cause). New: with it.
        assertEquals(
            "Le remplacement a échoué côté serveur : le serveur a redémarré",
            harness.toasts.last().text,
        )
    }

    /// The picker's copy is a DISK read: it goes through `io`, not the caller's
    /// thread (the main thread, on a device — audit finding 17).
    @Test
    fun the_pickers_copy_is_read_on_io() {
        val service = FakeService()
        service.cached = listOf(TrackActionsFixtures.choice(title = "Route du soir (copie)"))
        val harness = Harness(service = service, io = InlineIo)
        harness.model.openPicker()
        // Old: [false] (read in openPicker on the caller's thread). New: [true].
        assertEquals(listOf(true), service.cachedOnIo)
        assertEquals(3, harness.model.state.value.picker?.lists?.size)
    }

    /// The menu's « Ajouter à « Route du soir » » (the last playlist used) adds
    /// from the MENU, where no picker is open, then closes.
    @Test
    fun the_last_playlist_entry_adds_from_the_menu() {
        val harness = Harness()
        harness.model.run(MenuAction.AddToLastPlaylist(TrackActionsFixtures.PLAYLIST_ID, "Route du soir"))
        // Old: 0 adds, 0 toasts (`picker == null` returned). New: 1 and 1.
        assertEquals(listOf(Triple(TrackActionsFixtures.PLAYLIST_ID, "Route du soir", listOf(TrackActionsFixtures.KEY))), harness.service.adds)
        assertEquals(listOf("Ajouté à « Route du soir »"), harness.toasts.texts())
        assertEquals(1, harness.closed)
    }

    /// A write answering after its sheet closed closes THAT sheet only: the
    /// person may have opened another title's menu meanwhile.
    @Test
    fun a_late_close_leaves_the_next_menu_open() {
        val nav = RecordingNav()
        TrackActions.open(TrackActionsFixtures.row(), nav)
        val first = TrackActions.currentRequest()!!
        TrackActions.open(TrackActionsFixtures.row(title = "Autre", key = "deezer:2", id = "2"), nav)
        val second = TrackActions.currentRequest()!!
        TrackActions.close(first)
        // Old (`closeHost = TrackActions::close`): null. New: the second menu.
        assertTrue(TrackActions.currentRequest() === second)
        TrackActions.close(second)
        assertNull(TrackActions.currentRequest())
    }

    // -- a server job's reads, on a virtual clock --------------------------------

    /** A model whose writes, reads and timers all run on [test]'s virtual clock. */
    private fun timed(test: TestScope, service: FakeService): TrackActionsModel {
        val clock = StandardTestDispatcher(test.testScheduler)
        return TrackActionsModel(
            service = service,
            player = FakePlayer(),
            nav = RecordingNav(),
            sharer = RecordingSharer(),
            context = menuContextOf(TrackActionsContext()),
            scope = test,
            io = clock,
            writes = test,
            toast = { _, _, _ -> },
            causeText = { it.message ?: it::class.java.simpleName },
            initialRow = TrackActionsFixtures.row(),
        )
    }

    /** `replace.js#watchJob` → `followJobToEnd`: `later(every)` — the first status
     *  read ONE beat after the write, then one per beat. Old: one at once. */
    @Test
    fun a_job_is_first_read_one_beat_after_the_write_like_the_web() {
        val test = TestScope()
        val service = FakeService()
        service.jobsLeft = 3
        val model = timed(test, service)
        model.openReplace()
        test.testScheduler.runCurrent()
        model.commitReplace(TrackActionsFixtures.candidate())
        test.testScheduler.runCurrent()
        assertEquals(listOf(TrackActionsFixtures.KEY to TrackActionsFixtures.candidate().id), service.replaces)
        assertEquals("no read at the write (old: one)", 0, service.statuses.size)
        test.testScheduler.advanceTimeBy(999)
        test.testScheduler.runCurrent()
        assertEquals(0, service.statuses.size)
        test.testScheduler.advanceTimeBy(1)
        test.testScheduler.runCurrent()
        assertEquals("the first read, 1 s after", 1, service.statuses.size)
        test.testScheduler.advanceTimeBy(2000)
        test.testScheduler.runCurrent()
        assertEquals("one a beat until it ends", 3, service.statuses.size)
        test.testScheduler.advanceTimeBy(60_000)
        test.testScheduler.runCurrent()
        assertEquals("nothing once it ended", 3, service.statuses.size)
    }

    /** Away, the watch asks nothing and loses no verdict: one read on return says it. */
    @Test
    fun a_job_is_not_polled_in_the_background() {
        val test = TestScope()
        val service = FakeService()
        service.jobsLeft = 3
        val model = timed(test, service)
        model.openReplace()
        test.testScheduler.runCurrent()
        model.commitReplace(TrackActionsFixtures.candidate())
        test.testScheduler.runCurrent()
        try {
            NzForeground.report(false)
            test.testScheduler.advanceTimeBy(10 * 60_000L)
            test.testScheduler.runCurrent()
            assertEquals("away (old: 3)", 0, service.statuses.size)
            NzForeground.report(true)
            test.testScheduler.runCurrent()
            assertEquals("one read at once", 1, service.statuses.size)
        } finally {
            NzForeground.report(true)
        }
    }

    /** `lib/jobpoll.js`: a failed read waits `every × 2^failures` (15 s at most),
     *  and the sixth failure in a row ends the watch — reads at 1, 3, 7, 15, 30
     *  and 45 s. Old: 3 reads, at 0, 1 and 2 s. */
    @Test
    fun a_failing_job_read_backs_off_like_the_web() {
        val test = TestScope()
        val service = FakeService()
        service.statusFailures = 100
        val model = timed(test, service)
        model.openReplace()
        test.testScheduler.runCurrent()
        model.commitReplace(TrackActionsFixtures.candidate())
        val at = mutableListOf<Long>()
        var seen = 0
        repeat(120) {
            test.testScheduler.advanceTimeBy(500)
            test.testScheduler.runCurrent()
            if (service.statuses.size > seen) {
                seen = service.statuses.size
                at += test.testScheduler.currentTime
            }
        }
        assertEquals(listOf(1000L, 3000L, 7000L, 15000L, 30000L, 45000L), at)
    }

    /** `followJobToEnd`'s final refusals: a job the server forgot (`404`) is not
     *  asked again. Old: two more reads. */
    @Test
    fun a_forgotten_job_is_not_asked_again() {
        val test = TestScope()
        val service = FakeService()
        service.statusError = NzException.Server(404u, "unknown job")
        val model = timed(test, service)
        model.openReplace()
        test.testScheduler.runCurrent()
        model.commitReplace(TrackActionsFixtures.candidate())
        test.testScheduler.advanceTimeBy(120_000)
        test.testScheduler.runCurrent()
        assertEquals(1, service.statuses.size)
    }

    // -- hearing a candidate, and the person's own file ---------------------------

    /// [17] « Écouter » (`replace.js#togglePreview`): ONE stream of the candidate
    /// at the quality the person listens at, at `10^(gain/20)` when the player
    /// normalizes; a second tap stops it and lets the stream go. Old: no button.
    @Test
    fun a_candidate_is_heard_at_the_listening_quality_and_level_like_the_web() {
        val audition = FakeAudition()
        val harness = Harness(audition = audition, quality = "OPUS_128", normalized = true)
        harness.model.openReplace()
        assertTrue(harness.model.state.value.replace!!.canAudition)
        val candidate = TrackActionsFixtures.candidate(gain = -6.0)
        harness.model.toggleAudition(candidate)
        assertEquals(
            listOf(Triple(candidate.key, "OPUS_128", "/cache/preview/candidate.part")),
            harness.service.auditions,
        )
        assertEquals(listOf("play from 0.0 at 0.50"), audition.log)
        assertEquals(candidate.key, harness.model.state.value.replace!!.previewing)
        harness.model.toggleAudition(candidate)
        assertNull(harness.model.state.value.replace!!.previewing)
        assertEquals(1, harness.service.sources.single().closed)
        assertEquals("one stream for one listen", 1, harness.service.auditions.size)
        assertTrue(harness.toasts.entries.isEmpty())
    }

    /// The web's `el.volume = 1` unless normalization is on AND the row has a gain.
    @Test
    fun a_candidate_is_heard_at_full_level_without_normalization_or_gain() {
        val audition = FakeAudition()
        val off = Harness(audition = audition, normalized = false)
        off.model.openReplace()
        off.model.toggleAudition(TrackActionsFixtures.candidate(gain = -6.0))
        val unknown = Harness(audition = audition, normalized = true)
        unknown.model.openReplace()
        unknown.model.toggleAudition(TrackActionsFixtures.candidate())
        assertEquals(listOf(null), off.service.auditions.map { it.second })
        assertEquals(2, audition.log.count { it == "play from 0.0 at 1.00" })
    }

    /// ONE audition element: a second candidate stops the first (its stream
    /// closed), a commit stops what is heard (`applyReplacement` → `stopPreview`).
    @Test
    fun one_candidate_is_heard_at_a_time_and_a_commit_stops_it() {
        val audition = FakeAudition()
        val harness = Harness(audition = audition)
        harness.model.openReplace()
        val first = TrackActionsFixtures.candidate()
        val second = TrackActionsFixtures.candidate(key = "deezer:9", id = "9", title = "Autre", source = "deezer", local = false)
        harness.model.toggleAudition(first)
        harness.model.toggleAudition(second)
        assertEquals(1, harness.service.sources[0].closed)
        assertEquals(second.key, harness.model.state.value.replace!!.previewing)
        harness.model.commitReplace(second)
        assertEquals(1, harness.service.sources[1].closed)
        assertFalse(audition.playing)
    }

    /// The web's `fail`: « Lecture impossible pour ce titre », the row back to
    /// « Écouter » — whether the stream was refused or the decoder could not start.
    @Test
    fun a_candidate_that_cannot_be_heard_says_so() {
        val audition = FakeAudition()
        val refused = Harness(audition = audition)
        refused.service.failAudition = RuntimeException("409")
        refused.model.openReplace()
        refused.model.toggleAudition(TrackActionsFixtures.candidate())
        assertEquals(listOf("Lecture impossible pour ce titre"), refused.toasts.texts())
        assertNull(refused.model.state.value.replace!!.previewing)

        val mute = FakeAudition().apply { starts = false }
        val dead = Harness(audition = mute)
        dead.model.openReplace()
        dead.model.toggleAudition(TrackActionsFixtures.candidate())
        assertEquals(listOf("Lecture impossible pour ce titre"), dead.toasts.texts())
        assertEquals(1, dead.service.sources.single().closed)
    }

    /// No player in the host: no button, and a stray call sends nothing.
    @Test
    fun without_a_player_nothing_is_offered_or_sent() {
        val harness = Harness()
        harness.model.openReplace()
        assertFalse(harness.model.state.value.replace!!.canAudition)
        assertFalse(harness.model.state.value.replace!!.canImport)
        harness.model.toggleAudition(TrackActionsFixtures.candidate())
        harness.model.replaceWithFile("content://x")
        assertTrue(harness.service.auditions.isEmpty())
        assertTrue(harness.service.uploads.isEmpty())
    }

    /// [16] « Importer mon fichier » (`#onFile`): the copy goes up, the imported
    /// row stands in like a candidate (its job followed), the copy is removed.
    @Test
    fun my_own_file_goes_up_then_stands_in_like_the_web() {
        val picked = FakePicked()
        val service = FakeService()
        service.jobsLeft = 1
        val harness = Harness(service = service, picked = picked)
        harness.model.openReplace()
        assertTrue(harness.model.state.value.replace!!.canImport)
        harness.model.replaceWithFile("content://docs/42")
        assertEquals(
            listOf(Triple(TrackActionsFixtures.KEY, "/cache/upload/mon-titre.flac", "mon-titre.flac")),
            service.uploads,
        )
        assertEquals(listOf("/cache/upload/mon-titre.flac"), picked.deleted)
        assertEquals("Remplacement en cours…", harness.toasts.texts().first())
        assertEquals(1, harness.closed)
    }

    /// A file the server set aside says the web's sentence; any other failure
    /// « Import impossible : … »; the button comes back and the copy is removed.
    @Test
    fun a_file_that_cannot_stand_in_says_why() {
        val picked = FakePicked()
        val refused = Harness(picked = picked)
        refused.service.failUpload = NzException.Invalid("Fichier refusé (format non géré ou quota atteint)")
        refused.model.openReplace()
        refused.model.replaceWithFile("content://docs/42")
        assertEquals(listOf("Fichier refusé (format non géré ou quota atteint)"), refused.toasts.texts())
        assertFalse(refused.model.state.value.replace!!.uploading)

        val cut = Harness(picked = picked)
        cut.service.failUpload = RuntimeException("réseau coupé")
        cut.model.openReplace()
        cut.model.replaceWithFile("content://docs/42")
        assertEquals(listOf("Import impossible : réseau coupé"), cut.toasts.texts())
        assertEquals(2, picked.deleted.size)
        assertEquals(0, cut.closed)
    }

    /// Closing on a dead link: the stream stops BEFORE its player is let go. Old: after.
    @Test
    fun stopping_a_candidate_stops_its_stream_before_its_player() {
        lateinit var harness: Harness
        val order = mutableListOf<Int>()
        val audition = object : FakeAudition() {
            override fun release() {
                order += harness.service.sources.last().closed
                super.release()
            }
        }
        harness = Harness(audition = audition)
        harness.model.openReplace()
        harness.model.toggleAudition(TrackActionsFixtures.candidate())
        harness.model.close()
        assertEquals(listOf(1), order)
    }

    /// A stop while the decoder still opens: the player it ends up starting is
    /// released, not only paused. Old: "pause" last, one leaked `MediaPlayer`.
    @Test
    fun a_player_that_starts_after_the_stop_is_released() {
        lateinit var harness: Harness
        val audition = object : FakeAudition() {
            override fun play(source: PreviewSource, fromSeconds: Double, volume: Float): Boolean {
                harness.model.stopAudition()
                return super.play(source, fromSeconds, volume)
            }
        }
        harness = Harness(audition = audition)
        harness.model.openReplace()
        harness.model.toggleAudition(TrackActionsFixtures.candidate())
        assertEquals(listOf("play from 0.0 at 1.00", "pause", "release"), audition.log.takeLast(3))
    }

    /// A second candidate tapped while the first still opens: the first's late
    /// player is let go before the second starts, never on top of it.
    @Test
    fun a_second_candidate_waits_for_the_first_to_let_go() {
        lateinit var harness: Harness
        val second = TrackActionsFixtures.candidate(key = "deezer:9", id = "9", title = "Autre", source = "deezer", local = false)
        val opened = java.util.concurrent.CountDownLatch(1)
        val secondPlays = java.util.concurrent.CountDownLatch(1)
        val plays = java.util.concurrent.atomic.AtomicInteger()
        val lateRelease = java.util.concurrent.CountDownLatch(2)
        val audition = object : FakeAudition() {
            override fun play(source: PreviewSource, fromSeconds: Double, volume: Float): Boolean {
                val first = plays.getAndIncrement() == 0
                if (first) opened.await() else secondPlays.countDown()
                return super.play(source, fromSeconds, volume)
            }
            override fun release() {
                super.release()
                lateRelease.countDown()
            }
        }
        val within = java.util.concurrent.TimeUnit.SECONDS
        harness = Harness(audition = audition, io = Dispatchers.IO)
        harness.model.openReplace()
        // The candidates' own reads run on `io` too: the sheet is there once drawn.
        harness.model.toggleAudition(TrackActionsFixtures.candidate())
        while (plays.get() == 0) Thread.sleep(5)
        harness.model.toggleAudition(second)
        // Old: the second plays here, over a first that still opens.
        assertFalse("starts over the first", secondPlays.await(300, java.util.concurrent.TimeUnit.MILLISECONDS))
        opened.countDown()
        assertTrue("the first is let go", lateRelease.await(10, within))
        assertTrue("then the second plays", secondPlays.await(10, within))
        assertEquals(second.key, harness.model.state.value.replace!!.previewing)
    }
}
