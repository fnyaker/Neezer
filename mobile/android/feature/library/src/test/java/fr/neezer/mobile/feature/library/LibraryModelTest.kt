package fr.neezer.mobile.feature.library

import fr.neezer.mobile.bridge.NzForeground
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.nz_ffi.FavoriteIdsData
import uniffi.nz_ffi.FolderDeleted
import uniffi.nz_ffi.LibraryAlbum
import uniffi.nz_ffi.LibraryArtist
import uniffi.nz_ffi.LibraryTree
import uniffi.nz_ffi.NzException
import uniffi.nz_ffi.PlaylistCreatedIn
import uniffi.nz_ffi.TrackRow
import uniffi.nz_ffi.UploadUsageData

/**
 * The library's logic, on the JVM (the screen standard: the data, the failure and
 * the click are the models', and fakes prove them without JNA, a `.so` or a
 * device).
 *
 * What each group is really about:
 *
 * - **one leaf is one request**, and a warm open paints the device's copy before
 *   it asks — the double `Ready` emission must not double the route (MB5's and
 *   MB7's trap);
 * - **a leaf that was never opened costs nothing**;
 * - **a folder write moves the tree first**, sends ONE order, and rolls back with
 *   a toast when it is refused — offline included;
 * - **nothing to show is a cause and a working « Réessayer »**, never a spinner;
 * - **one action, one command** for the player.
 */
class LibraryModelTest {

    // -- fakes -----------------------------------------------------------------

    private class FakeLibrary(
        var cachedFavorites: LibraryRows? = FakeRows(LibraryFixtures.rows(40)),
        var freshFavorites: LibraryRows = FakeRows(LibraryFixtures.rows(40)),
        var cachedTree: LibraryTree? = LibraryFixtures.tree(),
        var freshTree: LibraryTree = LibraryFixtures.tree(),
        var cachedArtists: List<LibraryArtist>? = LibraryFixtures.artists(),
        var freshArtists: List<LibraryArtist> = LibraryFixtures.artists(),
        var cachedAlbums: List<LibraryAlbum>? = LibraryFixtures.albums(),
        var freshAlbums: List<LibraryAlbum> = LibraryFixtures.albums(),
        var cachedLocal: LibraryRows? = FakeRows(listOf(LibraryFixtures.row("Ma prise", 0, "Nadia"))),
        var freshLocal: LibraryRows = FakeRows(listOf(LibraryFixtures.row("Ma prise", 0, "Nadia"))),
        var cachedUsage: UploadUsageData? = LibraryFixtures.usage(),
        var freshUsage: UploadUsageData = LibraryFixtures.usage(),
        var cachedDislikes: LibraryRows? = FakeRows(listOf(LibraryFixtures.row("Trop fort", 0, "Bruit"))),
        var freshDislikes: LibraryRows = FakeRows(listOf(LibraryFixtures.row("Trop fort", 0, "Bruit"))),
        var cachedUnavailable: LibraryRows? = FakeRows(emptyList()),
        var freshUnavailable: LibraryRows = FakeRows(emptyList()),
        var supported: Boolean? = true,
    ) : LibraryService {
        var favoritesCalls = 0
        var cachedFavoritesCalls = 0
        var treeCalls = 0
        var cachedTreeCalls = 0
        var artistCalls = 0
        var albumCalls = 0
        var localCalls = 0
        var usageCalls = 0
        var dislikeCalls = 0
        var unavailableCalls = 0
        var probeCalls = 0
        var removed = mutableListOf<String>()
        val likes = mutableListOf<Pair<String, Boolean>>()
        var likeFails = false

        override suspend fun setLiked(key: String, liked: Boolean) {
            likes += key to liked
            if (likeFails) error("hors ligne")
        }
        val orders = mutableListOf<List<String>>()
        /** Les noms des playlists créées, dans l'ordre. */
        val created = mutableListOf<String>()
        var failFavorites: Exception? = null
        var failTree: Exception? = null
        var failCreate: Exception? = null
        var failCreatePlaylist: Exception? = null
        var failRename: Exception? = null
        var failDelete: Exception? = null
        var failMove: Exception? = null
        var failRemoveDislike: Exception? = null
        var gateTree: CompletableDeferred<Unit>? = null
        var gateOrder: CompletableDeferred<Unit>? = null

        override suspend fun cachedTree(): LibraryTree? {
            cachedTreeCalls++
            return cachedTree
        }

        override suspend fun tree(): LibraryTree {
            treeCalls++
            gateTree?.await()
            failTree?.let { throw it }
            return freshTree
        }

        override suspend fun foldersSupported(): Boolean? {
            probeCalls++
            return supported
        }

        override suspend fun createPlaylist(title: String): String {
            failCreatePlaylist?.let { throw it }
            created += title
            return "41"
        }

        override suspend fun createFolder(title: String): LibraryTree {
            failCreate?.let { throw it }
            val folder = LibraryFixtures.folder(
                "ffffffff-1111-4111-8111-0000000000aa",
                title,
                2,
                0u,
            )
            freshTree = freshTree.copy(folders = freshTree.folders + folder)
            return freshTree
        }

        override suspend fun renameFolder(id: String, title: String): LibraryTree {
            failRename?.let { throw it }
            freshTree = freshTree.copy(
                folders = freshTree.folders.map { if (it.id == id) it.copy(title = title) else it },
            )
            return freshTree
        }

        /** Holds a move or a deletion on its way. */
        var gateMove: kotlinx.coroutines.CompletableDeferred<Unit>? = null

        override suspend fun deleteFolder(id: String): FolderDeleted {
            gateMove?.await()
            failDelete?.let { throw it }
            val folder = freshTree.folders.first { it.id == id }
            val held = freshTree.playlists.filter { it.folderId == id }.map { it.id }
            freshTree = freshTree.copy(
                folders = freshTree.folders.filter { it.id != id },
                playlists = freshTree.playlists.map { if (it.folderId == id) it.copy(folderId = null) else it },
            )
            return FolderDeleted(tree = freshTree, id = id, title = folder.title, playlists = held)
        }

        /** Every « Annuler »: (id, title, order), in order. */
        val restored = mutableListOf<Triple<String, String, List<String>>>()
        var failRestore: Exception? = null

        override suspend fun restoreFolder(id: String, title: String, playlists: List<String>): LibraryTree {
            restored += Triple(id, title, playlists)
            failRestore?.let { throw it }
            freshTree = freshTree.copy(
                folders = freshTree.folders + LibraryFixtures.folder(id, title, 9, playlists.size.toUInt()),
                playlists = freshTree.playlists.map { if (it.id in playlists) it.copy(folderId = id) else it },
            )
            return freshTree
        }

        /** Every « Nouvelle playlist ici »: (title, folder). */
        val createdIn = mutableListOf<Pair<String, String>>()

        override suspend fun createPlaylistIn(title: String, folder: String): PlaylistCreatedIn {
            failCreatePlaylist?.let { throw it }
            createdIn += title to folder
            val card = LibraryFixtures.playlist("abababab-1111-4111-8111-000000000001", title, folder = folder, tracks = 0u)
            freshTree = freshTree.copy(playlists = listOf(card) + freshTree.playlists)
            return PlaylistCreatedIn(id = card.id, tree = freshTree)
        }

        override suspend fun reorderFolders(ids: List<String>): LibraryTree {
            orders += ids
            gateOrder?.await()
            val byId = freshTree.folders.associateBy { it.id }
            freshTree = freshTree.copy(folders = ids.mapNotNull { byId[it] })
            return freshTree
        }

        override suspend fun reorderContainer(folder: String?, ids: List<String>): LibraryTree {
            orders += ids
            gateOrder?.await()
            return freshTree
        }

        var flushes = 0

        override fun flushFolderOrders() {
            flushes += 1
        }

        override suspend fun movePlaylistTo(playlistId: String, folder: String?): LibraryTree {
            gateMove?.await()
            failMove?.let { throw it }
            freshTree = moveLocally(freshTree, playlistId, folder, listOf(playlistId))
            return freshTree
        }

        override suspend fun cachedFavorites(): LibraryRows? {
            cachedFavoritesCalls++
            return cachedFavorites
        }

        override suspend fun favorites(): LibraryRows {
            favoritesCalls++
            failFavorites?.let { throw it }
            return freshFavorites
        }

        override suspend fun cachedArtists(): List<LibraryArtist>? = cachedArtists

        override suspend fun artists(): List<LibraryArtist> {
            artistCalls++
            return freshArtists
        }

        override suspend fun cachedAlbums(): List<LibraryAlbum>? = cachedAlbums

        override suspend fun albums(): List<LibraryAlbum> {
            albumCalls++
            return freshAlbums
        }

        override suspend fun cachedLocal(): LibraryRows? = cachedLocal

        override suspend fun local(): LibraryRows {
            localCalls++
            return freshLocal
        }

        override suspend fun cachedUsage(): UploadUsageData? = cachedUsage

        override suspend fun usage(): UploadUsageData {
            usageCalls++
            return freshUsage
        }

        override suspend fun cachedDislikes(): LibraryRows? = cachedDislikes

        override suspend fun dislikes(): LibraryRows {
            dislikeCalls++
            return freshDislikes
        }

        var gateDislike: CompletableDeferred<Unit>? = null

        override suspend fun removeDislike(key: String) {
            removed += key
            gateDislike?.await()
            failRemoveDislike?.let { throw it }
        }

        var archiveRefs: List<String> = emptyList()
        val archived = mutableListOf<List<String>>()

        override suspend fun favoritesArchiveRefs(): List<String> = archiveRefs

        override suspend fun archiveTracks(ids: List<String>): uniffi.nz_ffi.ArchiveLot {
            archived += ids
            return uniffi.nz_ffi.ArchiveLot(queued = ids.size.toUInt(), dropped = 0u, busy = false)
        }

        override suspend fun cachedUnavailable(): LibraryRows? = cachedUnavailable

        override suspend fun unavailable(): LibraryRows {
            unavailableCalls++
            return freshUnavailable
        }

        override suspend fun favoriteIds(): FavoriteIdsData = LibraryFixtures.favoriteIds()

        var places: List<String> = emptyList()
        val deleteCalls = mutableListOf<List<String>>()
        /** What the server keeps of each batch: key → reason; and what it cannot find. */
        var keepOf: Map<String, String> = emptyMap()
        var missingOf: Set<String> = emptySet()
        private val jobs = mutableMapOf<String, List<String>>()

        override suspend fun unavailablePlaces(): List<String> = places

        override suspend fun deleteTracks(keys: List<String>): uniffi.nz_ffi.MutationReport {
            deleteCalls += keys
            if (failDeleteTracks.isNotEmpty()) throw failDeleteTracks.removeAt(0)
            val job = "job-${deleteCalls.size}"
            jobs[job] = keys
            return report(job = job, running = true, total = keys.size)
        }

        /** Every `?best=` asked: (key, n), in order. */
        val bestAsked = mutableListOf<Pair<String, Int>>()
        var bestInFlight = 0
        var bestPeak = 0
        /** A row's answer waits for the test to open its gate. */
        val bestGates = mutableMapOf<String, CompletableDeferred<Unit>>()
        var bestFails: Set<String> = emptySet()
        val replaced = mutableListOf<Pair<String, String>>()
        val replaceStatuses = mutableListOf<String>()

        /** What a status read throws (a restarted server answers 404), and how many times. */
        var failReplaceStatus: Throwable? = null
        var replaceStatusFailures = Int.MAX_VALUE

        /** How many status reads still say « running ». */
        var replaceRunningReads = 0

        /** Holds the status read back: the job is still running. */
        var replaceGate: kotlinx.coroutines.CompletableDeferred<Unit>? = null

        override suspend fun bestReplacements(key: String, n: Int): List<uniffi.nz_ffi.ReplaceCandidate> {
            bestAsked += key to n
            bestInFlight++
            bestPeak = maxOf(bestPeak, bestInFlight)
            try {
                bestGates[key]?.await()
                if (key in bestFails) throw java.io.IOException("Deezer injoignable")
                return listOf(candidate(title = "Ouverture", album = "Le matin"))
            } finally {
                bestInFlight--
            }
        }

        override suspend fun replace(key: String, candidate: String): uniffi.nz_ffi.MutationReport {
            replaced += key to candidate
            return report(job = "job-replace", running = true)
        }

        override suspend fun replaceStatus(job: String): uniffi.nz_ffi.MutationReport {
            replaceStatuses += job
            replaceGate?.await()
            failReplaceStatus?.let { if (replaceStatusFailures-- > 0) throw it }
            if (replaceRunningReads-- > 0) return report(job = job, running = true)
            return report(job = job, running = false, ok = true).copy(playlists = 2u, favorites = 1u)
        }

        /** Status reads that fail, in order, before one answers. */
        val failDeleteStatus = ArrayDeque<Throwable>()

        /** What `POST /api/tracks/delete` throws, in order, before it is accepted. */
        val failDeleteTracks = ArrayDeque<Throwable>()

        val deleteStatuses = mutableListOf<String>()
        var onDeleteStatus: () -> Unit = {}

        /** Another device's deletion of [keys], still running for its first [reads]. */
        fun running(job: String, keys: List<String>, reads: Int = 0) {
            jobs[job] = keys
            stillRunning = reads
        }
        private var stillRunning = 0

        override suspend fun deleteStatus(job: String): uniffi.nz_ffi.MutationReport {
            deleteStatuses += job
            onDeleteStatus()
            if (failDeleteStatus.isNotEmpty()) throw failDeleteStatus.removeAt(0)
            val keys = jobs.getValue(job)
            if (stillRunning > 0) {
                stillRunning--
                return report(job = job, running = true, done = 1, total = keys.size)
            }
            return report(
                job = job,
                running = false,
                ok = true,
                deleted = keys.filter { it !in keepOf && it !in missingOf },
                kept = keys.filter { it in keepOf }.map { uniffi.nz_ffi.KeptTitle(it, keepOf.getValue(it)) },
                missing = keys.filter { it in missingOf },
                done = keys.size,
                total = keys.size,
            )
        }

        private fun report(
            job: String,
            running: Boolean,
            ok: Boolean = true,
            deleted: List<String> = emptyList(),
            kept: List<uniffi.nz_ffi.KeptTitle> = emptyList(),
            missing: List<String> = emptyList(),
            done: Int = 0,
            total: Int = 0,
        ) = uniffi.nz_ffi.MutationReport(
            job = job,
            running = running,
            ok = ok,
            playlists = 0u,
            favorites = 0u,
            deleted = deleted,
            kept = kept,
            missing = missing,
            done = done.toUInt(),
            total = total.toUInt(),
            error = null,
        )

        var onDevice: LibraryRows = FakeRows(LibraryFixtures.rows(3))
        var failDownloads: Exception? = null
        var downloadCalls = 0

        override suspend fun downloads(): LibraryRows {
            downloadCalls++
            failDownloads?.let { throw it }
            return onDevice
        }
    }

