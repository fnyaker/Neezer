package fr.neezer.mobile.feature.library

import fr.neezer.mobile.bridge.ScreenState
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.nz_ffi.HistoryEventData
import uniffi.nz_ffi.HistoryPageData
import uniffi.nz_ffi.TrackRow
import java.time.LocalDate
import java.time.ZoneId

/**
 * The history's logic, on the JVM: the keyset cursor, the filters, the appended
 * pages, the two failures (the first page's and a later one's), and the day
 * grouping — which is a PURE function, so « Aujourd'hui » is pinned to a fixed
 * date instead of read from the clock.
 */
class HistoryModelTest {

    private class FakeHistory(
        var first: HistoryPageData = LibraryFixtures.page(),
        var cached: HistoryPageData? = LibraryFixtures.page(),
        var next: HistoryPageData? = LibraryFixtures.page(
            events = listOf(LibraryFixtures.event(100, "2026-11-16T09:12:00", 1, title = "Plus ancien")),
            next = null,
        ),
    ) : HistoryService {
        var firstCalls = 0
        var moreCalls = 0
        var cachedCalls = 0
        var lastBefore: String? = null
        var lastBeforeId: Long? = null
        var lastOutcome: String? = null
        var failFirst: Exception? = null
        var failMore: Exception? = null

        /** When set, a later page waits on it: « Charger plus » is observably in flight. */
        var moreGate: CompletableDeferred<Unit>? = null

        override suspend fun cached(outcome: String): HistoryPageData? {
            cachedCalls++
            return cached
        }

        override suspend fun page(
            outcome: String?,
            before: String?,
            beforeId: Long?,
            limit: UInt,
        ): HistoryPageData {
            lastOutcome = outcome
            if (before != null || beforeId != null) {
                moreCalls++
                lastBefore = before
                lastBeforeId = beforeId
                moreGate?.await()
                failMore?.let { throw it }
                return next ?: LibraryFixtures.emptyPage()
            }
            firstCalls++
            failFirst?.let { throw it }
            return first
        }
    }

    private class FakePlayer : LibraryPlayer {
        val plays = mutableListOf<Pair<List<String>, String>>()

        override fun play(tracks: List<TrackRow>, start: Int, contextKind: String, contextId: String) {
            plays += tracks.map { it.key } to contextKind
        }

        override fun playShuffled(tracks: List<TrackRow>, contextKind: String, contextId: String) = Unit

        override fun playNext(row: TrackRow) = Unit
    }

    private val zone: ZoneId = ZoneId.of("Europe/Paris")
    private val today = LocalDate.of(2026, 11, 17)

    private fun harness(
        service: FakeHistory = FakeHistory(),
        player: FakePlayer = FakePlayer(),
    ): Triple<HistoryModel, FakeHistory, FakePlayer> {
        val model = HistoryModel(
            service = service,
            player = player,
            scope = CoroutineScope(Dispatchers.Unconfined),
            io = Dispatchers.Unconfined,
            toast = {},
            zone = zone,
            today = { today },
        )
        model.load()
        return Triple(model, service, player)
    }

    /** The first page: ONE request, its events, its cursor and its summary. */
    @Test
    fun theFirstPageIsOneRequest() {
        val (model, service, _) = harness()
        assertEquals(1, service.firstCalls)
        assertEquals(1, service.cachedCalls)
        val state = model.state.value
        assertEquals(2, state.events.size)
        assertEquals(41, state.summary?.listens?.toInt())
        assertEquals("2026-11-17T20:58:00", state.next?.before.orEmpty())
        assertTrue(state.screen is ScreenState.Ready)
        assertNull("« Tout » asks no filter", service.lastOutcome)
    }

