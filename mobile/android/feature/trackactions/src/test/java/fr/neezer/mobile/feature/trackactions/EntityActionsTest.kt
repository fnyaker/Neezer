package fr.neezer.mobile.feature.trackactions

import fr.neezer.mobile.bridge.NzHearts
import fr.neezer.mobile.bridge.NzNavigator
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.nz_ffi.AppLink
import uniffi.nz_ffi.HeartOutcome
import uniffi.nz_ffi.HeartState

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
        val queue = listOf(EntityEntry.Play, EntityEntry.PlayNext, EntityEntry.AddToQueue, EntityEntry.Open)
        assertEquals(queue + listOf(EntityEntry.Download, EntityEntry.Favorite), entityEntries(album))
        // A row the library holds has no catalogue id: no star to give it.
        assertEquals(queue + EntityEntry.Download, entityEntries(localAlbum))
        assertEquals(queue + listOf(EntityEntry.Download, EntityEntry.Favorite), entityEntries(playlist))
        // An artist has no set of titles to queue or keep.
        val open = listOf(EntityEntry.Play, EntityEntry.Open, EntityEntry.Follow)
        assertEquals(open + EntityEntry.Dislike, entityEntries(artist))
        assertEquals(open + EntityEntry.Undislike, entityEntries(artist, disliked = true))
        assertEquals(queue + EntityEntry.Favorite, entityEntries(album, canDownload = false))
    }

    /** « Lancer en Flow »: a playlist the library holds, and one press is one command. */
    @Test
    fun aHeldPlaylistStartsItsFlow() {
        val held = playlist.copy(id = "8c3d5a0e-0000-4000-8000-000000000002")
        assertEquals(
            listOf(EntityEntry.Play, EntityEntry.PlayNext, EntityEntry.AddToQueue, EntityEntry.Flow, EntityEntry.Open),
            entityEntries(held).take(5),
        )
        assertTrue(EntityEntry.Flow !in entityEntries(playlist))
        assertTrue(EntityEntry.Flow !in entityEntries(localAlbum))
        val port = FakePort()
        newRunner(port, mutableListOf()).run(EntityEntry.Flow, held, FakeNav())
        assertEquals(listOf("play flow-from:${held.id}"), port.calls)
    }

    /**
     * The album's own page (a long press on its sleeve): its buttons already
     * play, download and like it and « Ouvrir » would go nowhere, so only the
     * two queue verbs remain (`Album.svelte#bandMenu`).
     */
    @Test
    fun onItsOwnPageTheMenuKeepsWhatThePageHasNoButtonFor() {
        val here = listOf(EntityEntry.PlayNext, EntityEntry.AddToQueue)
        assertEquals(here, entityEntries(album.copy(onPage = true)))
        assertEquals(here, entityEntries(localAlbum.copy(onPage = true)))
        assertEquals(here, entityEntries(playlist.copy(onPage = true)))
        assertEquals(listOf(EntityEntry.Dislike), entityEntries(artist.copy(onPage = true)))
        assertEquals(listOf(EntityEntry.Undislike), entityEntries(artist.copy(onPage = true), disliked = true))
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
            listOf("« Discovery » ajouté aux téléchargements", "Ajouté à tes favoris", "Artiste suivi"),
            toasts,
        )
    }

    /** `entityHeart`: an artist followed from a search card offered « Suivre » again. */
    @Test
    fun aHeartJustGivenOffersItsWayBackOnTheSameCard() {
        NzHearts.forget()
        assertTrue(EntityEntry.Follow in entityEntries(artist.asKept()))
        NzHearts.settled("artist", artist.id, HeartOutcome(HeartState.DONE, true, null))
        assertTrue(EntityEntry.Unfollow in entityEntries(artist.asKept()))
        NzHearts.settled("artist", artist.id, HeartOutcome(HeartState.REFUSED, false, "hors ligne"))
        assertTrue("a refusal changes nothing", EntityEntry.Unfollow in entityEntries(artist.asKept()))
        // « Je n'aime pas cet artiste » ends the follow.
        NzHearts.artistDrawn(listOf(artist.id), on = false)
        assertTrue(EntityEntry.Follow in entityEntries(artist.asKept()))
        NzHearts.forget()
    }

    /** A card of the person's library lets go of what it holds: it offered to add it again. */
    @Test
    fun aKeptCardOffersTheHeartsWayBack() {
        val library = album.copy(deezerId = null, kept = true)
        assertEquals(EntityEntry.Unfavorite, entityEntries(library).last())
        assertEquals(false, EntityEntry.Favorite in entityEntries(album.copy(kept = true)))
        assertEquals(
            listOf(EntityEntry.Play, EntityEntry.Open, EntityEntry.Unfollow, EntityEntry.Dislike),
            entityEntries(artist.copy(kept = true)),
        )

        val port = FakePort()
        val toasts = mutableListOf<String>()
        val runner = newRunner(port, toasts)
        runner.run(EntityEntry.Unfavorite, library, FakeNav())
        runner.run(EntityEntry.Unfollow, artist, FakeNav())
        assertEquals(listOf("unfavorite album:501", "unfavorite artist:27"), port.calls)
        assertEquals(listOf("Retiré de tes favoris", "Retiré de tes favoris"), toasts)
    }

    /// « Lire ensuite » / « Ajouter à la file » of a whole card: ONE queue call
    /// each, the toast names the set, an empty set says so instead of « ajouté ».
    @Test
    fun aCardQueuesItsWholeSetOnceAndSaysSo() {
        val port = FakePort()
        val toasts = mutableListOf<String>()
        val runner = newRunner(port, toasts)
        runner.run(EntityEntry.PlayNext, album, FakeNav())
        runner.run(EntityEntry.AddToQueue, playlist, FakeNav())
        assertEquals(listOf("next album:501", "last playlist:7001"), port.calls)
        assertEquals(listOf("Lira ensuite « Discovery »", "« French Touch » ajouté à la file"), toasts)

        val empty = mutableListOf<String>()
        newRunner(FakePort(queued = 0), empty).run(EntityEntry.AddToQueue, album, FakeNav())
        assertEquals(listOf("Rien à lire ici"), empty)

        val refused = mutableListOf<String>()
        newRunner(FakePort(fail = true), refused).run(EntityEntry.PlayNext, album, FakeNav())
        assertEquals(listOf("Impossible d'ajouter à la file : hors ligne"), refused)
    }

    /// A `ListHandle` window stops at 128 rows: a 300-title box set must be read
    /// in three pages, or « Ajouter à la file » queued its first 128 only.
    @Test
    fun aLongSetIsReadInPagesOfTheHandlesWindow() {
        val asked = mutableListOf<Pair<Int, Int>>()
        val rows = readAllRows(300) { start, count ->
            asked += start to count
            (start until start + minOf(count, 128)).toList()
        }
        assertEquals((0 until 300).toList(), rows)
        assertEquals(listOf(0 to 128, 128 to 128, 256 to 44), asked)
        // A list that shrank under the read stops at its short page.
        assertEquals(listOf(0, 1, 2), readAllRows(300) { start, _ -> if (start == 0) listOf(0, 1, 2) else error("asked again") })
        assertEquals(emptyList<Int>(), readAllRows<Int>(0) { _, _ -> error("nothing to read") })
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
        assertEquals(setOf("Ajouté à tes favoris", "« Discovery » ajouté aux téléchargements", "Artiste suivi"), toasts.toSet())
    }

    /// `buildPodcastMenu`: a catalogue show offers « S'abonner et ouvrir » and
    /// « S'abonner »; a show the library holds plays or opens. Old: a long press on a
    /// show card did nothing, so there was no way to subscribe without leaving.
    @Test
    fun aShowCardOffersTheWebsTwoSubscriptions() {
        assertEquals(listOf(EntityEntry.SubscribeAndOpen, EntityEntry.Subscribe), entityEntries(show))
        assertEquals(listOf(EntityEntry.Play, EntityEntry.Open), entityEntries(heldShow))
    }

    /// « Lire » of a held show is ONE call of its own (the player's `PlayEntity`
    /// knows no show); an empty show and a dead link each say so.
    @Test
    fun aHeldShowPlaysFromItsCard() {
        val port = FakePort()
        val toasts = mutableListOf<String>()
        newRunner(port, toasts).run(EntityEntry.Play, heldShow, FakeNav())
        assertEquals(listOf("show ${heldShow.id}"), port.calls)
        assertEquals(emptyList<String>(), toasts)

        newRunner(FakePort(queued = 0), toasts).run(EntityEntry.Play, heldShow, FakeNav())
        newRunner(FakePort(fail = true), toasts).run(EntityEntry.Play, heldShow, FakeNav())
        assertEquals(listOf("Rien à lire ici", "Lecture impossible : hors ligne"), toasts)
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

    /**
     * « Lire » on a show reads its episodes first: the tap is taken before the
     * read, and a failure after something else was chosen is nobody's.
     */
    @Test
    fun aShowTakesTheTapBeforeItsReadAndItsLateFailureIsSilent() {
        val gate = CompletableDeferred<Unit>()
        val port = FakePort(fail = true, gate = gate)
        val toasts = mutableListOf<String>()
        val runner = newRunner(port, toasts)
        runner.run(EntityEntry.Play, show, FakeNav())
        assertEquals("the ticket is the tap's", 1, port.taps)
        port.overtaken = true
        gate.complete(Unit)
        assertTrue("$toasts", toasts.isEmpty())
    }

    @Test
    fun aDislikeAndItsWayBackGoToTheArtistsOneWriter() {
        val sent = mutableListOf<String>()
        val runner = EntityMenuRunner(
            port = FakePort(),
            writes = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            io = Dispatchers.Unconfined,
            dislike = { id, name, on -> sent += "$id $name $on" },
            toast = {},
        )
        runner.run(EntityEntry.Dislike, artist, FakeNav())
        runner.run(EntityEntry.Undislike, artist, FakeNav())
        assertEquals(listOf("27 Daft Punk true", "27 Daft Punk false"), sent)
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
        /** What [queue] answers: the titles queued. */
        private val queued: Int = 12,
        /** A call that waits for the test, so the menu's host can die meanwhile. */
        private val gate: CompletableDeferred<Unit>? = null,
    ) : EntityActionsPort {
        val calls = mutableListOf<String>()

        override fun play(kind: String, id: String) {
            calls += "play $kind:$id"
        }

        /** The core's ticket, taken by another tap meanwhile. */
        var overtaken = false
        var taps = 0

        override fun atTap(): EntityActionsPort {
            taps++
            return this
        }

        override fun stillChosen(): Boolean = !overtaken

        override suspend fun playShow(id: String): Boolean {
            gate?.await()
            if (fail) error("hors ligne")
            calls += "show $id"
            return queued > 0
        }

        override suspend fun download(target: EntityTarget) {
            gate?.await()
            if (fail) error("hors ligne")
            calls += "download ${target.kind}:${target.id}"
        }

        override suspend fun favorite(target: EntityTarget, on: Boolean): uniffi.nz_ffi.HeartOutcome {
            gate?.await()
            if (fail) error("hors ligne")
            calls += "${if (on) "favorite" else "unfavorite"} ${target.kind}:${target.id}"
            return uniffi.nz_ffi.HeartOutcome(uniffi.nz_ffi.HeartState.DONE, on, null)
        }

        override suspend fun queue(target: EntityTarget, next: Boolean): Int {
            gate?.await()
            if (fail) error("hors ligne")
            calls += "${if (next) "next" else "last"} ${target.kind}:${target.id}"
            return queued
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