    private class FakePlayer : LibraryPlayer {
        data class Play(
            val keys: List<String>,
            val start: Int,
            val contextKind: String,
            val contextId: String,
        )

        val plays = mutableListOf<Play>()
        val shuffled = mutableListOf<Play>()
        val queued = mutableListOf<String>()

        override fun play(tracks: List<TrackRow>, start: Int, contextKind: String, contextId: String) {
            plays += Play(tracks.map { it.key }, start, contextKind, contextId)
        }

        override fun playShuffled(tracks: List<TrackRow>, contextKind: String, contextId: String) {
            shuffled += Play(tracks.map { it.key }, 0, contextKind, contextId)
        }

        override fun playNext(row: TrackRow) {
            queued += row.key
        }

        var flows = 0

        override fun flowFromFavorites() {
            flows++
        }
    }

    /** Les deux clés d'interface, en mémoire : ce que l'appareil retiendrait. */
    private class FakePrefs(
        initialSort: FavoriteSort = FavoriteSort.Position,
        initialDescending: Boolean = false,
    ) : LibraryPrefs {
        override var favoriteSort: FavoriteSort = initialSort
            private set
        override var favoriteDescending: Boolean = initialDescending
            private set
        val saved = mutableListOf<Pair<FavoriteSort, Boolean>>()

        override fun saveFavoriteSort(sort: FavoriteSort, descending: Boolean) {
            saved += sort to descending
            favoriteSort = sort
            favoriteDescending = descending
        }

        val leaves = mutableMapOf<LibraryLeaf, Pair<FavoriteSort, Boolean>>()
        override fun leafSort(leaf: LibraryLeaf) = leaves[leaf] ?: (FavoriteSort.Position to false)
        override fun saveLeafSort(leaf: LibraryLeaf, sort: FavoriteSort, descending: Boolean) {
            leaves[leaf] = sort to descending
        }

        override var artistSort: ArtistSort = ArtistSort.Plays
            private set

        override fun saveArtistSort(sort: ArtistSort) {
            artistSort = sort
        }
    }

    private class Harness(
        val service: FakeLibrary = FakeLibrary(),
        val player: FakePlayer = FakePlayer(),
        val leaf: LibraryLeaf = LibraryLeaf.Favorites,
        prefs: LibraryPrefs = NoLibraryPrefs,
    ) {
        val toasts = mutableListOf<String>()

        /** A toast with an action: its text, its label, its linger, and the action itself. */
        data class ActionToast(val text: String, val label: String, val lingerMs: Long, val run: () -> Unit)

        val actionToasts = mutableListOf<ActionToast>()
        val model = LibraryModel(
            service = service,
            player = player,
            scope = CoroutineScope(Dispatchers.Unconfined),
            io = Dispatchers.Unconfined,
            toast = { toasts += it },
            prefs = prefs,
            toastAction = { text, label, ms, run -> actionToasts += ActionToast(text, label, ms, run) },
            writeScope = CoroutineScope(Dispatchers.Unconfined),
        )

        fun loaded(): Harness {
            model.load(leaf)
            return this
        }

        val state get() = model.state.value
    }

    /**
     * A row's heart flips in the same frame and writes once; a refusal flips it
     * back (the web's `.fav`, optimistic).
     */
    @Test
    fun aRowHeartFlipsAtOnceAndARefusalFlipsItBack() {
        val harness = Harness().loaded()
        val row = LibraryFixtures.row("Ouverture", 0).copy(liked = true)

        harness.model.toggleLike(row)
        assertEquals(false, harness.model.liked(row))
        assertEquals(listOf(row.key to false), harness.service.likes)

        harness.service.likeFails = true
        harness.model.toggleLike(row)
        assertEquals("the refusal puts the heart back", false, harness.model.liked(row))
        assertEquals(listOf(row.key to false, row.key to true), harness.service.likes)
    }

    // -- the data --------------------------------------------------------------

    /**
     * 8 000 favourites cost ONE request, and the copy is what paints first: the
     * cold open asks `/me/favorites` once, the warm one reads the device's copy
     * (`cached`) before its single background refresh — never twice (the two
     * `Ready` emissions of `screenFlow`).
     */
    @Test
    fun eightThousandFavoritesAreOneRequestAndPaintFromTheCopy() {
        val eightThousand = FakeRows(LibraryFixtures.rows(8_000))
        val service = FakeLibrary(cachedFavorites = eightThousand, freshFavorites = eightThousand)
        val harness = Harness(service = service).loaded()

        assertEquals("one request for the whole list", 1, service.favoritesCalls)
        assertEquals("the copy is read once", 1, service.cachedFavoritesCalls)
        val rows = harness.state.favoriteRows
        assertTrue(rows != null)
        assertEquals(8_000, rows!!.len())
        assertEquals("the other leaves are not opened", 0, service.artistCalls)
        assertEquals(0, service.treeCalls)
        assertTrue(harness.state.counts, harness.state.counts.startsWith("8\u202F000 titres"))
    }

    /**
     * « Indisponibles » (`UnavailableList.svelte#deleteSelected`): « Tout
     * sélectionner », a FIRST « Supprimer » only arms the button (no request),
     * the second sends batches of 200 (450 rows = 3 requests, each job polled
     * until it ends), then ONE read of the list. What the server keeps or cannot
     * find has its cause, never a bare count; each row names its playlists.
     */
    @Test
    fun deadRowsAreDeletedInBatchesOfTwoHundredAfterAConfirmation() {
        val dead = LibraryFixtures.rows(450).map { it.copy(unavailable = true) }
        val service = FakeLibrary(cachedUnavailable = null, freshUnavailable = FakeRows(dead))
        service.places = List(450) { if (it == 0) "Voyage, Été" else "" }
        service.keepOf = mapOf("k-401" to "archived")
        service.missingOf = setOf("k-402")
        val toasts = mutableListOf<String>()
        val model = LibraryModel(
            service = service,
            player = FakePlayer(),
            scope = CoroutineScope(Dispatchers.Unconfined),
            io = Dispatchers.Unconfined,
            toast = { toasts += it },
            deletePollMs = 0,
        )
        model.load(LibraryLeaf.Favorites)
        model.selectLeaf(LibraryLeaf.Unavailable)
        assertEquals("Voyage, Été", model.state.value.unavailablePlaces.first())

        model.toggleAllDead()
        assertEquals(450, model.state.value.deadSelected.size)
        model.deleteDead()
        assertTrue("the first tap arms it", model.state.value.deadConfirming)
        assertEquals("and sends nothing", 0, service.deleteCalls.size)

        service.freshUnavailable = FakeRows(dead.filter { it.key == "k-401" || it.key == "k-402" })
        model.deleteDead()
        assertEquals(listOf(200, 200, 50), service.deleteCalls.map { it.size })
        assertEquals(null, model.state.value.deadProgress)
        assertTrue(model.state.value.deadSelected.isEmpty())
        assertEquals("the list is read again ONCE", 2, service.unavailableCalls)
        assertEquals(2, model.state.value.unavailableRows?.len())
        assertEquals(
            listOf(
                "448 titres retirés de la bibliothèque",
                "1 titre conservé : archivé sur le serveur",
                "1 titre non supprimé : introuvable sur le serveur",
            ),
            toasts,
        )

        model.toggleDead("k-401")
        model.toggleAllDead()
        assertEquals("one ticked + the bar's box = every row", 2, model.state.value.deadSelected.size)
        model.deleteDead()
        model.cancelDeadDelete()
        assertTrue(!model.state.value.deadConfirming)
    }