    /** MOBILEKT04-22: a copy shown for want of a network is read again on the next visit. */
    @Test
    fun aStaleCopyIsReadAgainOnTheNextVisit() {
        val service = FakeHistory().apply { failFirst = IllegalStateException("Hors ligne") }
        val (model, _, _) = harness(service)
        assertTrue((model.state.value.screen as ScreenState.Ready).stale)
        val before = service.firstCalls
        service.failFirst = null
        model.load()
        assertEquals(before + 1, service.firstCalls)
        assertEquals(false, (model.state.value.screen as ScreenState.Ready).stale)
        model.load()
        assertEquals("a fresh page is not read twice", before + 1, service.firstCalls)
    }

    /** N5: three titles heard, then the leaf again: they are there, and the older pages stay. */
    @Test
    fun aVisitAfterAListenReadsWhatWasHeard() {
        val (model, service, _) = harness()
        model.visit(heard = 4, playing = false)
        model.loadMore()
        assertEquals(3, model.state.value.events.size)
        val calls = service.firstCalls
        model.visit(heard = 4, playing = false)
        assertEquals("nothing heard: no request", calls, service.firstCalls)

        val seen = mutableListOf<HistoryModel.State>()
        val watch = CoroutineScope(Dispatchers.Unconfined).launch { model.state.collect { seen += it } }
        service.first = LibraryFixtures.page(
            events = listOf(LibraryFixtures.event(103, "2026-11-17T22:00:00", 1, title = "Nouveau")) +
                LibraryFixtures.page().events,
        )
        model.visit(heard = 7, playing = false)
        watch.cancel()
        assertEquals(calls + 1, service.firstCalls)
        assertEquals(listOf(103L, 102L, 101L, 100L), model.state.value.events.map { it.id })
        assertNull("the older page is not read twice", model.state.value.next)
        assertTrue("no skeleton under the reader", seen.none { it.screen is ScreenState.Loading || it.events.isEmpty() })
    }

    /** A title still playing is written when it ends: the next visit reads again. */
    @Test
    fun aTitleStillPlayingIsReadOnTheNextVisit() {
        val (model, service, _) = harness()
        model.visit(heard = 1, playing = true)
        val calls = service.firstCalls
        model.visit(heard = 1, playing = true)
        assertEquals(calls + 1, service.firstCalls)
    }

    /** More was heard than a page holds: the list starts again rather than hide a hole. */
    @Test
    fun aGapStartsTheListAgain() {
        val (model, service, _) = harness()
        model.visit(heard = 1, playing = false)
        service.first = LibraryFixtures.page(
            events = listOf(LibraryFixtures.event(300, "2026-11-18T10:00:00", 1, title = "Loin")),
            next = uniffi.nz_ffi.HistoryCursorData(before = "2026-11-18T10:00:00", beforeId = 300),
        )
        model.visit(heard = 90, playing = false)
        assertEquals(listOf(300L), model.state.value.events.map { it.id })
        assertEquals(300L, model.state.value.next?.beforeId)
    }

    /** A refusal keeps the page, and the next visit tries again. */
    @Test
    fun aRefusedRefreshKeepsThePage() {
        val (model, service, _) = harness()
        model.visit(heard = 1, playing = false)
        service.failFirst = IllegalStateException("Hors ligne")
        model.visit(heard = 2, playing = false)
        assertEquals(2, model.state.value.events.size)
        assertTrue(model.state.value.screen is ScreenState.Ready)
        val calls = service.firstCalls
        service.failFirst = null
        model.visit(heard = 2, playing = false)
        assertEquals(calls + 1, service.firstCalls)
    }

    /** « Charger plus » carries BOTH halves of the cursor and APPENDS. */
    @Test
    fun loadingMoreAppendsTheNextPage() {
        val (model, service, _) = harness()
        model.loadMore()

        assertEquals(1, service.moreCalls)
        assertEquals("2026-11-17T20:58:00", service.lastBefore.orEmpty())
        assertEquals(101L, service.lastBeforeId ?: -1L)
        assertEquals(3, model.state.value.events.size)
        assertNull("the last page ends the log", model.state.value.next)
        assertFalse(model.state.value.loading)
    }

