package fr.neezer.mobile.feature.trackactions

import fr.neezer.mobile.bridge.NzNavigator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
    /** A show from the catalogue (search): its id IS its Deezer id. */
    private val show = EntityTarget(kind = "show", id = "1234", title = "Les Pieds sur terre", deezerId = "1234")
    /** The same show once the library holds it: its row id. */
    private val heldShow = show.copy(id = "8c3d5a0e-0000-4000-8000-000000000001")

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
        val runner = newRunner(port, toasts)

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
        val runner = newRunner(port, toasts)
        runner.run(EntityEntry.Download, album, FakeNav())
        runner.run(EntityEntry.Favorite, album, FakeNav())
        assertEquals(2, toasts.size)
        assertEquals(true, toasts[0].startsWith("Téléchargement impossible : "))
        assertEquals(true, toasts[1].startsWith("Échec de la mise à jour : "))
    }

    /// The card menu closes BEFORE its entry runs (`EntityActionsHost`'s
    /// `onRun`), and the host leaves composition the next frame with its
    /// `rememberCoroutineScope()`. The write must not be on that scope: the
    /// runner's calls run on the process's writes scope and land after the
    /// sheet's scope died (audit 2026-12-03, finding 1).
    @Test
    fun aCardWriteOutlivesTheClosedMenu() {
        val gate = CompletableDeferred<Unit>()
        val port = FakePort(gate = gate)
        val toasts = mutableListOf<String>()
        // What the host used to hand the runner: its own composition scope.
        val sheet = CoroutineScope(Job() + Dispatchers.Unconfined)
        val runner = newRunner(port, toasts)

        EntityActions.open(album, FakeNav())
        EntityActions.close()
        runner.run(EntityEntry.Favorite, album, FakeNav())
        runner.run(EntityEntry.Download, album, FakeNav())
        runner.run(EntityEntry.Follow, artist, FakeNav())
        sheet.cancel()
        gate.complete(Unit)

        // Old (runner on `sheet`): 0 calls, 0 toasts — each write cancelled
        // mid-flight after the core had flipped its copy. New: 3 and 3.
        // (Sets: the three waiters resume in the deferred's own order.)
        assertEquals(3, port.calls.size)
        assertEquals(setOf("favorite album:501", "download album:501", "favorite artist:27"), port.calls.toSet())
        assertEquals(3, toasts.size)
        assertEquals(setOf("Ajouté à vos favoris", "« Discovery » ajouté aux téléchargements", "Artiste suivi"), toasts.toSet())
    }

    /// `buildPodcastMenu`: a catalogue show offers « S'abonner et ouvrir » and
    /// « S'abonner »; a show the library holds only opens. Old: a long press on a
    /// show card did nothing, so there was no way to subscribe without leaving.
    @Test
    fun aShowCardOffersTheWebsTwoSubscriptions() {
        assertEquals(listOf(EntityEntry.SubscribeAndOpen, EntityEntry.Subscribe), entityEntries(show))
        assertEquals(listOf(EntityEntry.Open), entityEntries(heldShow))
    }

    /// `subscribeToPodcast`: each entry is ONE subscription; « S'abonner » stays
    /// on the results, « S'abonner et ouvrir » opens the row the server answered.
    @Test
    fun subscribingIsOneCallAndOnlyOneOfThemOpens() {
        val port = FakePort()
        val toasts = mutableListOf<String>()
        val nav = FakeNav()
        val runner = newRunner(port, toasts)
        runner.run(EntityEntry.Subscribe, show, nav)
        assertEquals(listOf("subscribe show:1234"), port.calls)
        assertEquals(emptyList<AppLink>(), nav.links)
        runner.run(EntityEntry.SubscribeAndOpen, show, nav)
        assertEquals(listOf("subscribe show:1234", "subscribe show:1234"), port.calls)
        assertEquals(listOf<AppLink>(AppLink.Podcast("row-1234")), nav.links)
        assertEquals(listOf("Podcast ajouté", "Podcast ajouté"), toasts)

        val refused = mutableListOf<String>()
        newRunner(FakePort(fail = true), refused).run(EntityEntry.SubscribeAndOpen, show, nav)
        assertEquals(listOf("Le podcast n'a pas pu être ajouté : hors ligne."), refused)
        assertEquals("a refusal opens nothing", 1, nav.links.size)
    }

    @Test
    fun eachKindOpensItsOwnPage() {
        assertEquals(AppLink.Album("501"), entityLink(album))
        assertEquals(AppLink.Artist("27"), entityLink(artist))
        assertEquals(AppLink.Playlist("7001"), entityLink(playlist))
        assertEquals(AppLink.Podcast("1234"), entityLink(show))
        assertNull(entityLink(album.copy(kind = "episode")))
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

    /** The runner as a test builds it: an Unconfined stand-in for `NzWrites.scope`. */
    private fun newRunner(port: EntityActionsPort, toasts: MutableList<String>) = EntityMenuRunner(
        port = port,
        writes = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
        io = Dispatchers.Unconfined,
        toast = { toasts += it },
    )

    private class FakePort(
        private val fail: Boolean = false,
        /** A call that waits for the test, so the menu's host can die meanwhile. */
        private val gate: CompletableDeferred<Unit>? = null,
    ) : EntityActionsPort {
        val calls = mutableListOf<String>()

        override fun play(kind: String, id: String) {
            calls += "play $kind:$id"
        }

        override suspend fun download(target: EntityTarget) {
            gate?.await()
            if (fail) error("hors ligne")
            calls += "download ${target.kind}:${target.id}"
        }

        override suspend fun favorite(target: EntityTarget) {
            gate?.await()
            if (fail) error("hors ligne")
            calls += "favorite ${target.kind}:${target.id}"
        }

        override suspend fun subscribe(target: EntityTarget): String {
            gate?.await()
            if (fail) error("hors ligne")
            calls += "subscribe ${target.kind}:${target.deezerId}"
            return "row-${target.deezerId}"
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