    /**
     * A lost read is asked again, never taken for the end; a job the server
     * forgot is said for what it is, and the list is read again: some of it may
     * be gone. Deezer is not accused of a tunnel.
     */
    @Test
    fun aDeletionWhoseReadsAreLostIsFollowedOrSaysWhy() {
        val dead = LibraryFixtures.rows(3).map { it.copy(unavailable = true) }
        val service = FakeLibrary(cachedUnavailable = null, freshUnavailable = FakeRows(dead))
        val toasts = mutableListOf<String>()
        val model = LibraryModel(
            service = service,
            player = FakePlayer(),
            scope = CoroutineScope(Dispatchers.Unconfined),
            io = Dispatchers.Unconfined,
            toast = { toasts += it },
            causeText = { "cause" },
            deletePollMs = 0,
        )
        model.load(LibraryLeaf.Favorites)
        model.selectLeaf(LibraryLeaf.Unavailable)
        fun delete() {
            model.toggleAllDead()
            model.deleteDead()
            model.deleteDead()
        }

        repeat(8) { service.failDeleteStatus += java.io.IOException("tunnel") }
        delete()
        assertEquals("one deletion, followed through the tunnel", 1, service.deleteCalls.size)
        assertEquals(listOf("3 titres retirés de la bibliothèque"), toasts)

        toasts.clear()
        service.failDeleteStatus += uniffi.nz_ffi.NzException.Server(404u, "job")
        val reads = service.unavailableCalls
        delete()
        assertEquals(
            listOf("3 titres non supprimés : le serveur a perdu la suppression en cours (redémarrage ?)"),
            toasts,
        )
        assertEquals("the list is read again", reads + 1, service.unavailableCalls)

    }

    /**
     * The server runs one deletion per person and names the one at work: it is
     * followed with its progress, what it settled is not asked again, and the
     * rest of the chunk goes once. Old: the chunk re-sent until it was let in.
     */
    @Test
    fun aDeletionBehindAnotherOneFollowsItThenSendsTheRest() {
        val dead = LibraryFixtures.rows(3).map { it.copy(unavailable = true) }
        val keys = dead.map { it.key }
        val service = FakeLibrary(cachedUnavailable = null, freshUnavailable = FakeRows(dead))
        val toasts = mutableListOf<String>()
        val model = LibraryModel(
            service = service,
            player = FakePlayer(),
            scope = CoroutineScope(Dispatchers.Unconfined),
            io = Dispatchers.Unconfined,
            toast = { toasts += it },
            causeText = { "cause" },
            deletePollMs = 0,
        )
        val drawn = mutableListOf<Pair<Int, Int>?>()
        service.onDeleteStatus = { drawn += model.state.value.deadProgress }
        model.load(LibraryLeaf.Favorites)
        model.selectLeaf(LibraryLeaf.Unavailable)
        fun delete(vararg answers: Throwable) {
            toasts.clear()
            drawn.clear()
            service.deleteCalls.clear()
            service.deleteStatuses.clear()
            service.failDeleteTracks += answers
            model.toggleAllDead()
            model.deleteDead()
            model.deleteDead()
        }
        fun sent() = service.deleteCalls.map { it.toSet() }
        val running = NzException.Conflict("a deletion is already running", "other")

        // It took one of ours, and one that is not; two of its reads find it at work.
        service.running("other", listOf(keys[0], "elsewhere"), reads = 2)
        delete(running)
        assertEquals("the rest, once", listOf(keys.toSet(), keys.drop(1).toSet()), sent())
        assertEquals(listOf("other", "other", "other", "job-2"), service.deleteStatuses)
        assertEquals("its progress is drawn", listOf(0 to 3, 1 to 3, 1 to 3), drawn.take(3))
        assertEquals(listOf("3 titres retirés de la bibliothèque"), toasts)

        // It was this very chunk, whose answer was lost: nothing is left to send.
        service.running("other", keys)
        delete(running)
        assertEquals(listOf(keys.toSet()), sent())
        assertEquals(listOf("3 titres retirés de la bibliothèque"), toasts)

        // Forgotten by the server (404): it ended, and took what is no longer there.
        service.failDeleteStatus += NzException.Server(404u, "unknown job")
        service.missingOf = setOf(keys[0])
        delete(running)
        assertEquals(listOf(keys.toSet(), keys.toSet()), sent())
        assertEquals(listOf("3 titres retirés de la bibliothèque"), toasts)

        // Followed once per chunk: a third deletion slipped in is the cause said.
        service.missingOf = emptySet()
        service.running("other", listOf("elsewhere"))
        delete(running, running)
        assertEquals(listOf(keys.toSet(), keys.toSet()), sent())
        assertEquals(listOf("3 titres non supprimés : une autre suppression est déjà en cours"), toasts)
        assertEquals(null, model.state.value.deadProgress)
    }

    /**
     * A `409` that names no job (an older server, or the instant before the other
     * deletion has one): the chunk is asked again, a bounded number of times, and
     * what the other took is not « introuvable ».
     */
    @Test
    fun aDeletionBehindAnUnnamedOneWaitsForItsTurn() {
        val dead = LibraryFixtures.rows(3).map { it.copy(unavailable = true) }
        val service = FakeLibrary(cachedUnavailable = null, freshUnavailable = FakeRows(dead))
        val toasts = mutableListOf<String>()
        val model = LibraryModel(
            service = service,
            player = FakePlayer(),
            scope = CoroutineScope(Dispatchers.Unconfined),
            io = Dispatchers.Unconfined,
            toast = { toasts += it },
            causeText = { "cause" },
            deletePollMs = 0,
        )
        model.load(LibraryLeaf.Favorites)
        model.selectLeaf(LibraryLeaf.Unavailable)
        fun delete(running: Int) {
            toasts.clear()
            service.deleteCalls.clear()
            repeat(running) {
                service.failDeleteTracks += uniffi.nz_ffi.NzException.Conflict("a deletion is already running", null)
            }
            model.toggleAllDead()
            model.deleteDead()
            model.deleteDead()
        }

        service.missingOf = setOf(dead[0].key)
        delete(running = 4)
        assertEquals(5, service.deleteCalls.size)
        assertEquals(listOf("3 titres retirés de la bibliothèque"), toasts)

        service.missingOf = emptySet()
        repeat(2) { service.failDeleteTracks += uniffi.nz_ffi.NzException.Conflict("a deletion is already running", null) }
        service.failDeleteTracks += uniffi.nz_ffi.NzException.Server(404u, "not found")
        delete(running = 0)
        assertEquals("the other one took them all", listOf("3 titres retirés de la bibliothèque"), toasts)

        delete(running = 1_000)
        assertEquals(listOf("3 titres non supprimés : une autre suppression est déjà en cours"), toasts)
        assertTrue("it ends", service.deleteCalls.size < 100)
        assertEquals(null, model.state.value.deadProgress)
    }

    /** The system's back on « Indisponibles »: the question, the selection, then the page. */
    @Test
    fun aBackLeavesTheQuestionThenTheSelectionThenTheFilter() {
        val dead = LibraryFixtures.rows(3).map { it.copy(unavailable = true) }
        val model = LibraryModel(
            service = FakeLibrary(cachedUnavailable = null, freshUnavailable = FakeRows(dead)),
            player = FakePlayer(),
            scope = CoroutineScope(Dispatchers.Unconfined),
            io = Dispatchers.Unconfined,
            toast = {},
        )
        model.load(LibraryLeaf.Favorites)
        model.filterFavorites("été")
        assertEquals(Opened.Filter, model.state.value.opened)
        model.selectLeaf(LibraryLeaf.Unavailable)
        assertEquals("another leaf's filter is not this one's", null, model.state.value.opened)
        model.toggleAllDead()
        model.deleteDead()
        val closed = mutableListOf<Opened?>()
        repeat(3) {
            closed += model.state.value.opened
            model.closeOpened()
        }
        assertEquals(listOf(Opened.Confirming, Opened.Selection, null), closed)
        model.selectLeaf(LibraryLeaf.Favorites)
        model.closeOpened()
        assertEquals("", model.state.value.favoriteFilter)
    }

    /**
     * « Indisponibles » on a wide screen (`UnavailableList.svelte`, desktop): a
     * row that reaches the screen asks ITS safest stand-ins, `?best=2`, two rows
     * at a time — five rows on screen are five requests, never more than two in
     * flight — and a row seen again asks nothing.
     */
    @Test
    fun deadRowsAskTheirStandInsTwoAtATimeAndOncePerRow() {
        val dead = LibraryFixtures.rows(5).map { it.copy(unavailable = true) }
        val service = FakeLibrary(cachedUnavailable = null, freshUnavailable = FakeRows(dead))
        val gates = dead.associate { it.key to CompletableDeferred<Unit>() }
        service.bestGates.putAll(gates)
        val model = LibraryModel(
            service = service,
            player = FakePlayer(),
            scope = CoroutineScope(Dispatchers.Unconfined),
            io = Dispatchers.Unconfined,
            toast = {},
        )
        model.load(LibraryLeaf.Favorites)
        model.selectLeaf(LibraryLeaf.Unavailable)
        assertEquals("opening the leaf asks no stand-in", 0, service.bestAsked.size)

        dead.forEach { model.showSuggestions(it.key) }
        assertEquals("two in flight, the rest wait", 2, service.bestAsked.size)
        assertEquals(listOf(2, 2), service.bestAsked.map { it.second })
        assertNull(model.state.value.deadSuggestions.getValue(dead[0].key).candidates)

        gates.getValue(dead[0].key).complete(Unit)
        assertEquals("an answer lets the next row ask", 3, service.bestAsked.size)
        gates.values.forEach { it.complete(Unit) }
        assertEquals(dead.map { it.key }, service.bestAsked.map { it.first })
        assertEquals("never more than two at once", 2, service.bestPeak)
        assertEquals(1, model.state.value.deadSuggestions.getValue(dead[4].key).candidates?.size)

        dead.forEach { model.showSuggestions(it.key) }
        assertEquals("a row seen again asks nothing", 5, service.bestAsked.size)
    }

    /** A failure is no answer about the title: « Réessayer » asks again, a scroll never does. */
    @Test
    fun aFailedStandInReadIsRetriedOnlyByItsButton() {
        val dead = LibraryFixtures.rows(1).map { it.copy(unavailable = true) }
        val service = FakeLibrary(cachedUnavailable = null, freshUnavailable = FakeRows(dead))
        service.bestFails = setOf(dead[0].key)
        val model = LibraryModel(
            service = service,
            player = FakePlayer(),
            scope = CoroutineScope(Dispatchers.Unconfined),
            io = Dispatchers.Unconfined,
            toast = {},
        )
        model.load(LibraryLeaf.Favorites)
        model.selectLeaf(LibraryLeaf.Unavailable)
        model.showSuggestions(dead[0].key)
        assertTrue(model.state.value.deadSuggestions.getValue(dead[0].key).failed)
        model.showSuggestions(dead[0].key)
        assertEquals(1, service.bestAsked.size)

        service.bestFails = emptySet()
        model.wantSuggestions(dead[0].key)
        assertEquals(2, service.bestAsked.size)
        assertFalse(model.state.value.deadSuggestions.getValue(dead[0].key).failed)
        model.wantSuggestions(dead[0].key)
        assertEquals("an answer is kept", 2, service.bestAsked.size)
    }

