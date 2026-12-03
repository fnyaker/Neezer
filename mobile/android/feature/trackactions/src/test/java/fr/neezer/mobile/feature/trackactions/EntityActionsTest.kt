package fr.neezer.mobile.feature.trackactions

import fr.neezer.mobile.bridge.NzNavigator
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import uniffi.nz_ffi.AppLink

/**
 * A card's long-press menu (`trackmenu.js#buildEntityMenu`) and what each entry
 * does: ONE call per tap, its answer a toast in the web's words (`actions.js`).
 */
class EntityActionsTest {

    private val album = EntityTarget(kind = "album", id = "501", title = "Discovery", deezerId = "302127")
    private val localAlbum = album.copy(deezerId = null)
    private val playlist = EntityTarget(kind = "playlist", id = "7001", title = "French Touch", deezerId = "908622995")
    private val artist = EntityTarget(kind = "artist", id = "27", title = "Daft Punk")

    @Test
    fun theEntriesAreTheWebsInItsOrder() {
        assertEquals(
            listOf(EntityEntry.Play, EntityEntry.Open, EntityEntry.Download, EntityEntry.Favorite),
            entityEntries(album),
        )
        // A row the library holds has no catalogue id: no star to give it.
        assertEquals(listOf(EntityEntry.Play, EntityEntry.Open, EntityEntry.Download), entityEntries(localAlbum))
        assertEquals(
            listOf(EntityEntry.Play, EntityEntry.Open, EntityEntry.Download, EntityEntry.Favorite),
            entityEntries(playlist),
        )
        // An artist has no titles to keep as a set: play, open, follow.
        assertEquals(listOf(EntityEntry.Play, EntityEntry.Open, EntityEntry.Follow), entityEntries(artist))
        assertEquals(listOf(EntityEntry.Play, EntityEntry.Open, EntityEntry.Favorite), entityEntries(album, canDownload = false))
    }

    @Test
    fun eachEntryIsOneCallAndSaysWhatItDid() {
        val port = FakePort()
        val toasts = mutableListOf<String>()
        val nav = FakeNav()
        val runner = EntityMenuRunner(port, CoroutineScope(Dispatchers.Unconfined), toasts::add)

        runner.run(EntityEntry.Play, album, nav)
        runner.run(EntityEntry.Open, album, nav)
        runner.run(EntityEntry.Download, album, nav)
        runner.run(EntityEntry.Favorite, album, nav)
        runner.run(EntityEntry.Follow, artist, nav)

        assertEquals(listOf("play album:501", "download album:501", "favorite album:501", "favorite artist:27"), port.calls)
        assertEquals(listOf<AppLink>(AppLink.Album("501")), nav.links)
        assertEquals(
            listOf("« Discovery » ajouté aux téléchargements", "Ajouté à vos favoris", "Artiste suivi"),
            toasts,
        )
    }

    @Test
    fun aRefusalSaysWhy() {
        val port = FakePort(fail = true)
        val toasts = mutableListOf<String>()
        val runner = EntityMenuRunner(port, CoroutineScope(Dispatchers.Unconfined), toasts::add)
        runner.run(EntityEntry.Download, album, FakeNav())
        runner.run(EntityEntry.Favorite, album, FakeNav())
        assertEquals(2, toasts.size)
        assertEquals(true, toasts[0].startsWith("Téléchargement impossible : "))
        assertEquals(true, toasts[1].startsWith("Échec de la mise à jour : "))
    }

    @Test
    fun eachKindOpensItsOwnPage() {
        assertEquals(AppLink.Album("501"), entityLink(album))
        assertEquals(AppLink.Artist("27"), entityLink(artist))
        assertEquals(AppLink.Playlist("7001"), entityLink(playlist))
        assertNull(entityLink(album.copy(kind = "show")))
    }

    @Test
    fun aCardWithoutAnIdOpensNoMenu() {
        EntityActions.close()
        EntityActions.open(album.copy(id = ""), FakeNav())
        assertNull(EntityActions.currentRequest())
        EntityActions.open(album, FakeNav())
        assertEquals(album, EntityActions.currentRequest()?.target)
        EntityActions.close()
        assertNull(EntityActions.currentRequest())
    }

    private class FakePort(private val fail: Boolean = false) : EntityActionsPort {
        val calls = mutableListOf<String>()

        override fun play(kind: String, id: String) {
            calls += "play $kind:$id"
        }

        override suspend fun download(target: EntityTarget) {
            if (fail) error("hors ligne")
            calls += "download ${target.kind}:${target.id}"
        }

        override suspend fun favorite(target: EntityTarget) {
            if (fail) error("hors ligne")
            calls += "favorite ${target.kind}:${target.id}"
        }
    }

    private class FakeNav : NzNavigator {
        val links = mutableListOf<AppLink>()

        override fun go(link: AppLink) {
            links += link
        }

        override fun back() {}

        override fun openPlayer() {}

        override fun openQueue() {}
    }
}