    /** A page whose rows repeat is not shown twice (the id check). */
    @Test
    fun aPageThatRepeatsAnEventNeverShowsItTwice() {
        val service = FakeHistory(
            next = LibraryFixtures.page(events = listOf(LibraryFixtures.event(102, "2026-11-17T21:04:00", 1))),
        )
        val (model, _, _) = harness(service)
        model.loadMore()
        assertEquals("the duplicate was dropped", 2, model.state.value.events.size)
    }

    /** A filter is the server's `outcome`, and another filter starts again. */
    @Test
    fun aFilterAsksItsOwnOutcome() {
        val (model, service, _) = harness()
        model.setFilter(HistoryFilter.Skip)

        assertEquals("skip", service.lastOutcome.orEmpty())
        assertEquals("the new filter asks its own first page", 2, service.firstCalls)
        assertEquals(HistoryFilter.Skip, model.state.value.filter)
    }

    /**
     * Finding 9: a chip changed while « Charger plus » was in flight. The chip
     * cancels that read, and the cancellation was rethrown BEFORE `loading` was
     * reset — and `load()` did not reset it either — so every later
     * `loadMore()` returned at its guard: the button never loaded anything
     * again (measured on the old code: `loading = true` after the chip, and 1
     * later-page request in all; now `false`, and the second tap is request 2).
     */
    @Test
    fun aChipDuringLoadMoreLeavesLoadMoreWorking() {
        val service = FakeHistory()
        val (model, _, _) = harness(service)
        service.moreGate = CompletableDeferred()
        model.loadMore()
        assertTrue("the page is in flight", model.state.value.loading)
        assertEquals(1, service.moreCalls)

        model.setFilter(HistoryFilter.Skip)
        assertFalse("the chip's first page is not stuck behind the cancelled read", model.state.value.loading)
        assertEquals(HistoryFilter.Skip, model.state.value.filter)
        assertTrue("the new first page has a next page", model.state.value.next != null)

        service.moreGate = null
        model.loadMore()
        assertEquals("« Charger plus » asks again", 2, service.moreCalls)
        assertEquals("skip", service.lastOutcome.orEmpty())
        assertEquals(3, model.state.value.events.size)
        assertFalse(model.state.value.loading)
    }

    /** A later page that fails says WHY and offers its own retry. */
    @Test
    fun aFailedLaterPageNamesItsCauseAndRetries() {
        val service = FakeHistory()
        service.failMore = IllegalStateException("Hors ligne")
        val (model, _, _) = harness(service)

        model.loadMore()
        assertEquals("Hors ligne", model.state.value.moreError.orEmpty())
        assertEquals("what was read stays", 2, model.state.value.events.size)

        service.failMore = null
        model.retry()
        assertEquals(2, service.moreCalls)
        assertNull(model.state.value.moreError)
    }

    /** A first page that fails is the cause and « Réessayer », never a spinner. */
    @Test
    fun aFailedFirstPageIsTheCauseAndRetry() {
        val service = FakeHistory()
        service.failFirst = IllegalStateException("Hors ligne")
        service.cached = null
        val (model, _, _) = harness(service)

        val failure = model.state.value.failure
        assertTrue(failure != null)
        assertEquals("Hors ligne", failure!!.cause)

        service.failFirst = null
        model.retry()
        assertEquals(2, service.firstCalls)
        assertNull(model.state.value.failure)
    }

    /** An empty history is the empty state, not a card of zeros. */
    @Test
    fun anEmptyHistorySaysSo() {
        val service = FakeHistory(first = LibraryFixtures.emptyPage(), cached = null)
        val (model, _, _) = harness(service)
        assertTrue(model.state.value.events.isEmpty())
        assertTrue(model.state.value.emptyHistory)
    }