    /**
     * An inline « Remplacer » (`pick` → `applyReplacement`): ONE `POST /api/replace`
     * with the candidate's id, the web's sentence, the row leaves at once, its job
     * is followed (« Mis à jour dans … ») and the list is read again ONCE, at the end.
     */
    @Test
    fun anInlineReplacementIsOneRequestThenItsJob() {
        val dead = LibraryFixtures.rows(3).map { it.copy(unavailable = true) }
        val service = FakeLibrary(cachedUnavailable = null, freshUnavailable = FakeRows(dead))
        val toasts = mutableListOf<String>()
        val model = LibraryModel(
            service = service,
            player = FakePlayer(),
            scope = CoroutineScope(Dispatchers.Unconfined),
            io = Dispatchers.Unconfined,
            toast = { toasts += it },
            replacePollMs = 0,
        )
        model.load(LibraryLeaf.Favorites)
        model.selectLeaf(LibraryLeaf.Unavailable)
        assertEquals(1, service.unavailableCalls)
        val row = dead[0]
        val stand = candidate(title = row.title, album = "Le matin")
        val job = kotlinx.coroutines.CompletableDeferred<Unit>()
        service.replaceGate = job
        model.pickSuggestion(row, stand)
        model.pickSuggestion(row, stand)
        assertTrue("gone at once", row.key in model.state.value.deadDropped)
        job.complete(Unit)
        assertEquals("one request, a second press sends nothing", listOf(row.key to stand.id), service.replaced)
        assertEquals("the server still lists it: its word wins", emptySet<String>(), model.state.value.deadDropped)
        assertTrue(model.state.value.deadReplacing.isEmpty())
        assertEquals(listOf("job-replace"), service.replaceStatuses)
        assertEquals(
            listOf("« ${row.title} » remplacé par la version de « Le matin »", "Mis à jour dans 2 playlists et favoris"),
            toasts,
        )
        assertEquals("the list is read again once, at the job's end", 2, service.unavailableCalls)

        // Another title: « X remplace Y ».
        toasts.clear()
        model.pickSuggestion(dead[1], candidate(title = "Autre chose", album = ""))
        assertEquals("« Autre chose » remplace « ${dead[1].title} »", toasts.first())
    }

    /** The job's follow-up waits for the screen: its bounded reads are not spent in the background. */
    @Test
    fun aReplacementIsNotPolledInTheBackground() = kotlinx.coroutines.test.runTest {
        val dispatcher = kotlinx.coroutines.test.UnconfinedTestDispatcher(testScheduler)
        val dead = LibraryFixtures.rows(2).map { it.copy(unavailable = true) }
        val service = FakeLibrary(cachedUnavailable = null, freshUnavailable = FakeRows(dead))
        service.replaceRunningReads = 1
        val toasts = mutableListOf<String>()
        val model = LibraryModel(
            service = service,
            player = FakePlayer(),
            scope = CoroutineScope(dispatcher),
            io = dispatcher,
            toast = { toasts += it },
        )
        model.load(LibraryLeaf.Favorites)
        model.selectLeaf(LibraryLeaf.Unavailable)
        model.pickSuggestion(dead[0], candidate(title = dead[0].title, album = "Le matin"))
        testScheduler.advanceTimeBy(1_001)
        assertEquals("the first read, one beat after the write", 1, service.replaceStatuses.size)
        try {
            NzForeground.report(false)
            testScheduler.advanceTimeBy(10 * 60_000L)
            assertEquals("away (old: read, and its toast lost)", 1, service.replaceStatuses.size)
            NzForeground.report(true)
            testScheduler.runCurrent()
            assertEquals("one read at once", 2, service.replaceStatuses.size)
            assertEquals("Mis à jour dans 2 playlists et favoris", toasts.last())
        } finally {
            NzForeground.report(true)
        }
    }

    private fun replacing(service: FakeLibrary, toasts: MutableList<String>, dead: TrackRow) {
        val model = LibraryModel(
            service = service,
            player = FakePlayer(),
            scope = CoroutineScope(Dispatchers.Unconfined),
            io = Dispatchers.Unconfined,
            toast = { toasts += it },
            replacePollMs = 0,
            causeText = { (it as? NzException.Server)?.detail ?: "Hors ligne" },
        )
        model.load(LibraryLeaf.Favorites)
        model.selectLeaf(LibraryLeaf.Unavailable)
        model.pickSuggestion(dead, candidate(title = dead.title, album = "Le matin"))
    }

    /** `followJobToEnd`: a job the server forgot is asked once, and said; a lost read is only retried. */
    @Test
    fun aForgottenReplacementStopsAtOnceAndSaysSo() {
        val dead = LibraryFixtures.rows(2).map { it.copy(unavailable = true) }
        val service = FakeLibrary(cachedUnavailable = null, freshUnavailable = FakeRows(dead))
        service.failReplaceStatus = NzException.Server(404u, "unknown job")
        val toasts = mutableListOf<String>()
        replacing(service, toasts, dead[0])
        assertEquals("old: 40 reads", 1, service.replaceStatuses.size)
        assertEquals(
            "Le résultat n'a pas pu être lu : unknown job",
            toasts.last(),
        )

        val blip = FakeLibrary(cachedUnavailable = null, freshUnavailable = FakeRows(dead))
        blip.failReplaceStatus = NzException.Offline()
        blip.replaceStatusFailures = 2
        toasts.clear()
        replacing(blip, toasts, dead[0])
        assertEquals("a tunnel is not a verdict", 3, blip.replaceStatuses.size)
        assertEquals("Mis à jour dans 2 playlists et favoris", toasts.last())
    }

    /** The track menu's watch, shared: a dead link is asked six times, further and further apart, then said. */
    @Test
    fun aReplacementTheLinkLostBacksOffThenSaysSo() = kotlinx.coroutines.test.runTest {
        val dispatcher = kotlinx.coroutines.test.UnconfinedTestDispatcher(testScheduler)
        val dead = LibraryFixtures.rows(2).map { it.copy(unavailable = true) }
        val service = FakeLibrary(cachedUnavailable = null, freshUnavailable = FakeRows(dead))
        service.failReplaceStatus = NzException.Offline()
        val toasts = mutableListOf<String>()
        val model = LibraryModel(
            service = service,
            player = FakePlayer(),
            scope = CoroutineScope(dispatcher),
            io = dispatcher,
            toast = { toasts += it },
            causeText = { "Hors ligne" },
        )
        model.load(LibraryLeaf.Favorites)
        model.selectLeaf(LibraryLeaf.Unavailable)
        val start = testScheduler.currentTime
        model.pickSuggestion(dead[0], candidate(title = dead[0].title, album = "Le matin"))
        val at = mutableListOf<Long>()
        repeat(240) {
            testScheduler.runCurrent()
            while (at.size < service.replaceStatuses.size) at += testScheduler.currentTime - start
            testScheduler.advanceTimeBy(500)
        }
        // Before: 40 reads, one a second from the write on, then silence.
        assertEquals(listOf(1_000L, 3_000L, 7_000L, 15_000L, 30_000L, 45_000L), at)
        assertEquals("Le résultat n'a pas pu être lu : Hors ligne", toasts.last())
    }

    /** With the provider off, the server cannot verify: the toast says so. */
    @Test
    fun aDeletionTheServerCannotVerifySaysWhy() {
        val toasts = deletionToasts(0, listOf(uniffi.nz_ffi.KeptTitle("k", "no provider")), listOf("introuvable sur le serveur"))
        assertEquals(
            listOf(
                "1 titre non supprimé : la source est désactivée, impossible de vérifier qu'ils ont disparu",
                "1 titre non supprimé : introuvable sur le serveur",
            ),
            toasts,
        )
    }

    /** A leaf reads once, the first time it opens — and never again. */
    @Test
    fun aLeafIsAskedOnceAndOnlyWhenItOpens() {
        val service = FakeLibrary()
        val harness = Harness(service = service).loaded()
        assertEquals(0, service.artistCalls)

        harness.model.selectLeaf(LibraryLeaf.Artists)
        harness.model.selectLeaf(LibraryLeaf.Artists)
        assertEquals(1, service.artistCalls)
        assertEquals(2, harness.state.shownArtists.size)

        harness.model.selectLeaf(LibraryLeaf.Albums)
        assertEquals(1, service.albumCalls)

        harness.model.selectLeaf(LibraryLeaf.Playlists)
        assertEquals(1, service.treeCalls)
        assertEquals("every section, empty folders included", 5, harness.state.sections.size)

        harness.model.selectLeaf(LibraryLeaf.Local)
        assertEquals(1, service.localCalls)
        assertEquals("the quota is this leaf's own request", 1, service.usageCalls)
        assertEquals(20.0, harness.state.usage?.percent ?: 0.0, 0.001)

        harness.model.selectLeaf(LibraryLeaf.Unavailable)
        assertEquals(1, service.unavailableCalls)

        harness.model.selectLeaf(LibraryLeaf.Dislikes)
        assertEquals(1, service.dislikeCalls)

        // Back to the favourites: the handle it already has, no second request.
        harness.model.selectLeaf(LibraryLeaf.Favorites)
        assertEquals(1, service.favoritesCalls)
    }

    /**
     * Back on the library after a playlist was renamed on its page, an album
     * hearted on its own: only the shelf that moved is asked again, once, and
     * nothing is asked when nothing moved (reported 2026-12-03: « plein de
     * trucs qui ne se mettent pas bien à jour »). A tab never opened reads
     * nothing.
     */
    @Test
    fun aShelfChangedElsewhereIsReadAgainOnceOnTheWayBack() {
        val service = FakeLibrary()
        val unopened = Harness(service = FakeLibrary())
        fr.neezer.mobile.bridge.NzLibrary.changed(fr.neezer.mobile.bridge.NzShelf.Playlists)
        unopened.model.refreshStale()
        assertEquals("a tab never opened reads nothing", 0, unopened.service.treeCalls)

        val harness = Harness(service = service, leaf = LibraryLeaf.Playlists).loaded()
        assertEquals(1, service.treeCalls)
        harness.model.refreshStale()
        assertEquals("nothing moved: no request", 1, service.treeCalls)

        fr.neezer.mobile.bridge.NzLibrary.changed(fr.neezer.mobile.bridge.NzShelf.Albums)
        harness.model.refreshStale()
        assertEquals("another shelf moved: this one is not asked", 1, service.treeCalls)

        fr.neezer.mobile.bridge.NzLibrary.changed(fr.neezer.mobile.bridge.NzShelf.Playlists)
        harness.model.refreshStale()
        harness.model.refreshStale()
        assertEquals("its shelf moved: asked again, once", 2, service.treeCalls)

        // The albums leaf moved while away: its first visit reads, the next does not.
        harness.model.selectLeaf(LibraryLeaf.Albums)
        assertEquals(1, service.albumCalls)
        fr.neezer.mobile.bridge.NzLibrary.favoriteChanged("album")
        harness.model.selectLeaf(LibraryLeaf.Albums)
        harness.model.selectLeaf(LibraryLeaf.Albums)
        assertEquals(2, service.albumCalls)
    }

