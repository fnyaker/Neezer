package fr.neezer.mobile.feature.playlist

import fr.neezer.mobile.bridge.NzForeground
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.nz_ffi.HeartOutcome
import uniffi.nz_ffi.HeartState
import uniffi.nz_ffi.NzException
import uniffi.nz_ffi.PlaylistConflict
import uniffi.nz_ffi.PlaylistRole
import uniffi.nz_ffi.TrackRow

/**
 * The playlist's state machine, proven on the JVM (lot MB9).
 *
 * Every assertion is a COUNT or a piece of STATE the acceptance names — requests
 * per screen, the debounce's one `PUT`, the optimistic row that leaves before the
 * request, the row that comes back after a failure — and the clock is
 * `kotlinx-coroutines-test`'s virtual one: nothing sleeps (worker rule 6).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlaylistModelTest {
    /**
     * One test's world: a fake service, player and sharer, a model over a scope
     * on the TEST scheduler (so `advanceTimeBy` drives the debounce and the polls
     * — never a sleep), and the toasts it raised.
     *
     * The scope is its own, not `backgroundScope`: in this `kotlinx-coroutines-test`
     * a `backgroundScope` task is NOT advanced by `advanceUntilIdle`, which made
     * every test read an empty model (measured here: `calls=[]` after idle). A
     * scope on `StandardTestDispatcher(testScheduler)` is the same scheduler the
     * test advances, and `close()` cancels what it started.
     */
    private class Harness(test: kotlinx.coroutines.test.TestScope) {
        val scope = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.test.StandardTestDispatcher(test.testScheduler),
        )

        /** The process's write scope, stood in for: the same scheduler, its own life. */
        val writes = kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.test.StandardTestDispatcher(test.testScheduler),
        )
        val service = FakePlaylistService()
        val player = FakePlayer()
        val sharer = FakeSharer()
        val toasts = mutableListOf<String>()
        var retryValue: (() -> Unit)? = null
        var undoValue: (() -> Unit)? = null
        val orders = object : PlaylistOrders {
            val kept = mutableMapOf<String, Pair<PlaylistSort, Boolean>>()
            override fun read(id: String) = kept[id] ?: super.read(id)
            override fun save(id: String, sort: PlaylistSort, descending: Boolean) {
                kept[id] = sort to descending
            }
        }

        val model = PlaylistModel(
            service = service,
            player = player,
            sharer = sharer,
            scope = scope,
            io = kotlinx.coroutines.Dispatchers.Unconfined,
            toast = { text, retry ->
                toasts += text
                retryValue = retry
            },
            undoable = { text, undo ->
                toasts += text
                undoValue = undo
            },
            writeScope = writes,
            orders = orders,
            changedElsewhere = { 0L },
        )

        fun close() {
            scope.cancel()
            writes.cancel()
        }
    }

    private var harness: Harness? = null

    private fun kotlinx.coroutines.test.TestScope.harness(): Harness =
        Harness(this).also { harness = it }

    @org.junit.After
    fun tearDown() {
        harness?.close()
        harness = null
    }

    /**
     * The acceptance's first number: a 4 000-row playlist opens with ONE page
     * request, and the window hands out pages of 64 — never the whole list.
     */
    @Test
    fun a_four_thousand_row_playlist_opens_with_one_request_and_windows_its_pages() = runTest {
        val harness = harness()
        val model = harness.model
        model.start("pl-1")
        advanceUntilIdle()

        val state = model.state.value
        assertEquals(4_000, state.trackCount)
        assertEquals("one page request", 1, harness.service.calls.count { it == "playlist" })
        // The disk read happens (a warm visit would paint it); here it answers
        // nothing, so what is on screen is the network's answer.
        assertFalse("the page on screen is the server's", state.stale)
        assertEquals(
            "the suggestions are their own beat",
            1,
            harness.service.calls.count { it == "recommendations" },
        )
        assertNotNull(state.page)
        assertTrue(state.editable)

        // The window: pages of 64, never the 4 000 rows at once.
        val rows = state.rows!!
        assertEquals(64, rows.source.window(0, 64).size)
        assertEquals(4_000, rows.source.len())
        assertEquals(10, rows.source.window(3_990, 64).size)
    }

    /** A warm visit paints the kept copy first, then the network replaces it. */
    @Test
    fun the_kept_copy_paints_before_the_network() = runTest {
        val harness = harness()
        harness.service.cachedPage = PlaylistFixtures.page()
        val model = harness.model
        model.start("pl-1")
        advanceUntilIdle()
        assertEquals(listOf("cached", "playlist", "recommendations"), harness.service.calls)
    }

    /** What was changed during a refresh that fails stays: the core's copy has it. */
    @Test
    fun a_failed_refresh_keeps_what_was_changed_meanwhile() = runTest {
        val harness = harness()
        val before = PlaylistFixtures.page()
        harness.service.cachedPage = before
        harness.service.failure = RuntimeException("hors ligne")
        val read = kotlinx.coroutines.CompletableDeferred<Unit>()
        harness.service.readGate = read
        val model = harness.model
        model.start("pl-1")
        runCurrent()
        assertEquals(before.meta.title, model.state.value.page?.meta?.title)
        harness.service.cachedPage = before.copy(meta = before.meta.copy(title = "Renommée"))
        read.complete(Unit)
        advanceUntilIdle()
        assertTrue(model.state.value.stale)
        assertEquals("Renommée", model.state.value.page?.meta?.title)
    }

    /** With nothing kept and a dead link: the cause, never a spinner. */
    @Test
    fun a_failed_read_names_its_cause_and_retries() = runTest {
        val harness = harness()
        harness.service.failure = RuntimeException("hors ligne")
        val model = harness.model
        model.start("pl-1")
        advanceUntilIdle()
        val failed = model.state.value
        assertEquals("hors ligne", failed.failure)
        assertNull(failed.page)
        assertFalse(failed.loading)

        harness.service.failure = null
        model.retry()
        advanceUntilIdle()
        assertNull(model.state.value.failure)
        assertNotNull(model.state.value.page)
    }

    /**
     * The reorder: the move answers with no request, and a burst of moves becomes
     * ONE `PUT` after 400 ms.
     */
    @Test
    fun a_drag_answers_at_once_and_a_burst_is_one_put() = runTest {
        val harness = harness()
        val model = harness.model
        model.start("pl-1")
        advanceUntilIdle()
        model.toggleEdit()
        assertTrue(model.state.value.editing)

        model.move(0, 2)
        // `runCurrent`, not `advanceUntilIdle`: the coalescing window IS 400 ms of
        // virtual time, and advancing to idle would fire the `PUT` this asserts is
        // still pending.
        runCurrent()
        assertEquals("a move sends nothing yet", 0, harness.service.orderSaves)
        // Row 0 lands at index 2: the row THAT index now carries is the dragged one.
        assertEquals("Titre 0", model.state.value.rows!!.source.window(2, 1).first().title)
        assertEquals("Titre 1", model.state.value.rows!!.source.window(0, 1).first().title)

        // Three drags in less than the window → one PUT.
        model.move(2, 3)
        advanceTimeBy(100)
        model.move(3, 4)
        advanceTimeBy(100)
        model.move(4, 5)
        advanceTimeBy(PlaylistModel.ORDER_DEBOUNCE_MS + 1)
        advanceUntilIdle()
        assertEquals(1, harness.service.orderSaves)
    }

    /** A `409` on the order: the server's rows replace ours, and the person is told. */
    @Test
    fun a_conflict_on_the_order_adopts_the_servers_rows() = runTest {
        val harness = harness()
        val model = harness.model
        model.start("pl-1")
        advanceUntilIdle()
        model.toggleEdit()

        harness.service.writeConflict = PlaylistConflict.CONTENT
        harness.service.page = harness.service.page?.copy(
            meta = PlaylistFixtures.meta(version = 7u),
            rows = FakeRows(PlaylistFixtures.tracks(8)),
        )
        model.move(0, 1)
        advanceTimeBy(PlaylistModel.ORDER_DEBOUNCE_MS + 1)
        advanceUntilIdle()

        assertEquals("the server's order is what we show", 8, model.state.value.trackCount)
        assertTrue(
            "the conflict says so: ${harness.toasts}",
            harness.toasts.any { it.contains("changé entre-temps") },
        )
    }

    /** « Retirer »: the row leaves at once, and the write follows it in order. */
    @Test
    fun a_removal_leaves_at_once_and_the_write_follows() = runTest {
        val harness = harness()
        val model = harness.model
        model.start("pl-1")
        advanceUntilIdle()
        model.toggleEdit()

        model.removeAt(3)
        advanceUntilIdle()
        assertEquals(3_999, model.state.value.trackCount)
        assertEquals("Titre 4", model.state.value.rows!!.source.window(3, 1).first().title)
        assertTrue(harness.service.calls.indexOf("cut") < harness.service.calls.indexOf("saveCut"))
    }

    /**
     * « Retirer de la playlist » in a title's own menu, from a sorted list with
     * the title there twice: the row pressed leaves, and « Annuler » puts it
     * back before the title it stood before.
     */
    @Test
    fun a_title_removed_from_its_menu_comes_back_where_it_was() = runTest {
        val harness = harness()
        val service = harness.service
        fun placed(vararg numbers: Int) = rows(*numbers).mapIndexed { at, row -> row.copy(position = at.toUInt()) }
        val natural = placed(1, 2, 3, 1, 4)
        service.page = PlaylistFixtures.page().copy(rows = FakeRows(natural))
        service.naturalRows = natural
        val model = harness.model
        model.start("pl-1")
        advanceUntilIdle()
        model.chooseSort(PlaylistSort.Title)
        advanceUntilIdle()

        // Sorted: 1 1 2 3 4. The second « 1 » is the fourth of the list.
        val pressed = model.state.value.rows!!.source.window(1, 1).first()
        model.removeRow(pressed)
        advanceUntilIdle()
        assertEquals(listOf(3), service.lastCut)
        assertEquals("« Titre 1 » retiré de la playlist", harness.toasts.last())

        // Somebody added a title at the top meanwhile.
        service.naturalRows = placed(9, 1, 2, 3, 4)
        harness.undoValue!!.invoke()
        advanceUntilIdle()
        assertEquals("deezer:t1" to 4, service.lastPutBack)
        assertEquals("saveAppend", service.calls.last())
    }

    /** The removal was refused, so the title never left: « Annuler » adds no second copy. */
    @Test
    fun undoing_a_refused_removal_adds_nothing() = runTest {
        val harness = harness()
        val service = harness.service
        service.page = PlaylistFixtures.page().copy(rows = FakeRows(rows(1, 2, 3)))
        service.naturalRows = rows(1, 2, 3)
        val model = harness.model
        model.start("pl-1")
        advanceUntilIdle()
        service.writeFailure = RuntimeException("hors ligne")
        model.removeRow(rows(2).first())
        advanceUntilIdle()
        service.writeFailure = null
        harness.undoValue!!.invoke()
        advanceUntilIdle()
        assertNull(service.lastPutBack)
    }

    /** « Reprendre » starts at the title and the second kept; « Depuis le début » does not. */
    @Test
    fun a_playlist_left_on_the_way_goes_on_from_there() = runTest {
        val harness = harness()
        val model = harness.model
        harness.service.left = uniffi.nz_ffi.PlaylistLeft(index = 12u, atS = 95u, title = "Titre 12")
        model.start("pl-1")
        advanceUntilIdle()
        assertTrue(model.state.value.resuming)

        model.playAll()
        advanceUntilIdle()
        assertEquals(listOf(12 to 95), harness.player.resumed)

        // It plays: the line keeps « Depuis le début », the button is the player's.
        model.playerHolds(true)
        assertTrue(model.state.value.offered)
        model.playFromTop()
        advanceUntilIdle()
        assertEquals(listOf(12 to 95, 0 to 0), harness.player.resumed)

        // Another queue took the player: where it stopped, read again.
        harness.service.left = uniffi.nz_ffi.PlaylistLeft(index = 1u, atS = 40u, title = "Titre 1")
        model.playerHolds(false)
        advanceUntilIdle()
        assertEquals("Titre 1", model.state.value.left?.title)
    }

    /** Never left on the way: nothing is offered, and « Lire » is what it was. */
    @Test
    fun a_playlist_never_begun_offers_nothing() = runTest {
        val harness = harness()
        val model = harness.model
        model.start("pl-1")
        advanceUntilIdle()
        assertFalse(model.state.value.offered)
        assertFalse(model.state.value.resuming)
        model.playAll()
        advanceUntilIdle()
        assertEquals(emptyList<Pair<Int, Int>>(), harness.player.resumed)
        assertEquals(listOf(4_000 to "pl-1"), harness.player.played)
    }

    /** One request for 4 000 titles, shown in the new order, and « Annuler » sends the draw back. */
    @Test
    fun a_shuffled_order_is_one_request_and_can_be_undone() = runTest {
        val harness = harness()
        val service = harness.service
        val model = harness.model
        model.start("pl-1")
        advanceUntilIdle()
        model.chooseSort(PlaylistSort.Title)
        advanceUntilIdle()

        model.shuffleOrder()
        assertTrue(model.state.value.shuffling)
        model.shuffleOrder() // a second tap while the first is on its way
        advanceUntilIdle()
        assertEquals(listOf<ULong?>(null), service.shuffles)
        assertFalse(model.state.value.shuffling)
        assertTrue("a sorted view would hide it", model.state.value.manualView)
        assertEquals("Titre 3999", model.state.value.rows!!.source.window(0, 1).first().title)

        harness.undoValue!!.invoke()
        advanceUntilIdle()
        assertEquals(listOf<ULong?>(null, 7uL), service.shuffles)
        assertEquals("Titre 0", model.state.value.rows!!.source.window(0, 1).first().title)
    }

    /** The drag mode only exists in the natural order: reversed, « Retirer » would cut another row. */
    @Test
    fun the_edit_mode_goes_back_to_the_natural_order_and_is_left_when_it_flips() = runTest {
        val harness = harness()
        val model = harness.model
        model.start("pl-1")
        advanceUntilIdle()
        model.toggleDirection()
        advanceUntilIdle()
        model.toggleEdit()
        assertFalse("no handle before the rows are in their order", model.state.value.editing)
        advanceUntilIdle()
        assertTrue(model.state.value.editing)
        assertTrue(model.state.value.manualView)
        assertEquals("Titre 0", model.state.value.rows!!.source.window(0, 1).first().title)

        model.toggleDirection()
        assertFalse(model.state.value.editing)
    }

    /** « Modifier » from a sorted view: the playlist's order to drag in, the sorted view back after. */
    @Test
    fun editing_a_sorted_list_gives_its_view_back() = runTest {
        val harness = harness()
        val model = harness.model
        model.start("pl-1")
        advanceUntilIdle()
        model.chooseSort(PlaylistSort.Title)
        model.toggleDirection()
        model.onQuery("titre 1")
        advanceUntilIdle()

        model.toggleEdit()
        advanceUntilIdle()
        assertTrue(model.state.value.editing)
        assertEquals("the whole list, to drag in", 4_000, model.state.value.trackCount)
        model.move(0, 1)
        advanceUntilIdle()

        model.toggleEdit()
        advanceUntilIdle()
        val state = model.state.value
        assertFalse(state.editing)
        assertEquals(PlaylistSort.Title to true, state.sort to state.descending)
        assertEquals("the move was sent", 1, harness.service.orderSaves)
        assertEquals("the choice kept is the person's, not the edit's", PlaylistSort.Title to true, harness.orders.read("pl-1"))
    }

    /** A sort is that playlist's own, and comes back with it; the search does not. */
    @Test
    fun each_playlist_comes_back_in_its_order() = runTest {
        val harness = harness()
        val model = harness.model
        model.start("pl-1")
        advanceUntilIdle()
        model.chooseSort(PlaylistSort.Artist)
        model.onQuery("titre 1")
        advanceUntilIdle()

        model.start("pl-2")
        advanceUntilIdle()
        assertEquals(PlaylistSort.Position, model.state.value.sort)
        model.start("pl-1")
        advanceUntilIdle()
        assertEquals(PlaylistSort.Artist, model.state.value.sort)
        assertEquals("", model.state.value.query)
    }

    /** A failed removal puts the row back (the core's undo) and offers « Réessayer ». */
    @Test
    fun a_failed_removal_puts_the_row_back() = runTest {
        val harness = harness()
        val model = harness.model
        model.start("pl-1")
        advanceUntilIdle()
        model.toggleEdit()

        harness.service.writeFailure = RuntimeException("hors ligne")
        // The core puts the row back; the fake service answers the restored rows.
        model.removeAt(0)
        advanceUntilIdle()
        assertTrue("the list is re-read from the core", harness.service.calls.contains("rows"))
        assertTrue(
            "${harness.toasts}",
            harness.toasts.any { it.contains("n'a pas pu être retiré") },
        )
        assertNotNull("the toast offers Réessayer", harness.retryValue)
    }

    private fun rows(vararg ids: Int): List<TrackRow> = ids.map { PlaylistFixtures.track(it) }

    /** G4: the list was read again after the failure; an index names another title. */
    @Test
    fun a_retried_removal_names_the_row_not_its_place() = runTest {
        // (removed index, the list the core holds after the failure, what the retry cuts)
        val cases = listOf(
            // Somebody added a title at the top meanwhile.
            Triple(2, rows(7, 1, 2, 3, 1, 4), listOf(3)),
            // The request had landed, its answer was lost: nothing left to remove.
            Triple(2, rows(1, 2, 1, 4), null),
            // The second row of a title held twice, not the first.
            Triple(3, rows(1, 2, 3, 1, 4), listOf(3)),
            // One of the two is gone already: the other one stays.
            Triple(3, rows(1, 2, 3, 4), null),
        )
        for ((index, after, expected) in cases) {
            val harness = harness()
            val service = harness.service
            service.page = PlaylistFixtures.page().copy(rows = FakeRows(rows(1, 2, 3, 1, 4)))
            service.naturalRows = rows(1, 2, 3, 1, 4)
            val model = harness.model
            model.start("pl-1")
            advanceUntilIdle()
            model.toggleEdit()
            advanceUntilIdle()
            service.writeFailure = RuntimeException("hors ligne")
            model.removeAt(index)
            advanceUntilIdle()
            assertEquals(listOf(index), service.lastCut)

            service.writeFailure = null
            service.naturalRows = after
            harness.retryValue!!.invoke()
            advanceUntilIdle()
            assertEquals("$index", if (expected == null) 1 else 2, service.cuts)
            assertEquals("$index", expected ?: listOf(index), service.lastCut)
            harness.close()
        }
    }

    /** G4: an append whose answer was lost landed; « Réessayer » adds it once. */
    @Test
    fun a_retried_append_never_duplicates_what_the_server_took() = runTest {
        for (landed in listOf(true, false)) {
            val harness = harness()
            val service = harness.service
            // The title is in the list once already: adding it again is a choice.
            service.page = PlaylistFixtures.page().copy(rows = FakeRows(rows(1, 2)))
            service.naturalRows = rows(1, 2)
            val model = harness.model
            model.start("pl-1")
            advanceUntilIdle()
            service.writeFailure = RuntimeException("délai dépassé")
            model.addTracks(rows(2, 5))
            advanceUntilIdle()
            assertEquals(1, service.appends)

            service.writeFailure = null
            if (landed) service.naturalRows = rows(1, 2, 2, 5)
            harness.toasts.clear()
            harness.retryValue!!.invoke()
            advanceUntilIdle()
            assertEquals("landed=$landed", if (landed) 1 else 2, service.appends)
            assertEquals(listOf("2 titres ajoutés à la playlist"), harness.toasts)
            harness.close()
        }
    }

    /** G4: « Tout ajouter » again sends the same titles, not the section's new ones. */
    @Test
    fun a_retried_add_all_sends_the_titles_that_were_asked() = runTest {
        val harness = harness()
        val service = harness.service
        val model = harness.model
        model.start("pl-1")
        advanceUntilIdle()
        val asked = (model.state.value.recs as RecsUi.Ready).tracks.map { it.key }
        service.naturalRows = rows(1, 2)
        service.writeFailure = RuntimeException("hors ligne")
        service.recs = listOf(PlaylistFixtures.track(9_100))
        model.addAllRecommendations()
        advanceUntilIdle()
        service.writeFailure = null
        harness.retryValue!!.invoke()
        advanceUntilIdle()
        assertEquals(asked, service.lastAppend)
        assertEquals(2, service.appends)
    }

    /** An append is one request, and the suggestions that were added leave. */
    @Test
    fun an_append_is_one_request_and_the_suggestions_leave() = runTest {
        val harness = harness()
        val model = harness.model
        model.start("pl-1")
        advanceUntilIdle()
        val recs = model.state.value.recs
        assertTrue(recs is RecsUi.Ready)
        assertEquals(2, (recs as RecsUi.Ready).tracks.size)

        model.addRecommendation(recs.tracks.first())
        advanceUntilIdle()
        assertEquals(1, harness.service.appends)
        assertEquals(1, harness.service.calls.count { it == "saveAppend" })
        assertEquals(4_001, model.state.value.rows?.len() ?: 0)
    }

    /** « Tout ajouter » appends the visible suggestions in ONE request. */
    @Test
    fun adding_all_the_suggestions_is_one_request() = runTest {
        val harness = harness()
        val model = harness.model
        model.start("pl-1")
        advanceUntilIdle()
        model.addAllRecommendations()
        advanceUntilIdle()
        assertEquals(1, harness.service.appends)
        assertEquals(4_002, model.state.value.rows?.len() ?: 0)
        val added = (model.state.value.recs as? RecsUi.Ready)?.tracks
        assertEquals(emptyList<Any>(), added)
    }

    /** MOBILEKT06-Y: a `409` on « Tout ajouter » is said, not announced as a success. */
    @Test
    fun adding_all_the_suggestions_on_a_conflict_does_not_claim_success() = runTest {
        val harness = harness()
        val model = harness.model
        model.start("pl-1")
        advanceUntilIdle()
        harness.service.writeConflict = PlaylistConflict.CONTENT
        // The core kept the page it has just read again: who moved it.
        harness.service.cachedPage = PlaylistFixtures.page()
        model.addAllRecommendations()
        advanceUntilIdle()
        assertTrue(harness.toasts.toString(), harness.toasts.none { it.contains("titres ajoutés") })
        assertTrue(harness.toasts.toString(), harness.toasts.any { it == "Modifiée par bench — rechargée." })
    }

    /** MOBILEKT06-X: « Ajouter des titres » knows the keys of the whole page. */
    @Test
    fun the_add_sheet_reads_the_whole_page_keys() = runTest {
        val harness = harness()
        val model = harness.model
        model.start("pl-1")
        advanceUntilIdle()
        model.openAddTracks()
        advanceUntilIdle()
        assertEquals(4_000, model.state.value.add!!.existing.size)
    }

    /** A rename shows at once and comes back when the request fails. */
    @Test
    fun a_rename_is_optimistic_and_reverts() = runTest {
        val harness = harness()
        val model = harness.model
        model.start("pl-1")
        advanceUntilIdle()

        model.openMeta()
        assertTrue(model.state.value.editingMeta)
        model.onTitle("Nouveau nom")
        model.saveMeta()
        advanceUntilIdle()
        assertTrue(
            "the rename is the one request",
            harness.service.calls.contains("edit:Nouveau nom"),
        )
        assertFalse(model.state.value.editingMeta)

        harness.service.writeFailure = RuntimeException("refusé")
        model.openMeta()
        model.onTitle("Encore un autre")
        model.saveMeta()
        advanceUntilIdle()
        assertEquals(
            "the failed rename is put back",
            "Nouveau nom",
            model.state.value.displayTitle,
        )
    }

    /** The drag mode only exists in the natural order: a search or a sort leaves it. */
    @Test
    fun the_drag_mode_is_only_in_the_natural_order() = runTest {
        val harness = harness()
        val model = harness.model
        model.start("pl-1")
        advanceUntilIdle()
        model.toggleEdit()
        assertTrue(model.state.value.editing)

        model.onQuery("titre 1")
        advanceUntilIdle()
        assertFalse("a projection is not an order", model.state.value.editing)
        assertTrue(model.state.value.trackCount < 4_000)

        model.onQuery("")
        model.toggleEdit()
        model.chooseSort(PlaylistSort.Title)
        advanceUntilIdle()
        assertFalse(model.state.value.editing)

        model.chooseSort(PlaylistSort.Position)
        advanceUntilIdle()
        assertTrue(model.state.value.manualView)
    }

    /** The collaborators: an invite is one request; a refusal refreshes the rights. */
    @Test
    fun the_members_are_invited_and_a_refusal_is_named() = runTest {
        val harness = harness()
        val model = harness.model
        model.start("pl-1")
        advanceUntilIdle()
        model.openMembers()
        assertNotNull(model.state.value.members)
        assertEquals(1, model.state.value.members!!.members.size)

        model.onInviteName("camille")
        model.onInviteRole(PlaylistRole.EDITOR)
        harness.service.membersWrite = PlaylistFixtures.membersWrite(
            members = listOf(PlaylistFixtures.owner(), uniffi.nz_ffi.PlaylistMember("u2", "camille", PlaylistRole.EDITOR, null)),
        )
        model.invite()
        advanceUntilIdle()
        assertTrue(harness.service.calls.contains("invite:camille"))
        assertEquals(2, model.state.value.members!!.members.size)
        assertEquals("", model.state.value.members!!.username)

        harness.service.membersWrite = PlaylistFixtures.membersWrite(
            role = PlaylistRole.VIEWER,
            canEdit = false,
            canManage = false,
            denied = true,
        )
        model.onInviteName("sam")
        model.invite()
        advanceUntilIdle()
        val sheet = model.state.value.members!!
        assertTrue(sheet.denied)
        assertFalse(sheet.canManage)
        assertEquals(
            "Tu n'as plus le droit de gérer les collaborateurs.",
            sheet.error,
        )
    }

    /** The export: the formats, the services, the job followed once per 800 ms. */
    @Test
    fun the_export_reads_its_formats_and_follows_the_job() = runTest {
        val harness = harness()
        val model = harness.model
        model.start("pl-1")
        advanceUntilIdle()
        model.openExport()
        advanceUntilIdle()
        val export = model.state.value.export!!
        assertEquals(listOf("opus320", "flac"), export.formats.map { it.id })
        assertEquals("opus320", export.fmt)
        assertEquals("the linked service is chosen", "spotify", export.service)

        // The POST, then ONE poll: the job runs, and the screen says so.
        model.sendExport()
        runCurrent()
        assertTrue(model.state.value.export!!.job!!.running)

        // One poll per 800 ms; the job ends when the server says so. A poll loop
        // is why this test steps the clock instead of `advanceUntilIdle` — an
        // always-running job would spin virtual time for ever (measured: the
        // first version of this test hung the suite for 4 minutes).
        harness.service.job = PlaylistFixtures.job(running = false, matched = 3u, missing = 1u)
        advanceTimeBy(PlaylistModel.POLL_MS + 1)
        runCurrent()
        val done = model.state.value.export!!.job!!
        assertFalse(done.running)
        assertEquals(3u, done.matched)
        assertEquals(1u, done.missingCount)
        assertTrue(done.percent > 0u)
    }

    /** MOBILEKT06-R: a job the server forgot (404) ends the follow with its cause, no storm. */
    @Test
    fun a_lost_export_job_stops_the_follow_with_a_cause() = runTest {
        val harness = harness()
        val model = harness.model
        model.start("pl-1")
        advanceUntilIdle()
        model.openExport()
        advanceUntilIdle()
        model.sendExport()
        runCurrent()
        harness.service.exportJobFailure = uniffi.nz_ffi.NzException.Server(404u, "introuvable")
        advanceTimeBy(PlaylistModel.POLL_MS + 1)
        runCurrent()
        val job = model.state.value.export!!.job!!
        assertFalse(job.running)
        assertTrue(job.error.orEmpty().contains("perdu"))
        val reads = harness.service.calls.count { it == "exportJob" }
        advanceTimeBy(60_000)
        assertEquals("no poll after the verdict", reads, harness.service.calls.count { it == "exportJob" })
    }

    /** An export's follow-up waits for the screen: no read in the background, one at once on return. */
    @Test
    fun an_export_is_not_polled_in_the_background() = runTest {
        val harness = harness()
        val model = harness.model
        model.start("pl-1")
        advanceUntilIdle()
        model.openExport()
        advanceUntilIdle()
        harness.service.job = harness.service.job.copy(running = true)
        model.sendExport()
        runCurrent()
        val reads = { harness.service.calls.count { it == "exportJob" } }
        val before = reads()
        try {
            NzForeground.report(false)
            advanceTimeBy(10 * 60_000L)
            runCurrent()
            assertEquals("ten minutes away (old: 750 more)", before, reads())
            NzForeground.report(true)
            runCurrent()
            assertEquals("one read at once", before + 1, reads())
        } finally {
            // A job that never ends would keep the virtual clock running for good.
            harness.service.job = harness.service.job.copy(running = false)
            NzForeground.report(true)
        }
    }

    /** The public link: read, created, and the URL shared with its origin. */
    @Test
    fun the_public_link_is_created_and_shared() = runTest {
        val harness = harness()
        val model = harness.model
        model.start("pl-1")
        advanceUntilIdle()
        model.openExport()
        advanceUntilIdle()
        assertNull(model.state.value.export!!.link)

        model.createLink()
        advanceUntilIdle()
        assertNotNull(model.state.value.export!!.link)
        assertTrue(harness.toasts.any { it == "Lien public créé" })

        model.revokeLink(confirmed = false)
        assertEquals(PlaylistModel.Confirm.RevokeLink, model.state.value.confirm)
        model.revokeLink(confirmed = true)
        advanceUntilIdle()
        assertNull(model.state.value.export!!.link)
        assertTrue(harness.service.calls.contains("revokeShare"))
    }

    /** Deleting asks first, and a deleted playlist takes the screen with it. */
    @Test
    fun deleting_asks_first_and_leaves() = runTest {
        val harness = harness()
        val model = harness.model
        model.start("pl-1")
        advanceUntilIdle()

        model.delete(confirmed = false)
        assertEquals(PlaylistModel.Confirm.Delete, model.state.value.confirm)
        assertFalse(harness.service.calls.contains("delete"))

        model.delete(confirmed = true)
        advanceUntilIdle()
        assertTrue(harness.service.calls.contains("delete"))
        assertTrue(model.state.value.gone)
        assertEquals("Playlist supprimée", harness.toasts.last())
    }

    /** Play and shuffle hand the playlist's context to the player. */
    @Test
    fun play_hands_the_whole_list_and_its_context_to_the_player() = runTest {
        val harness = harness()
        val model = harness.model
        model.start("pl-1")
        advanceUntilIdle()
        model.playAll()
        model.shufflePlay()
        advanceUntilIdle()
        assertEquals(listOf(4_000 to "pl-1", 4_000 to "shuffle:pl-1"), harness.player.played)
    }

    /**
     * Row 55: « Lire » and « Mélanger » play the WHOLE list in its natural order
     * whatever the search and the sort show (`Playlist.svelte` plays
     * `data.tracks`). The old model played the projection: 1 111 titles sorted
     * by title for « titre 1 ».
     */
    @Test
    fun play_ignores_the_search_and_the_sort_like_the_web() = runTest {
        val harness = harness()
        val model = harness.model
        model.start("pl-1")
        advanceUntilIdle()
        model.onQuery("titre 1")
        model.chooseSort(PlaylistSort.Title)
        advanceUntilIdle()
        assertTrue("the screen shows a projection", model.state.value.trackCount < 4_000)
        harness.service.naturalRows = PlaylistFixtures.tracks(4_000)

        model.playAll()
        model.shufflePlay()
        advanceUntilIdle()
        assertEquals(listOf(4_000 to "pl-1", 4_000 to "shuffle:pl-1"), harness.player.played)
        val natural = PlaylistFixtures.tracks(4_000).map { it.key }
        assertEquals("the natural order", natural, harness.player.queues[0])
        assertEquals(natural, harness.player.queues[1])
    }

    /**
     * The ⋯'s « Lire ensuite » / « Ajouter à la file »: the WHOLE list in its
     * natural order (as « Lire »), ONE queue command each, 0 request more than
     * the page's, and a toast that names the list.
     */
    @Test
    fun the_whole_list_goes_into_the_queue_from_the_menu() = runTest {
        val harness = harness()
        val model = harness.model
        model.start("pl-1")
        advanceUntilIdle()
        model.onQuery("titre 1")
        advanceUntilIdle()
        harness.service.naturalRows = PlaylistFixtures.tracks(4_000)
        val requests = harness.service.calls.size

        model.queueAll(next = true)
        model.queueAll(next = false)
        advanceUntilIdle()

        assertEquals(listOf(4_000 to "next", 4_000 to "last"), harness.player.played)
        val natural = PlaylistFixtures.tracks(4_000).map { it.key }
        assertEquals(natural, harness.player.queues[0])
        assertEquals(natural, harness.player.queues[1])
        val title = model.state.value.displayTitle
        assertEquals(
            listOf("Lira ensuite « $title »", "« $title » ajouté à la file"),
            harness.toasts.takeLast(2),
        )
        assertEquals("no request but the fresh rows", 0, harness.service.calls.drop(requests).count { it == "playlist" })

        model.startFlow()
        assertEquals("« Lancer en Flow » names the list, once", listOf("pl-1"), harness.player.flows)
    }

    /** « Ajouter des titres » asks MB6's search once per settled term. */
    @Test
    fun the_add_sheet_searches_once_per_settled_term() = runTest {
        val harness = harness()
        val model = harness.model
        model.start("pl-1")
        advanceUntilIdle()

        model.openAddTracks()
        advanceUntilIdle()
        assertEquals(0, harness.service.calls.count { it.startsWith("search:") })

        // Nine keys in less than the box's beat: one request.
        for (term in listOf("d", "da", "daf", "daft", "daft p", "daft pu", "daft pun", "daft punk", "daft punk")) {
            model.onAddTerm(term)
        }
        advanceTimeBy(PlaylistModel.ADD_DEBOUNCE_MS + 1)
        advanceUntilIdle()
        assertEquals(1, harness.service.calls.count { it.startsWith("search:") })
        assertEquals(1, model.state.value.add!!.rows.size)

        // The keyboard's magnifier: at once, and never the same term twice.
        model.submitAddTerm()
        model.onAddTerm("moby")
        model.submitAddTerm()
        runCurrent()
        assertEquals(2, harness.service.calls.count { it.startsWith("search:") })
        advanceUntilIdle()
        assertEquals("the box's beat was dropped", 2, harness.service.calls.count { it.startsWith("search:") })

        // One letter is a search too, as on the web.
        model.onAddTerm("m")
        model.submitAddTerm()
        advanceUntilIdle()
        assertEquals(3, harness.service.calls.count { it.startsWith("search:") })

        // The fake's hit is already in the 4 000-row page: marked, and it still adds.
        val held = model.state.value.add!!.rows.first()
        assertTrue(held.key in model.state.value.add!!.existing)
        model.addFromSheet(held)
        model.addFromSheet(held) // ticked now: a double tap is one add
        advanceUntilIdle()
        assertEquals("a held title is added once more", 1, harness.service.appends)
        assertEquals("Ajouté à la playlist", harness.toasts.last())
    }

    /** « Recherche… » stands from the first key: « Aucun résultat » never flashes before an answer. */
    @Test
    fun a_term_not_yet_asked_is_a_search_on_its_way() = runTest {
        val harness = harness()
        val model = harness.model
        model.start("pl-1")
        advanceUntilIdle()
        model.openAddTracks()
        model.onAddTerm("daft")
        assertTrue(model.state.value.add!!.loading)
        model.onAddTerm("")
        assertFalse(model.state.value.add!!.loading)
    }

    /**
     * The one « Fermer » of the page's sheets closes whichever is open. It only
     * knew the people and the export: « … » stayed over the page after a tap
     * on any of its entries.
     */
    @Test
    fun closing_a_sheet_closes_the_one_that_is_open() = runTest {
        val harness = harness()
        val model = harness.model
        model.start("pl-1")
        advanceUntilIdle()
        model.openMore()
        assertTrue(model.state.value.more)
        model.closeSheet()
        assertFalse(model.state.value.more)
        model.openMembers()
        assertNotNull(model.state.value.members)
        model.closeSheet()
        assertEquals(null, model.state.value.members)
        model.openExport()
        advanceUntilIdle()
        model.closeSheet()
        assertEquals(null, model.state.value.export)
    }

    /** The server's 256 characters are the field's: a longer paste is cut, never a refused save. */
    @Test
    fun a_name_stops_at_the_servers_length() = runTest {
        val model = harness().model
        model.start("pl-1")
        advanceUntilIdle()
        model.openMeta()
        model.onTitle("a".repeat(300))
        model.onDescription("b".repeat(300))
        assertEquals(256, model.state.value.draftTitle.length)
        assertEquals(256, model.state.value.draftDescription.length)
    }

    /** What a failed write says, in the web's words, and the right that left re-reads the page. */
    @Test
    fun a_failed_edit_names_its_cause() = runTest {
        val harness = harness()
        val model = harness.model
        model.start("pl-1")
        advanceUntilIdle()
        suspend fun rename(failure: Exception) {
            harness.service.writeFailure = failure
            model.openMeta()
            model.onTitle("Autre nom")
            model.saveMeta()
            advanceUntilIdle()
        }
        rename(NzException.Offline())
        assertEquals("Hors ligne : la modification n'a pas été enregistrée.", harness.toasts.last())
        rename(NzException.Server(400u, "invalid title"))
        assertEquals("Nom ou description invalide (256 caractères au plus).", harness.toasts.last())
        val reads = harness.service.calls.count { it == "playlist" }
        rename(NzException.Server(403u, "forbidden"))
        assertEquals("Tu n'as plus le droit de modifier cette playlist.", harness.toasts.last())
        assertEquals("the page is read again", reads + 1, harness.service.calls.count { it == "playlist" })
    }

    /** `lib/actions.js#memberError`, sentence for sentence. */
    @Test
    fun a_membership_refusal_says_what_to_do() {
        fun server(status: Int, detail: String) = memberError(NzException.Server(status.toUShort(), detail), "zoé")
        assertEquals("Aucun compte ne s'appelle « zoé » sur ce serveur.", server(404, "unknown user"))
        assertEquals("Cette playlist ne t'est plus accessible.", server(404, "unknown playlist"))
        assertEquals("C'est ton propre compte.", server(400, "self"))
        assertEquals("Indique un nom d'utilisateur.", server(400, "invalid username"))
        assertEquals("Tu n'as plus le droit de gérer les collaborateurs.", server(403, "forbidden"))
        assertEquals("Hors ligne : la modification n'a pas été enregistrée.", memberError(NzException.Offline()))
        assertEquals("Impossible de modifier les collaborateurs.", server(500, "boom"))
    }

    /** Leaving asks first, says nothing of an access « lost », and goes back once. */
    @Test
    fun leaving_goes_back_without_an_alarm() = runTest {
        val harness = harness()
        val model = harness.model
        model.start("pl-1")
        advanceUntilIdle()
        model.leave(confirmed = false)
        assertEquals(PlaylistModel.Confirm.Leave, model.state.value.confirm)
        assertFalse(harness.service.calls.contains("leave"))
        model.leave(confirmed = true)
        advanceUntilIdle()
        assertTrue(model.state.value.gone)
        assertTrue(harness.toasts.toString(), harness.toasts.none { it.contains("plus accessible") })
    }

    /**
     * Row 15: a tap on a row of « Ajouter des titres » IS the add — ONE
     * `POST …/tracks` per tapped title, the row ticked at once, the sheet left
     * open (`AddTracksSheet.svelte#add` → `Playlist.svelte#onAdded`). The old
     * sheet gathered the picks behind an « Ajouter » and sent them in one POST,
     * and a dismissed sheet lost them.
     */
    @Test
    fun each_tap_in_the_add_sheet_is_one_add_like_the_web() = runTest {
        val harness = harness()
        val model = harness.model
        model.start("pl-1")
        advanceUntilIdle()
        harness.service.searchHits = listOf(PlaylistFixtures.track(9_500), PlaylistFixtures.track(9_501))
        model.openAddTracks()
        model.onAddTerm("titre 95")
        advanceTimeBy(PlaylistModel.ADD_DEBOUNCE_MS - 1)
        runCurrent()
        assertEquals("the box waits the web's 280 ms", 0, harness.service.calls.count { it.startsWith("search:") })
        advanceTimeBy(2)
        advanceUntilIdle()
        assertEquals(1, harness.service.calls.count { it.startsWith("search:") })
        val (first, second) = model.state.value.add!!.rows

        model.addFromSheet(first)
        assertTrue("ticked at the tap", first.key in model.state.value.add!!.added)
        advanceUntilIdle()
        assertEquals(1, harness.service.appends)
        model.addFromSheet(first) // a second tap on a ticked row sends nothing
        model.addFromSheet(second)
        advanceUntilIdle()
        assertEquals("one request per tapped title", 2, harness.service.appends)
        assertEquals(2, harness.service.calls.count { it == "saveAppend" })
        assertNotNull("the sheet stays open", model.state.value.add)
        assertEquals(setOf(first.key, second.key), model.state.value.add!!.added)
    }

    /** A refused add un-ticks its row in the sheet. */
    @Test
    fun a_refused_add_from_the_sheet_unticks_the_row() = runTest {
        val harness = harness()
        val model = harness.model
        model.start("pl-1")
        advanceUntilIdle()
        harness.service.searchHits = listOf(PlaylistFixtures.track(9_500))
        model.openAddTracks()
        model.onAddTerm("titre 9500")
        advanceTimeBy(PlaylistModel.ADD_DEBOUNCE_MS + 1)
        advanceUntilIdle()
        harness.service.writeFailure = RuntimeException("hors ligne")
        model.addFromSheet(model.state.value.add!!.rows.first())
        advanceUntilIdle()
        assertTrue(model.state.value.add!!.added.isEmpty())
    }

    /**
     * A suggestion's tap plays THAT title (then its radio). It was wired to
     * `openRow(track, 0)`: the playlist from its first row, another title.
     */
    @Test
    fun a_suggestion_tap_plays_the_suggestion_not_the_playlist() = runTest {
        val harness = harness()
        val model = harness.model
        model.start("pl-1")
        advanceUntilIdle()
        val suggestion = PlaylistFixtures.tracks(1).first().copy(key = "rec-1", id = "rec-1")
        model.playRecommendation(suggestion)
        assertEquals(listOf(1 to "track:rec-1"), harness.player.played)
    }

    /** A row's heart flips at once and writes once; a refusal flips it back and offers the same write. */
    @Test
    fun a_row_heart_flips_at_once_and_a_refusal_flips_it_back() = runTest {
        val harness = harness()
        val model = harness.model
        model.start("pl-1")
        advanceUntilIdle()
        val row = PlaylistFixtures.tracks(1).first().copy(liked = false)

        model.toggleLike(row)
        assertEquals(true, model.liked(row))
        advanceUntilIdle()
        assertEquals(listOf(row.key to true), harness.service.likes)

        harness.service.likeFails = true
        model.toggleLike(row)
        advanceUntilIdle()
        assertEquals("the refusal puts the heart back", true, model.liked(row))
        assertEquals(listOf(row.key to true, row.key to false), harness.service.likes)
        assertEquals("« Réessayer » is offered", true, harness.retryValue != null)
    }

    /**
     * [21] A playlist the person cannot edit (a viewer's): the page's heart
     * flips in the same frame, ONE write with the page's title, and the SPA's
     * words once it landed (`toggleEntityFavorite`).
     */
    @Test
    fun the_heart_of_a_read_only_playlist_flips_at_once_and_writes_once() = runTest {
        val harness = harness()
        harness.service.page = PlaylistFixtures.page(role = PlaylistRole.VIEWER, editable = false, canManage = false)
        val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
        harness.service.writeGate = gate
        val model = harness.model
        model.start("pl-1")
        advanceUntilIdle()
        assertFalse(model.state.value.editable)
        assertEquals(false, model.state.value.page?.meta?.isFavorite)

        model.toggleFavorite()
        assertEquals("optimistic: the heart is full before the answer", true, model.state.value.page?.meta?.isFavorite)
        runCurrent()
        assertTrue("nothing said before the answer", harness.toasts.isEmpty())
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf(Triple("pl-1", true, "Playlist de 4 000 titres")), harness.service.favorites)
        assertEquals(listOf("Ajouté à tes favoris"), harness.toasts)
        assertEquals(true, model.state.value.page?.meta?.isFavorite)

        model.toggleFavorite()
        advanceUntilIdle()
        assertEquals(Triple("pl-1", false, "Playlist de 4 000 titres"), harness.service.favorites.last())
        assertEquals("Retiré de tes favoris", harness.toasts.last())
    }

    /**
     * [21] The core's word is drawn as it is: a playlist imported first stays
     * lit and says so, its end is drawn without a tap, and a tap a newer one
     * overtook draws and says nothing.
     */
    @Test
    fun the_heart_draws_what_the_core_answers() = runTest {
        val harness = harness()
        harness.service.page = PlaylistFixtures.page(role = PlaylistRole.VIEWER, editable = false, canManage = false)
        val model = harness.model
        model.start("pl-1")
        advanceUntilIdle()
        fun lit() = model.state.value.page?.meta?.isFavorite

        harness.service.favoriteAnswer = HeartOutcome(HeartState.IMPORTING, true, null)
        model.toggleFavorite()
        advanceUntilIdle()
        assertEquals(true, lit())
        assertEquals(listOf("Ajout à tes favoris en cours…"), harness.toasts)
        model.heartDrawn("another", false)
        assertEquals(true, lit())
        model.heartDrawn("pl-1", false)
        assertEquals(false, lit())

        harness.service.favoriteAnswer = HeartOutcome(HeartState.SUPERSEDED, false, null)
        model.toggleFavorite()
        advanceUntilIdle()
        assertEquals("the newer tap draws its own", true, lit())
        assertEquals(1, harness.toasts.size)
    }

    /** [21] A refused heart flips back, says why and offers « Réessayer ». */
    @Test
    fun a_refused_heart_flips_back_with_its_cause() = runTest {
        val harness = harness()
        harness.service.page = PlaylistFixtures.page(role = PlaylistRole.VIEWER, editable = false, canManage = false)
        harness.service.favoriteFails = true
        val model = harness.model
        model.start("pl-1")
        advanceUntilIdle()

        model.toggleFavorite()
        assertEquals(true, model.state.value.page?.meta?.isFavorite)
        advanceUntilIdle()
        assertEquals("the refusal puts the heart back", false, model.state.value.page?.meta?.isFavorite)
        assertTrue(harness.toasts.toString(), harness.toasts.single().startsWith("Échec de la mise à jour : "))
        assertNotNull("« Réessayer » is offered", harness.retryValue)

        harness.service.favoriteFails = false
        harness.retryValue!!.invoke()
        advanceUntilIdle()
        assertEquals(true, model.state.value.page?.meta?.isFavorite)
        assertEquals(2, harness.service.favorites.size)
    }

    /** [21] The owner's page has no heart (`{#if editable} … {:else if CAN_KEEP}`): a stray call sends nothing. */
    @Test
    fun an_editable_playlist_sends_no_heart() = runTest {
        val harness = harness()
        val model = harness.model
        model.start("pl-1")
        advanceUntilIdle()
        assertTrue(model.state.value.editable)

        model.toggleFavorite()
        advanceUntilIdle()
        assertTrue(harness.service.favorites.isEmpty())
        assertEquals(false, model.state.value.page?.meta?.isFavorite)
    }
}