    /** A tap plays the title alone, then its radio (`playThenRadio`). */
    @Test
    fun aTapPlaysTheTitleThenItsRadio() {
        val (model, _, player) = harness()
        model.play(model.state.value.events.first())
        assertEquals(1, player.plays.size)
        assertEquals("radio", player.plays.single().second)
    }

    // -- the days (pure functions, a fixed today) ------------------------------

    @Test
    fun theDaysSayTodayYesterdayAndTheFrenchDate() {
        assertEquals("Aujourd'hui", dayLabel(LocalDate.of(2026, 11, 17), today))
        assertEquals("Hier", dayLabel(LocalDate.of(2026, 11, 16), today))
        assertEquals("Dimanche 15 novembre", dayLabel(LocalDate.of(2026, 11, 15), today))
        assertEquals(
            "capitalised, with the year when it is not this one: "
                .plus(dayLabel(LocalDate.of(2025, 3, 4), today)),
            "Mardi 4 mars 2025",
            dayLabel(LocalDate.of(2025, 3, 4), today),
        )
    }

    @Test
    fun aDayCountsItsOwnListensSkipsAndMinutes() {
        val events = listOf(
            LibraryFixtures.event(1, "2026-11-17T21:04:00", 1, listened = 187u),
            LibraryFixtures.event(2, "2026-11-17T20:58:00", -1, listened = 12u),
            LibraryFixtures.event(3, "2026-11-17T20:40:00", 0, listened = 61u),
            LibraryFixtures.event(4, "2026-11-16T09:12:00", 1, listened = 200u),
        )
        val days = groupByDay(events, zone, today)
        assertEquals(2, days.size)
        assertEquals("Aujourd'hui", days[0].label)
        assertEquals(1, days[0].listens)
        assertEquals(1, days[0].skips)
        assertEquals(260, days[0].seconds)
        assertEquals("1 écoute · 1 saut · 4 min", days[0].meta)
        assertEquals("Hier", days[1].label)
        assertEquals(1, days[1].listens)
    }

    @Test
    fun theRowsFlattenWithADayHeadingBeforeItsEvents() {
        val days = groupByDay(LibraryFixtures.page().events, zone, today)
        val rows = flattenDays(days)
        assertEquals(3, rows.size)
        assertTrue(rows[0] is HistoryRowView.Day)
        assertTrue(rows[1] is HistoryRowView.Event)
        assertEquals("d:2026-11-17", rows[0].key)
        assertEquals("e:102", rows[1].key)
    }

    @Test
    fun aRowsVerdictAndTimeAreTheSpas() {
        val listen = LibraryFixtures.event(1, "2026-11-17T21:04:00", 1, listened = 187u)
        val skip = LibraryFixtures.event(2, "2026-11-17T20:58:00", -1, listened = 12u)
        val partial = LibraryFixtures.event(3, "2026-11-17T20:40:00", 0, listened = 0u)

        assertEquals(HistoryVerdict.Listen, verdictOf(listen))
        assertEquals(HistoryVerdict.Skip, verdictOf(skip))
        assertEquals(HistoryVerdict.Partial, verdictOf(partial))
        assertEquals("Écouté", verdictOf(listen).label)
        assertEquals("21:04", whenOf(listen, zone))
        assertEquals("3:07 écoutés", listenedLine(listen))
        assertEquals("Pas écouté", listenedLine(partial))
    }

    @Test
    fun aTimeIsReadInTheDeviceZone() {
        val event: HistoryEventData = LibraryFixtures.event(9, "2026-11-17T21:04:00", 1)
        assertEquals(LocalDate.of(2026, 11, 17), dayOf(event, zone))
        assertEquals(LocalDate.of(2026, 11, 17), dayOf(event, ZoneId.of("UTC")))
        // A row that carries an offset is brought home before it is grouped.
        val zoned = event.copy(at = "2026-11-17T23:30:00Z")
        assertEquals(LocalDate.of(2026, 11, 18), dayOf(zoned, zone))
        assertNull(dayOf(event.copy(at = "pas une date"), zone))
    }
}