    /**
     * `actions.js#FAVORITES_FRESH_AGE`: back on the library, a list older than a
     * minute is asked again once (another device may have changed it), a younger one
     * never. A heart tapped here asks nothing: the core moves the title itself, but
     * for a title it could not show.
     */
    @Test
    fun aListOlderThanAMinuteIsReadAgainAndAHeartAsksNothing() {
        var now = 0L
        val service = FakeLibrary()
        val model = LibraryModel(
            service = service,
            player = FakePlayer(),
            scope = CoroutineScope(Dispatchers.Unconfined),
            io = Dispatchers.Unconfined,
            toast = {},
            clock = { now },
        )
        model.load(LibraryLeaf.Favorites)
        now = LibraryModel.FRESH_MS - 1
        model.refreshStale()
        assertEquals("a visit a moment later", 1, service.favoritesCalls)

        var missed = 0uL
        val real = fr.neezer.mobile.bridge.NzLikes.missed
        fr.neezer.mobile.bridge.NzLikes.missed = { missed }
        try {
            fr.neezer.mobile.bridge.NzLikes.announced(emptyList())
            model.refreshStale()
            val calls = service.favoritesCalls
            fr.neezer.mobile.bridge.NzLikes.touch("k-heart", true)
            fr.neezer.mobile.bridge.NzLikes.announced(listOf("k-heart"))
            model.refreshStale()
            assertEquals("a heart asks nothing", calls, service.favoritesCalls)
            missed = 1uL
            fr.neezer.mobile.bridge.NzLikes.announced(listOf("k-heart"))
            model.refreshStale()
            model.refreshStale()
            assertEquals("a title the core could not show: once", calls + 1, service.favoritesCalls)

            now += LibraryModel.FRESH_MS
            model.refreshStale()
            model.refreshStale()
            assertEquals("a minute old: once", calls + 2, service.favoritesCalls)
        } finally {
            fr.neezer.mobile.bridge.NzLikes.missed = real
        }
    }

    /** A title replaced from its sheet leaves « Indisponibles » at once, selection included. */
    @Test
    fun aTitleSettledElsewhereLeavesTheDeadList() {
        val dead = LibraryFixtures.rows(3).map { it.copy(unavailable = true) }
        val rows = FakeRows(dead)
        val harness = Harness(service = FakeLibrary(cachedUnavailable = null, freshUnavailable = rows), leaf = LibraryLeaf.Unavailable).loaded()
        harness.model.toggleDead("k-1")
        harness.model.dropSettledDead()
        assertEquals(emptySet<String>(), harness.state.deadDropped)
        rows.items = dead.map { if (it.key == "k-1") it.copy(unavailable = false) else it }
        harness.model.dropSettledDead()
        assertEquals(setOf("k-1"), harness.state.deadDropped)
        assertEquals(emptySet<String>(), harness.state.deadSelected)
        harness.model.toggleAllDead()
        assertEquals(setOf("k-0", "k-2"), harness.state.deadSelected)
        assertEquals("no request", 1, harness.service.unavailableCalls)
    }

    /**
     * « Téléchargés » (`Library.svelte`'s `downloaded` leaf): the device's store
     * is read on EVERY open (it changes under the screen: a download lands, one
     * is removed) and a re-read keeps the list it showed; « Tout lire » plays it
     * under the SPA's `downloads` context; a store that cannot be read at first
     * says why and « Réessayer » reads it again. Disk only: nothing else is asked.
     */
    @Test
    fun theDownloadedLeafRereadsTheDeviceAndPlaysItAsDownloads() {
        val service = FakeLibrary()
        val harness = Harness(service = service, leaf = LibraryLeaf.Downloaded).loaded()
        assertEquals(1, service.downloadCalls)
        assertEquals(0, service.favoritesCalls)
        assertEquals(3, harness.state.downloadedRows?.len())

        harness.model.playAll()
        val play = harness.player.plays.single()
        assertEquals(LibraryModel.CONTEXT_DOWNLOADS, play.contextKind)
        assertEquals("downloads", play.contextKind)
        assertEquals(0, play.start)
        assertEquals(3, play.keys.size)

        // A fourth title landed: the next open shows it.
        service.onDevice = FakeRows(LibraryFixtures.rows(4))
        harness.model.selectLeaf(LibraryLeaf.Favorites)
        harness.model.selectLeaf(LibraryLeaf.Downloaded)
        assertEquals(2, service.downloadCalls)
        assertEquals(4, harness.state.downloadedRows?.len())

        // A re-read that fails keeps what was shown, never a failure block.
        service.failDownloads = IllegalStateException("disque occupé")
        harness.model.refreshDownloaded()
        assertNull(harness.state.failure)
        assertEquals(4, harness.state.downloadedRows?.len())
    }

    /**
     * « Téléchargés » and « Mes fichiers » carry `TrackBrowser`'s search and sort
     * (`Library.svelte` draws both through it, `downloadable={false}`): one filter
     * pass and one sort per change on the leaf's handle, the count line keeps the
     * list's length, and a re-read of the store (a download landed) keeps the
     * search the person typed. Each leaf has its own.
     */
    @Test
    fun theDownloadedAndLocalLeavesSearchAndSortLikeTheWebsTrackBrowser() {
        val service = FakeLibrary()
        service.onDevice = FakeRows(LibraryFixtures.rows(6))
        val harness = Harness(service = service, leaf = LibraryLeaf.Downloaded).loaded()
        val first = harness.state.downloadedRows as FakeRows
        assertEquals("a fresh list is left as the core built it", 0, first.filters)
        assertEquals(6, harness.state.totalOf(LibraryLeaf.Downloaded))

        harness.model.filterLeaf(LibraryLeaf.Downloaded, "sinnerman")
        assertEquals(3, harness.state.downloadedRows?.len())
        assertEquals("the count line is the list's, not the search's", 6, harness.state.totalOf(LibraryLeaf.Downloaded))
        assertEquals(1, first.filters)

        harness.model.sortLeaf(LibraryLeaf.Downloaded, FavoriteSort.Title)
        harness.model.reverseLeaf(LibraryLeaf.Downloaded)
        val tools = harness.state.toolsOf(LibraryLeaf.Downloaded)
        assertEquals(FavoriteSort.Title, tools.sort)
        assertEquals(true, tools.descending)
        assertEquals(listOf("k-5", "k-3", "k-1"), first.keys())

        // A title landed: the store is read again, the search survives it.
        val again = FakeRows(LibraryFixtures.rows(8))
        service.onDevice = again
        harness.model.refreshDownloaded()
        assertEquals(8, harness.state.totalOf(LibraryLeaf.Downloaded))
        assertEquals(listOf("k-7", "k-5", "k-3", "k-1"), again.keys())

        // « Mes fichiers » has its own tools: the downloads' search is not its.
        assertEquals("", harness.state.toolsOf(LibraryLeaf.Local).filter)
        harness.model.filterLeaf(LibraryLeaf.Favorites, "x")
        assertEquals("only the TrackBrowser leaves take these", null, harness.state.tools[LibraryLeaf.Favorites])
    }

    /**
     * The web's « Tout lire » and « Mélanger » pass the list itself
     * (`Library.svelte#playOffline`, `playFavorites`, `shuffleFavorites`), never
     * the toolbar's projection: a search and a reversed sort leave the queue the
     * whole list, in its own order. A tap on a row still plays what is shown.
     */
    @Test
    fun playAllIgnoresTheSearchAndTheSortLikeTheWeb() {
        val service = FakeLibrary()
        service.onDevice = FakeRows(LibraryFixtures.rows(6))
        val harness = Harness(service = service, leaf = LibraryLeaf.Downloaded).loaded()
        harness.model.filterLeaf(LibraryLeaf.Downloaded, "sinnerman")
        harness.model.reverseLeaf(LibraryLeaf.Downloaded)
        assertEquals(3, harness.state.downloadedRows?.len())

        harness.model.playAll(LibraryLeaf.Downloaded)
        val play = harness.player.plays.single()
        assertEquals(listOf("k-0", "k-1", "k-2", "k-3", "k-4", "k-5"), play.keys)
        assertEquals(0, play.start)
    }

    @Test
    fun shuffleIgnoresTheFavouritesSearchLikeTheWeb() {
        val player = FakePlayer()
        val harness = Harness(player = player).loaded()
        harness.model.filterFavorites("sinnerman")
        assertEquals(20, harness.state.favoriteRows?.len())

        harness.model.shuffleFavorites()
        assertEquals("every favourite, not the 20 the search shows", 40, player.shuffled.single().keys.size)
        harness.model.playFavorites()
        assertEquals(40, player.plays.single().keys.size)
    }

    /**
     * « Mélanger » on the downloads leaf: the whole list (not the search), shuffled
     * once, under the `downloads` context — the leaf's « Tout lire » in another
     * order, and no request (the rows are the device's).
     */
    @Test
    fun theDownloadsShuffleIsTheWholeListUnderItsContext() {
        val service = FakeLibrary()
        service.onDevice = FakeRows(LibraryFixtures.rows(6))
        val harness = Harness(service = service, leaf = LibraryLeaf.Downloaded).loaded()
        harness.model.filterLeaf(LibraryLeaf.Downloaded, "sinnerman")
        assertEquals(3, harness.state.downloadedRows?.len())

        harness.model.shuffleLeaf(LibraryLeaf.Downloaded)
        val shuffled = harness.player.shuffled.single()
        assertEquals(listOf("k-0", "k-1", "k-2", "k-3", "k-4", "k-5"), shuffled.keys.sorted())
        assertEquals("downloads", shuffled.contextKind)
        assertTrue("nothing played in order", harness.player.plays.isEmpty())
    }

    /** A leaf with no titles (the artists) shuffles nothing. */
    @Test
    fun aLeafWithoutTitlesShufflesNothing() {
        val harness = Harness(leaf = LibraryLeaf.Artists).loaded()
        harness.model.shuffleLeaf(LibraryLeaf.Artists)
        assertTrue(harness.player.shuffled.isEmpty())
    }

    @Test
    fun anUnreadableDeviceStoreNamesItsCauseAndRetries() {
        val service = FakeLibrary()
        service.failDownloads = IllegalStateException("Les téléchargements ne sont pas disponibles")
        val harness = Harness(service = service, leaf = LibraryLeaf.Downloaded).loaded()
        assertEquals("Les téléchargements ne sont pas disponibles", harness.state.failure?.cause)

        service.failDownloads = null
        harness.model.retry()
        assertNull(harness.state.failure)
        assertEquals(3, harness.state.downloadedRows?.len())
    }

    /** A refusal with nothing to draw is a CAUSE, and « Réessayer » works. */
    @Test
    fun aRefusedLeafNamesItsCauseAndRetries() {
        val service = FakeLibrary(cachedFavorites = null)
        service.failFavorites = IllegalStateException("Hors ligne")
        val harness = Harness(service = service).loaded()

        val failure = harness.state.failure
        assertTrue(failure != null)
        assertEquals("Hors ligne", failure!!.cause)
        assertNull(harness.state.favoriteRows)

        service.failFavorites = null
        harness.model.retry()
        assertEquals("one click, one more attempt", 2, service.favoritesCalls)
        assertTrue(harness.state.favoriteRows != null)
    }

    /** A stale copy stays on screen, flagged, when the refresh is refused. */
    @Test
    fun aRefusedRefreshKeepsTheCopyAndSaysSo() {
        val service = FakeLibrary()
        service.failFavorites = IllegalStateException("Hors ligne")
        val harness = Harness(service = service).loaded()

        assertTrue(harness.state.stale)
        assertEquals(40, harness.state.favoriteRows?.len())
        assertNull("a copy is not a failure", harness.state.failure)
    }

