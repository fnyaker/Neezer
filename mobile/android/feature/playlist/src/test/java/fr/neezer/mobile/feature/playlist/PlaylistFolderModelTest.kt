package fr.neezer.mobile.feature.playlist

import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.nz_ffi.FolderRow
import uniffi.nz_ffi.LibraryTree
import uniffi.nz_ffi.PlaylistRow

/**
 * « Déplacer vers un dossier… », « Retirer du dossier » and « Épingler pour la
 * voiture » on a playlist's page (`Playlist.svelte#playlistMenu`,
 * `MoveToFolderSheet.svelte#choose`/`createAndMove`, `lib/car.js#carPin`),
 * counted in requests on a virtual clock.
 */
class PlaylistFolderModelTest {

    private val scope = TestScope(StandardTestDispatcher())
    private val toasts = mutableListOf<String>()

    private fun model(service: FakeFolders, pins: FakePins? = FakePins()) =
        PlaylistFolderModel(service, pins, scope, toasts::add)

    @Test
    fun theCachedTreeOpensTheMenuWithoutARequest() {
        val service = FakeFolders(cache = tree(folderOf = mapOf("p1" to "f1")))
        val model = model(service)
        model.start("p1")
        scope.runCurrent()
        assertEquals(0, service.reads)
        assertEquals("p1", model.state.value.entry?.id)
        assertEquals("f1", model.state.value.current)
        assertEquals("Voyage", model.state.value.currentName)
    }

    @Test
    fun anEmptyCacheIsReadOnceAndAFailureLeavesNoFolderEntry() {
        val service = FakeFolders(cache = null, fail = true)
        val model = model(service)
        model.start("p1")
        model.refresh()
        scope.runCurrent()
        assertEquals(1, service.reads)
        assertNull(model.state.value.entry)
    }

    @Test
    fun aListOutsideTheLibraryHasNoEntry() {
        val model = model(FakeFolders(cache = tree()))
        model.start("someone-elses")
        assertNull(model.state.value.entry)
    }

    @Test
    fun theCurrentFolderOnlyClosesAndAnotherIsOneMoveThatCloses() {
        val service = FakeFolders(cache = tree(folderOf = mapOf("p1" to "f1")))
        val model = model(service)
        model.start("p1")
        model.openMove()
        scope.runCurrent()
        model.choose("f1")
        scope.runCurrent()
        assertEquals(emptyList<Pair<String, String?>>(), service.moves)
        assertFalse(model.state.value.moving)

        model.openMove()
        scope.runCurrent()
        model.choose("f2")
        assertTrue(model.state.value.busy)
        model.choose(null) // a second tap while the first is in flight
        scope.runCurrent()
        assertEquals(listOf("p1" to "f2"), service.moves)
        assertFalse(model.state.value.moving)
        assertEquals("f2", model.state.value.current)
    }

    @Test
    fun removeFromFolderIsOneMoveToTheRoot() {
        val service = FakeFolders(cache = tree(folderOf = mapOf("p1" to "f1")))
        val model = model(service)
        model.start("p1")
        model.removeFromFolder()
        scope.runCurrent()
        assertEquals(listOf("p1" to null), service.moves)
        assertNull(model.state.value.current)
        // Already at the root: nothing to remove, no request.
        model.removeFromFolder()
        scope.runCurrent()
        assertEquals(1, service.moves.size)
    }

    @Test
    fun aRefusedMoveKeepsTheSheetOpenAndSaysWhy() {
        val service = FakeFolders(cache = tree(), failMove = true)
        val model = model(service)
        model.start("p1")
        model.openMove()
        scope.runCurrent()
        model.choose("f1")
        scope.runCurrent()
        assertTrue(model.state.value.moving)
        assertFalse(model.state.value.busy)
        assertTrue(toasts.single().startsWith("Impossible de déplacer la playlist"))
    }

    @Test
    fun aNewFolderIsCreatedThenTheListMovesIntoIt() {
        val service = FakeFolders(cache = tree())
        val model = model(service)
        model.start("p1")
        model.openMove()
        scope.runCurrent()
        model.startNaming()
        model.createAndMove()
        assertEquals("Le nom du dossier ne peut pas être vide.", model.state.value.nameError)
        assertEquals(0, service.created.size)

        model.onName("  Été  ")
        model.createAndMove()
        scope.runCurrent()
        assertEquals(listOf("Été"), service.created)
        assertEquals(listOf("p1" to "f3"), service.moves)
        assertFalse(model.state.value.moving)
        assertEquals("Été", model.state.value.currentName)
    }