    // -- the tools -------------------------------------------------------------

    /** The search box and the sorts go through the handle, not a copy of the list. */
    @Test
    fun theSearchAndTheSortsGoThroughTheHandle() {
        val rows = FakeRows(LibraryFixtures.rows(12))
        val harness = Harness(service = FakeLibrary(cachedFavorites = rows, freshFavorites = rows)).loaded()

        val filtersBefore = rows.filters
        val sortsBefore = rows.sorts
        harness.model.filterFavorites("sinnerman")
        assertTrue("the filter ran through the handle", rows.filters > filtersBefore)
        assertEquals("the len follows the filter", 6, harness.state.favoriteRows?.len())

        harness.model.sortFavorites(FavoriteSort.Title)
        val afterSort = rows.sorts
        assertTrue("the sort ran through the handle", afterSort > sortsBefore)
        harness.model.reverseFavorites()
        assertTrue(harness.state.favoriteDescending)
        assertTrue("inverting the order is a sort of its own", rows.sorts > afterSort)
        assertEquals("Ordre d'origine", FavoriteSort.Position.label)
    }

    /** Le premier écran s'ouvre déjà dans l'ordre retenu sur l'appareil. */
    @Test
    fun theSavedOrderIsAppliedOnTheFirstList() {
        val rows = FakeRows(LibraryFixtures.rows(40))
        val prefs = FakePrefs(initialSort = FavoriteSort.Title, initialDescending = true)
        val harness = Harness(
            service = FakeLibrary(cachedFavorites = rows, freshFavorites = rows),
            prefs = prefs,
        ).loaded()

        assertEquals(FavoriteSort.Title, harness.state.favoriteSort)
        assertTrue(harness.state.favoriteDescending)
        val first = harness.state.favoriteRows!!.window(0, 1).single()
        assertEquals(
            "the first row is the last title, descending",
            LibraryFixtures.rows(40).maxOf { it.title.lowercase() },
            first.title.lowercase(),
        )
    }

    /** Un ordre choisi et une direction sont écrits sur l'appareil, ensemble. */
    @Test
    fun choosingAnOrderIsRemembered() {
        val prefs = FakePrefs()
        val harness = Harness(prefs = prefs).loaded()

        harness.model.sortFavorites(FavoriteSort.Album)
        harness.model.reverseFavorites()

        assertEquals(
            "the last write holds both dimensions",
            FavoriteSort.Album to true,
            prefs.saved.last(),
        )
        assertEquals(FavoriteSort.Album, prefs.favoriteSort)
        assertTrue(prefs.favoriteDescending)
    }

    /** « Mes fichiers », « Téléchargés » et les artistes reviennent dans leur ordre ; la recherche, jamais. */
    @Test
    fun everyListComesBackInItsOwnOrder() {
        val prefs = FakePrefs()
        val first = Harness(prefs = prefs).loaded()
        first.model.sortLeaf(LibraryLeaf.Local, FavoriteSort.Title)
        first.model.reverseLeaf(LibraryLeaf.Local)
        first.model.filterLeaf(LibraryLeaf.Local, "nuit")
        first.model.sortLeaf(LibraryLeaf.Downloaded, FavoriteSort.Duration)
        first.model.sortArtists(ArtistSort.Name)

        val again = Harness(prefs = prefs).state
        assertEquals(TrackTools(sort = FavoriteSort.Title, descending = true), again.toolsOf(LibraryLeaf.Local))
        assertEquals(TrackTools(sort = FavoriteSort.Duration), again.toolsOf(LibraryLeaf.Downloaded))
        assertEquals(ArtistSort.Name, again.artistSort)
    }

    /**
     * 8 000 favoris, un tri : ONE pass in the core (`filter` then `sort`), and
     * ZERO request — the service's only read is the list's own.
     */
    @Test
    fun eightThousandFavoritesSortWithoutARequest() {
        val eightThousand = FakeRows(LibraryFixtures.rows(8_000))
        val service = FakeLibrary(cachedFavorites = eightThousand, freshFavorites = eightThousand)
        val harness = Harness(service = service).loaded()
        val sortsBefore = eightThousand.sorts
        val filtersBefore = eightThousand.filters

        harness.model.sortFavorites(FavoriteSort.Duration)

        assertEquals("one sort for the tap", sortsBefore + 1, eightThousand.sorts)
        assertEquals("both dimensions go through the handle", filtersBefore + 1, eightThousand.filters)
        assertEquals("the sort asks nothing", 1, service.favoritesCalls)
        assertEquals(8_000, harness.state.favoriteRows?.len())
    }

    /** The artists' grid filters and sorts locally: no request for a keystroke. */
    @Test
    fun theArtistsGridSortsWithoutARequest() {
        val service = FakeLibrary()
        val harness = Harness(service = service).loaded()
        harness.model.selectLeaf(LibraryLeaf.Artists)

        harness.model.filterArtists("zaz")
        assertEquals(1, harness.state.shownArtists.size)
        harness.model.filterArtists("")
        harness.model.sortArtists(ArtistSort.Name)
        assertEquals(listOf("Ascenseur", "Zazie"), harness.state.shownArtists.map { it.name })
        harness.model.sortArtists(ArtistSort.Recent)
        assertEquals(listOf("Zazie", "Ascenseur"), harness.state.shownArtists.map { it.name })
        assertEquals("the server's own order is « Les plus écoutés »", 1, service.artistCalls)
    }

    /** « Rechercher un album » : by title OR artist, accents folded, zero requests. */
    @Test
    fun theAlbumsSearchMatchesTitleOrArtistLocally() {
        val service = FakeLibrary()
        val harness = Harness(service = service).loaded()
        harness.model.selectLeaf(LibraryLeaf.Albums)
        assertEquals(2, harness.state.shownAlbums.size)

        harness.model.filterAlbums("ZEN")
        assertEquals(listOf("Zen"), harness.state.shownAlbums.map { it.title })
        harness.model.filterAlbums("ascenseur")
        assertEquals("the artist matches too", listOf("Le matin"), harness.state.shownAlbums.map { it.title })
        harness.model.filterAlbums("nothing")
        assertTrue(harness.state.shownAlbums.isEmpty())
        assertEquals("the full list is still the count's", 2, harness.state.albumRows.size)
        harness.model.filterAlbums("  ")
        assertEquals(2, harness.state.shownAlbums.size)
        assertEquals("one read, whatever is typed", 1, service.albumCalls)
    }

    // -- what a tap does -------------------------------------------------------

    /** « Tout lire » hands the whole list to the player, from the first row. */
    @Test
    fun playAllHandsTheWholeListToThePlayer() {
        val player = FakePlayer()
        val harness = Harness(player = player).loaded()
        harness.model.playFavorites()

        assertEquals(1, player.plays.size)
        val play = player.plays.single()
        assertEquals("favorites", play.contextKind)
        assertEquals(0, play.start)
        assertEquals("the whole list, pages and all", 40, play.keys.size)
        assertTrue(player.shuffled.isEmpty())
    }

    @Test
    fun shuffleIsItsOwnCommand() {
        val player = FakePlayer()
        val harness = Harness(player = player).loaded()
        harness.model.shuffleFavorites()

        assertEquals(1, player.shuffled.size)
        assertEquals("favorites", player.shuffled.single().contextKind)
        assertEquals(40, player.shuffled.single().keys.size)
        assertTrue(player.plays.isEmpty())

        harness.model.startFlow()
        assertEquals("« Lancer en Flow » of the favourites", 1, player.flows)
    }

    /** A row's tap plays ITS list, from that row. */
    @Test
    fun aTapPlaysFromThatRow() {
        val player = FakePlayer()
        val harness = Harness(player = player).loaded()
        val third = LibraryFixtures.row("Sinnerman 2", 2)

        harness.model.playFrom(third, LibraryLeaf.Favorites)
        val play = player.plays.single()
        assertEquals(2, play.start)
        assertEquals(40, play.keys.size)
        assertEquals("favorites", play.contextId)
    }

    @Test
    fun aSwipeQueuesTheRowNext() {
        val player = FakePlayer()
        val harness = Harness(player = player).loaded()
        harness.model.queueNext(LibraryFixtures.row("Ouverture 0", 0))
        assertEquals(listOf("k-0"), player.queued)
        assertEquals("and nothing else is played", 0, player.plays.size + player.shuffled.size)
    }

    // -- the folder writes -----------------------------------------------------

    /** « Nouveau dossier »: the tree answers now, ONE request follows. */
    @Test
    fun aFolderIsCreatedAndTheTreeAnswersFirst() {
        val service = FakeLibrary()
        val harness = Harness(service = service).loaded()
        harness.model.selectLeaf(LibraryLeaf.Playlists)
        val before = harness.state.treeData!!.folders.size

        harness.model.openFolderSheet(null, "")
        harness.model.editFolderTitle("Route de nuit")
        harness.model.submitFolderSheet()

        assertNull("the sheet closes on success", harness.state.folderSheet)
        assertEquals(before + 1, harness.state.treeData!!.folders.size)
        assertEquals("Route de nuit", harness.state.treeData!!.folders.last().title)
    }

    /** A refused creation keeps the sheet open with the cause and « Réessayer ». */
    @Test
    fun aRefusedFolderKeepsTheSheetAndItsCause() {
        val service = FakeLibrary()
        service.failCreate = IllegalStateException("Hors ligne")
        val harness = Harness(service = service).loaded()
        harness.model.selectLeaf(LibraryLeaf.Playlists)
        val before = harness.state.treeData!!.folders.size

        harness.model.openFolderSheet(null, "")
        harness.model.editFolderTitle("Route de nuit")
        harness.model.submitFolderSheet()

        assertEquals("nothing was invented", before, harness.state.treeData!!.folders.size)
        val sheet = harness.state.folderSheet
        assertTrue(sheet != null)
        assertEquals("Hors ligne. Réessayer.", sheet!!.error)
        assertFalse(sheet.busy)
    }

    /** An empty name never reaches the server, and the sheet says why. */
    @Test
    fun aBlankFolderNameNeverAsksTheServer() {
        val harness = Harness().loaded()
        harness.model.selectLeaf(LibraryLeaf.Playlists)
        val before = harness.state.treeData!!.folders.size
        harness.model.openFolderSheet(null, "")
        harness.model.editFolderTitle("   ")
        harness.model.submitFolderSheet()

        assertEquals("Le nom du dossier ne peut pas être vide.", harness.state.folderSheet?.error)
        assertEquals(before, harness.state.treeData!!.folders.size)
    }

    /** A rename answers in the tree and the section's heading follows it. */
    @Test
    fun aRenameAnswersInTheTree() {
        val service = FakeLibrary()
        val harness = Harness(service = service).loaded()
        harness.model.selectLeaf(LibraryLeaf.Playlists)

        harness.model.openFolderSheet(LibraryFixtures.VOYAGE, "Voyage")
        harness.model.editFolderTitle("Voyages")
        harness.model.submitFolderSheet()

        assertEquals("Voyages", harness.state.treeData!!.folders.first().title)
        assertNull(harness.state.folderSheet)
    }

    /**
     * The acceptance's own sentence: a folder move refused (offline) puts the row
     * back and offers « Réessayer ».
     */
    @Test
    fun aRefusedMoveRollsBackWithRetry() {
        val service = FakeLibrary()
        service.failMove = IllegalStateException("Hors ligne")
        val harness = Harness(service = service).loaded()
        harness.model.selectLeaf(LibraryLeaf.Playlists)
        val before = harness.state.treeData!!

        harness.model.openMoveSheet(LibraryFixtures.MATIN)
        assertEquals("Matin", harness.state.moveTarget?.title)
        harness.model.movePlaylist(LibraryFixtures.VOYAGE)

        val after = harness.state.treeData!!
        assertEquals(
            "the row is back where it was",
            before.playlists.first { it.id == LibraryFixtures.MATIN }.folderId,
            after.playlists.first { it.id == LibraryFixtures.MATIN }.folderId,
        )
        assertTrue("${harness.toasts}", harness.toasts.any { it.contains("Impossible de déplacer la playlist") })
        assertTrue(harness.toasts.any { it.contains("Réessayer") })
        assertEquals("the sheet stays open for the retry", false, harness.state.moveTarget?.busy)
    }

    /** A successful move is optimistic, then the server's own tree replaces it. */
    @Test
    fun aMoveIsOptimisticThenAuthoritative() {
        val service = FakeLibrary()
        val harness = Harness(service = service).loaded()
        harness.model.selectLeaf(LibraryLeaf.Playlists)

        harness.model.openMoveSheet(LibraryFixtures.MATIN)
        harness.model.movePlaylist(LibraryFixtures.VOYAGE)

        val row = harness.state.treeData!!.playlists.first { it.id == LibraryFixtures.MATIN }
        assertEquals(LibraryFixtures.VOYAGE, row.folderId)
        assertNull(harness.state.moveTarget)
    }

    /** Moving a playlist to where it already is asks nothing. */
    @Test
    fun aMoveToTheSameFolderIsNoRequest() {
        val service = FakeLibrary()
        val harness = Harness(service = service).loaded()
        harness.model.selectLeaf(LibraryLeaf.Playlists)
        val treeCalls = service.treeCalls

        harness.model.openMoveSheet(LibraryFixtures.MATIN)
        harness.model.movePlaylist(null)
        assertNull(harness.state.moveTarget)
        assertEquals(treeCalls, service.treeCalls)
    }

    /** A deleted folder's toast states how many playlists it released. */
    @Test
    fun aDeletedFolderSaysWhatItReleased() {
        val service = FakeLibrary()
        val harness = Harness(service = service).loaded()
        harness.model.selectLeaf(LibraryLeaf.Playlists)

        harness.model.deleteFolder(LibraryFixtures.VOYAGE)
        assertTrue(
            "the toast states the release: ${harness.actionToasts}",
            harness.actionToasts.any { it.text.contains("1 playlist déplacée") },
        )
        assertFalse(harness.state.treeData!!.folders.any { it.id == LibraryFixtures.VOYAGE })
    }

    /**
     * [31] The deletion's toast offers « Annuler » for 8 s (`actions.js#deleteFolder`);
     * pressing it hands the core the folder's own id, its title and the order the
     * deletion answered (`restoreFolder(folder, restoredOrder)`): the folder is
     * back, open, holding its playlist — « Dossier restauré », and no re-read.
     */
    @Test
    fun aDeletedFolderOffersAnUndoThatRestoresIt() {
        val service = FakeLibrary()
        val harness = Harness(service = service).loaded()
        harness.model.selectLeaf(LibraryLeaf.Playlists)
        harness.model.toggleSection("folder:${LibraryFixtures.VOYAGE}")
        val reads = service.treeCalls

        harness.model.deleteFolder(LibraryFixtures.VOYAGE)
        val undo = harness.actionToasts.single()
        assertEquals("Dossier supprimé · 1 playlist déplacée dans « Sans dossier »", undo.text)
        assertEquals("Annuler", undo.label)
        assertEquals(LibraryModel.UNDO_LINGER_MS, undo.lingerMs)
        assertEquals(8_000L, undo.lingerMs)

        undo.run()
        assertEquals(
            listOf(Triple(LibraryFixtures.VOYAGE, "Voyage", listOf(LibraryFixtures.ROUTE))),
            service.restored,
        )
        val tree = harness.state.treeData!!
        assertTrue("the folder is back", tree.folders.any { it.id == LibraryFixtures.VOYAGE })
        assertEquals(LibraryFixtures.VOYAGE, tree.playlists.first { it.id == LibraryFixtures.ROUTE }.folderId)
        assertFalse(
            "it comes back open (`openFolderLocally`)",
            harness.state.closed.contains("folder:${LibraryFixtures.VOYAGE}"),
        )
        assertEquals(listOf("Dossier restauré"), harness.toasts)
        assertEquals("nothing is re-read", reads, service.treeCalls)
    }

    /** [31] An empty folder's toast says no more than « Dossier supprimé », and still undoes. */
    @Test
    fun anEmptyFolderStillOffersTheUndo() {
        val service = FakeLibrary()
        val harness = Harness(service = service).loaded()
        harness.model.selectLeaf(LibraryLeaf.Playlists)

        harness.model.deleteFolder(LibraryFixtures.EMPTY_FOLDER)
        val undo = harness.actionToasts.single()
        assertEquals("Dossier supprimé", undo.text)
        undo.run()
        assertEquals(listOf(Triple(LibraryFixtures.EMPTY_FOLDER, "Vide", emptyList<String>())), service.restored)
    }

    /**
     * [31] Offline, « Annuler » is refused with the SPA's own words
     * (`offlineFolders()`), and the folder stays gone. The core refused it before
     * any request (`nz-core` `an_offline_undo_sends_nothing`); this branch never
     * formats the error.
     */
    @Test
    fun anOfflineUndoSaysSo() {
        val service = FakeLibrary()
        val harness = Harness(service = service).loaded()
        harness.model.selectLeaf(LibraryLeaf.Playlists)
        harness.model.deleteFolder(LibraryFixtures.VOYAGE)

        service.failRestore = NzException.Offline()
        harness.actionToasts.single().run()
        assertEquals(listOf(LibraryModel.OFFLINE_FOLDERS), harness.toasts)
        assertFalse(harness.state.treeData!!.folders.any { it.id == LibraryFixtures.VOYAGE })
    }

    /**
     * [31] A refused undo says why; when the folder did come back and only its
     * order was refused, the tree the device keeps (0 requests) shows it.
     */
    @Test
    fun aRefusedUndoNamesItsCauseAndShowsTheKeptTree() {
        val service = FakeLibrary()
        val harness = Harness(service = service).loaded()
        harness.model.selectLeaf(LibraryLeaf.Playlists)
        harness.model.deleteFolder(LibraryFixtures.VOYAGE)
        val reads = service.treeCalls

        service.failRestore = RuntimeException("hors ligne")
        service.cachedTree = LibraryFixtures.tree()
        harness.actionToasts.single().run()
        assertTrue(
            "the cause is said: ${harness.toasts}",
            harness.toasts.single().startsWith("Impossible de restaurer le dossier : "),
        )
        assertTrue(
            "the device's tree, with the folder back",
            harness.state.treeData!!.folders.any { it.id == LibraryFixtures.VOYAGE },
        )
        assertEquals("no read either way", reads, service.treeCalls)
    }

    /** [30] An offline deletion says the SPA's words (`OFFLINE_FOLDERS`), the folder stays. */
    @Test
    fun anOfflineDeletionSaysTheWebsWords() {
        val service = FakeLibrary()
        service.failDelete = NzException.Offline()
        val harness = Harness(service = service).loaded()
        harness.model.selectLeaf(LibraryLeaf.Playlists)

        harness.model.deleteFolder(LibraryFixtures.VOYAGE)
        assertEquals(listOf(LibraryModel.OFFLINE_FOLDERS), harness.toasts)
        assertTrue(harness.state.treeData!!.folders.any { it.id == LibraryFixtures.VOYAGE })
        assertTrue(harness.actionToasts.isEmpty())
    }

    /** A refused deletion brings the folder back with its cause. */
    @Test
    fun aRefusedDeletionBringsTheFolderBack() {
        val service = FakeLibrary()
        service.failDelete = IllegalStateException("Hors ligne")
        val harness = Harness(service = service).loaded()
        harness.model.selectLeaf(LibraryLeaf.Playlists)

        harness.model.deleteFolder(LibraryFixtures.VOYAGE)
        assertTrue(harness.state.treeData!!.folders.any { it.id == LibraryFixtures.VOYAGE })
        assertTrue(harness.toasts.any { it.contains("Impossible de supprimer le dossier") })
    }

    /**
     * Three presses on « Monter » are three calls to the core, each with the
     * order as it then stands: the core debounces them into ONE `PUT`
     * (`library/order.rs`, proven by `wire_playlists.rs`'s
     * `a_folder_reorder_burst_is_one_put_like_the_web`), so the screen no longer
     * holds a write back itself.
     */
    @Test
    fun everyOrderGoesToTheCoreWithTheLatestOrder() {
        val service = FakeLibrary()
        val gate = CompletableDeferred<Unit>()
        service.gateOrder = gate
        val harness = Harness(service = service).loaded()
        harness.model.selectLeaf(LibraryLeaf.Playlists)
        harness.model.openOrganizer()

        harness.model.organizeMove(1, -1)
        harness.model.organizeMove(1, -1)
        harness.model.organizeMove(1, -1)
        assertEquals("each gesture reaches the core at once", 3, service.orders.size)
        assertTrue(harness.state.organizeStatus, harness.state.organizeStatus.contains("position 1 sur 2"))
        assertEquals(
            "the last call carries the order drawn",
            harness.state.treeData!!.folders.map { it.id },
            service.orders.last(),
        )
        service.gateOrder = null
        gate.complete(Unit)
    }

    /** MOBILEKT05-01: the answer to an earlier write must not replace the order asked since. */
    @Test
    fun theAnswerOfTheFirstWriteDoesNotOverwriteTheLatestGesture() {
        val service = FakeLibrary()
        val gate = CompletableDeferred<Unit>()
        service.gateOrder = gate
        val harness = Harness(service = service).loaded()
        harness.model.selectLeaf(LibraryLeaf.Playlists)
        harness.model.openOrganizer()
        val original = harness.state.treeData!!.folders.map { it.id }

        harness.model.organizeMove(1, -1)
        harness.model.organizeMove(1, -1) // back to the original order, while the first write flies
        service.gateOrder = null
        gate.complete(Unit)

        assertEquals(2, service.orders.size)
        assertEquals("the second write carries the latest gesture", original, service.orders.last())
        assertEquals(original, harness.state.treeData!!.folders.map { it.id })
    }

    /** « Terminer » and leaving the library send the armed orders now (`flushPlaylistFolderOrders`). */
    @Test
    fun closingTheOrganizerOrLeavingFlushesTheOrders() {
        val service = FakeLibrary()
        val harness = Harness(service = service).loaded()
        harness.model.selectLeaf(LibraryLeaf.Playlists)
        harness.model.openOrganizer()
        harness.model.organizeMove(1, -1)
        assertEquals(0, service.flushes)

        harness.model.closeOrganizer()
        assertEquals(1, service.flushes)
        harness.model.leave()
        assertEquals(2, service.flushes)
    }