    @Test
    fun theFilterAppearsPastEightDestinationsAndNarrowsByName() {
        val many = (1..8).map { FolderRow("f$it", if (it == 3) "Route du soir" else "Dossier $it", it.toLong(), 0u) }
        val model = model(FakeFolders(cache = LibraryTree(many, listOf(row("p1")), emptyList())))
        model.start("p1")
        assertTrue(model.state.value.manyTargets)
        model.filter("ROUTE")
        assertEquals(listOf("f3"), model.state.value.shownFolders.map { it.id })
    }

    @Test
    fun theCarPinTogglesAndTheCeilingIsSaid() {
        val pins = FakePins()
        val model = model(FakeFolders(cache = tree()), pins)
        model.start("p1")
        model.toggleCar("Route", 42)
        assertEquals(listOf(Triple("p1", "Route", 42)), pins.pinned)
        assertTrue(model.state.value.pinned)
        model.toggleCar("Route", 42)
        assertFalse(model.state.value.pinned)
        assertTrue(pins.pinned.isEmpty())

        pins.full = true
        model.toggleCar("Route", 42)
        assertFalse(model.state.value.pinned)
        assertEquals(
            listOf(
                "« Route » épinglée pour la voiture",
                "« Route » retirée de la voiture",
                "Impossible d'épingler : 24 playlists au maximum",
            ),
            toasts,
        )
    }

    @Test
    fun anAlreadyPinnedListOpensAsPinned() {
        val pins = FakePins().apply { pinned += Triple("p1", "Route", 3) }
        val model = model(FakeFolders(cache = tree()), pins)
        model.start("p1")
        assertTrue(model.state.value.pinned)
    }

    // -- fakes -----------------------------------------------------------------

    private class FakeFolders(
        var cache: LibraryTree?,
        val fail: Boolean = false,
        val failMove: Boolean = false,
    ) : PlaylistFolderService {
        var reads = 0
        val moves = mutableListOf<Pair<String, String?>>()
        val created = mutableListOf<String>()
        private var current: LibraryTree? = cache

        override fun cached(): LibraryTree? = cache

        override suspend fun tree(): LibraryTree {
            reads++
            if (fail) throw IllegalStateException("hors ligne")
            return current ?: tree()
        }

        override suspend fun move(playlistId: String, folder: String?): LibraryTree {
            if (failMove) throw IllegalStateException("Le serveur a refusé")
            moves += playlistId to folder
            val base = current ?: cache!!
            val next = base.copy(
                playlists = base.playlists.map { if (it.id == playlistId) it.copy(folderId = folder) else it },
            )
            current = next
            return next
        }

        override suspend fun createFolder(title: String): LibraryTree {
            created += title
            val base = current ?: cache!!
            val next = base.copy(folders = base.folders + FolderRow("f${base.folders.size + 1}", title, 9, 0u))
            current = next
            return next
        }
    }

    private class FakePins : PlaylistCarPins {
        val pinned = mutableListOf<Triple<String, String, Int>>()
        var full = false

        override fun isPinned(id: String): Boolean = pinned.any { it.first == id }

        override fun pin(id: String, title: String, tracks: Int): Boolean {
            if (full) return false
            pinned += Triple(id, title, tracks)
            return true
        }

        override fun unpin(id: String) {
            pinned.removeAll { it.first == id }
        }
    }

    companion object {
        fun row(id: String, folder: String? = null): PlaylistRow = PlaylistRow(
            id = id,
            deezerId = null,
            title = "Liste $id",
            cover = null,
            tracks = 12u,
            shared = false,
            role = "owner",
            owner = "Nadia",
            editable = true,
            canManage = true,
            folderId = folder,
            position = null,
        )

        fun tree(folderOf: Map<String, String> = emptyMap()): LibraryTree = LibraryTree(
            folders = listOf(FolderRow("f1", "Voyage", 0, 1u), FolderRow("f2", "Sport", 1, 0u)),
            playlists = listOf("p1", "p2").map { row(it, folderOf[it]) },
            sections = emptyList(),
        )
    }
}