    /** « Organiser » shows the folders, then a container's playlists. */
    @Test
    fun theOrganizerMovesBetweenItsContainers() {
        val harness = Harness().loaded()
        harness.model.selectLeaf(LibraryLeaf.Playlists)
        harness.model.openOrganizer()
        assertTrue(harness.state.organizing)
        assertEquals(2, harness.state.organizeRows.size)
        assertEquals("Voyage", harness.state.organizeRows.first().title)
        assertEquals("1 playlist", harness.state.organizeRows.first().detail)

        harness.model.pickContainer(LibraryModel.CONTAINER_ROOT)
        assertEquals("every unfiled playlist, shared ones included", 3, harness.state.organizeRows.size)
        assertEquals("Matin", harness.state.organizeRows.first().title)

        harness.model.closeOrganizer()
        assertFalse(harness.state.organizing)
    }

    /** A section's chevron folds it, and the query filters the cards. */
    @Test
    fun aSectionFoldsAndTheQueryFilters() {
        val harness = Harness().loaded()
        harness.model.selectLeaf(LibraryLeaf.Playlists)

        harness.model.toggleSection("folder:${LibraryFixtures.VOYAGE}")
        assertTrue(harness.state.sections.first().folded)
        harness.model.toggleSection("folder:${LibraryFixtures.VOYAGE}")
        assertFalse(harness.state.sections.first().folded)

        harness.model.filterPlaylists("import")
        assertEquals(1, harness.state.sections.size)
        assertEquals("Import Deezer", harness.state.sections.single().rows.single().title)
    }

    /** « Je n'aime pas » (`DislikedTracks.svelte#remove`): the row leaves at the tap, one write, no read. */
    @Test
    fun removingADislikeTakesTheRowOutAtOnceAndReadsNothing() {
        val service = FakeLibrary()
        service.gateDislike = CompletableDeferred()
        val harness = Harness(service = service).loaded()
        harness.model.selectLeaf(LibraryLeaf.Dislikes)
        val (first, second) = List(2) { LibraryFixtures.row("Trop fort", it, "Bruit") }

        harness.model.removeDislike(first)
        harness.model.removeDislike(first)
        harness.model.removeDislike(second)
        assertEquals("before the server answered", setOf(first.key, second.key), harness.state.dislikesGone)
        service.gateDislike?.complete(Unit)
        assertEquals("one write a title", listOf(first.key, second.key), service.removed)
        assertEquals(1, service.dislikeCalls)
        assertEquals(setOf(first.key, second.key), harness.state.dislikesGone)
    }

    @Test
    fun aRefusedRemovalSaysSoAndPutsTheRowBack() {
        val service = FakeLibrary()
        service.failRemoveDislike = IllegalStateException("Hors ligne")
        val harness = Harness(service = service).loaded()
        harness.model.selectLeaf(LibraryLeaf.Dislikes)

        harness.model.removeDislike(LibraryFixtures.row("Trop fort", 0, "Bruit"))
        assertTrue(harness.toasts.any { it == "Impossible de retirer ce titre : Hors ligne" })
        assertEquals(emptySet<String>(), harness.state.dislikesGone)
        assertEquals(1, service.dislikeCalls)
    }

    /** [A3] « Télécharger la liste » of the favourites: lots of 2 000, one press at a time. */
    @Test
    fun theFavouritesAreArchivedByLots() {
        val service = FakeLibrary()
        service.archiveRefs = List(4_500) { "t$it" }
        val harness = Harness(service = service).loaded()

        harness.model.archiveFavorites()

        assertEquals(listOf(2_000, 2_000, 500), service.archived.map { it.size })
        assertEquals(service.archiveRefs, service.archived.flatten())
        assertEquals("Téléchargement de 4\u202F500 titres lancé", harness.toasts.last())
        assertFalse(harness.state.archiving)
    }

    /** Rule 7: an older server hides the folder affordances, and a doubt hides
     * nothing. */
    @Test
    fun anOlderServerIsRememberedAndADoubtIsNot() {
        val older = FakeLibrary(supported = false)
        val first = Harness(service = older).loaded()
        assertEquals(false, first.state.foldersSupported)

        val doubt = FakeLibrary(supported = null)
        val second = Harness(service = doubt).loaded()
        assertNull(second.state.foldersSupported)
        assertEquals("the probe is one call, never one per leaf", 1, doubt.probeCalls)
    }

    /** The empty states the SPA states, in the same places. */
    @Test
    fun theEmptyStatesAreTheSpas() {
        val empty = FakeLibrary(
            cachedFavorites = FakeRows(emptyList()),
            freshFavorites = FakeRows(emptyList()),
        )
        val harness = Harness(service = empty).loaded()
        assertTrue(harness.state.favoriteRows != null)
        assertEquals(0, harness.state.favoriteRows!!.len())
        assertEquals("an empty loaded list states its zero", "0 titre", harness.state.counts)
        harness.model.filterFavorites("rien")
        assertEquals(0, harness.state.favoriteRows!!.len())
        assertEquals("rien", harness.state.favoriteFilter)
    }

    // -- la création d'une playlist --------------------------------------------

    /**
     * « Nouvelle playlist » : UNE création, l'arbre relu (le `userPlaylists(true)`
     * du SPA), et l'identifiant rendu à la coquille qui ouvre la liste.
     */
    @Test
    fun creatingAPlaylistOpensItAndReloads() {
        val service = FakeLibrary()
        val harness = Harness(service = service).loaded()
        harness.model.selectLeaf(LibraryLeaf.Playlists)
        assertEquals("the leaf's own read", 1, service.treeCalls)

        harness.model.newPlaylist("   ")
        assertEquals("a blank name asks nothing", emptyList<String>(), service.created)

        harness.model.newPlaylist("  Test  ")
        assertEquals(listOf("Test"), service.created)
        assertEquals("the tree is read again, not guessed", 2, service.treeCalls)
        assertEquals("41", harness.state.openPlaylist)
        assertTrue("the reloaded tree is on screen", harness.state.treeData != null)

        harness.model.consumeOpenPlaylist()
        assertNull("the shell followed it once", harness.state.openPlaylist)
    }

    /**
     * [10] « Nouvelle playlist ici » : UNE création dans le dossier, la carte
     * déjà dans l'arbre que le cœur rend, la page ouverte — et AUCUNE lecture
     * de l'arbre ici (la relecture différée est celle du cœur, comme
     * `invalidatePlaylists()` : `wire_playlists.rs` le prouve sur le fil).
     */
    @Test
    fun aPlaylistMadeInAFolderOpensWithoutARead() {
        val service = FakeLibrary()
        val harness = Harness(service = service).loaded()
        harness.model.selectLeaf(LibraryLeaf.Playlists)
        harness.model.toggleSection("folder:${LibraryFixtures.VOYAGE}")
        val reads = service.treeCalls

        harness.model.newPlaylistIn(LibraryFixtures.VOYAGE, "   ")
        assertTrue("a blank name asks nothing", service.createdIn.isEmpty())

        harness.model.newPlaylistIn(LibraryFixtures.VOYAGE, "  Dans le dossier  ")
        assertEquals(listOf("Dans le dossier" to LibraryFixtures.VOYAGE), service.createdIn)
        assertEquals("no read in between", reads, service.treeCalls)
        assertEquals("abababab-1111-4111-8111-000000000001", harness.state.openPlaylist)
        assertEquals(
            LibraryFixtures.VOYAGE,
            harness.state.treeData!!.playlists.first { it.title == "Dans le dossier" }.folderId,
        )
        assertFalse(
            "the folder opens on its new card",
            harness.state.closed.contains("folder:${LibraryFixtures.VOYAGE}"),
        )
        assertTrue(harness.toasts.isEmpty())
    }

    /** [10] Refusée, la création dans un dossier dit sa cause et n'ouvre rien. */
    @Test
    fun aRefusedCreationInAFolderNamesItsCause() {
        val service = FakeLibrary()
        service.failCreatePlaylist = RuntimeException("hors ligne")
        val harness = Harness(service = service).loaded()

        harness.model.newPlaylistIn(LibraryFixtures.VOYAGE, "Test")
        assertTrue(
            "the toast names the cause: ${harness.toasts}",
            harness.toasts.single().startsWith("Impossible de créer la playlist : "),
        )
        assertNull(harness.state.openPlaylist)
    }

    /** Une création refusée dit sa cause et n'ouvre rien. */
    @Test
    fun aRefusedCreationNamesItsCauseAndOpensNothing() {
        val service = FakeLibrary()
        service.failCreatePlaylist = IllegalStateException("Hors ligne")
        val harness = Harness(service = service).loaded()

        harness.model.newPlaylist("Test")

        assertTrue(
            "the toast names the cause: ${harness.toasts}",
            harness.toasts.any {
                it.startsWith("Impossible de créer la playlist : ") && it.contains("Hors ligne")
            },
        )
        assertNull(harness.state.openPlaylist)
    }

    /** A refused move takes back its own playlist, never what was done while it flew. */
    @Test
    fun aRefusedMoveKeepsWhatWasDoneMeanwhile() {
        val service = FakeLibrary()
        service.failMove = IllegalStateException("non")
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        service.gateMove = gate
        val harness = Harness(service = service).loaded()
        harness.model.selectLeaf(LibraryLeaf.Playlists)
        val folders = harness.state.treeData!!.folders.map { it.id }

        harness.model.openMoveSheet(LibraryFixtures.MATIN)
        harness.model.movePlaylist(LibraryFixtures.VOYAGE)
        harness.model.moveFolder(folders.first(), 1)
        val reordered = harness.state.treeData!!.folders.map { it.id }
        assertEquals(listOf(folders[1], folders[0]), reordered.take(2))
        gate.complete(Unit)

        val after = harness.state.treeData!!
        assertEquals("the folders keep their new order", reordered, after.folders.map { it.id })
        assertNull(after.playlists.first { it.id == LibraryFixtures.MATIN }.folderId)
    }

    /** The same for a refused deletion, and for a move the server accepted. */
    @Test
    fun aFolderAnswerKeepsWhatWasDoneMeanwhile() {
        for (move in listOf(true, false)) {
            val service = FakeLibrary()
            val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
            service.gateMove = gate
            if (!move) service.failDelete = IllegalStateException("non")
            val harness = Harness(service = service).loaded()
            harness.model.selectLeaf(LibraryLeaf.Playlists)
            val first = harness.state.treeData!!.folders.first().id
            if (move) {
                harness.model.openMoveSheet(LibraryFixtures.MATIN)
                harness.model.movePlaylist(LibraryFixtures.VOYAGE)
            } else {
                harness.model.deleteFolder(LibraryFixtures.VOYAGE)
            }
            harness.model.moveFolder(first, 1)
            val reordered = harness.state.treeData!!.folders.map { it.id }
            gate.complete(Unit)
            assertEquals("move=$move", reordered, harness.state.treeData!!.folders.map { it.id })
            assertNull(harness.state.busy)
        }
    }
}

/** A stand-in as the core hands it over (`nz-ffi`'s `ReplaceCandidate`). */
private fun candidate(title: String, album: String): uniffi.nz_ffi.ReplaceCandidate =
    uniffi.nz_ffi.ReplaceCandidate(
        key = "local:44444444-4444-4444-8444-444444444444",
        id = "44444444-4444-4444-8444-444444444444",
        title = title,
        artists = "Ascenseur",
        album = album,
        durationS = 181u,
        cover = null,
        source = "local",
        local = true,
    )
