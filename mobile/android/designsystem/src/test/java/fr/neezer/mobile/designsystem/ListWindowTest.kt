package fr.neezer.mobile.designsystem

import fr.neezer.mobile.bridge.NzLikes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import uniffi.nz_ffi.TrackRow

/**
 * `rememberListWindow`'s policy, counted.
 *
 * The acceptance is a NUMBER: **at most 3 `window()` calls for a fling of 2 000
 * rows on an 8 000-row list**. So the source below counts its own calls, and the
 * fling is replayed the way `LazyListState` reports it during a real fling: one
 * viewport report per frame, ~33 rows apart, `scrolling = true`, until it lands.
 *
 * Why the cap matters: chasing the viewport's page at 60 fps across 2 000 rows is
 * 31 calls, i.e. 31 × 64 rows of a 4 000-row queue crossing the FFI for rows the
 * person flew past. `ListWindow` answers 2.
 */
class ListWindowTest {

    private class FakeSource(private val rows: Int) : NzRowSource {
        var calls = 0
            private set
        val starts = mutableListOf<Int>()

        override fun len(): Int = rows

        override fun window(start: Int, count: Int): List<TrackRow> {
            calls += 1
            starts += start
            return (start until minOf(start + count, rows)).map { nzDemoRow(it) }
        }
    }

    private val pageSize = 64

    /** 8 000 rows: the SPA's own worst case (`tools/perf_api.py`'s library). */
    private val libraryRows = 8_000

    @Test
    fun aFlingOf2000RowsAsksThreeWindowsAtMost() {
        val source = FakeSource(libraryRows)
        val window = ListWindow(source, pageSize)

        // The screen opens on row 0: the page under the viewport.
        window.onVisible(first = 0, last = 9, scrolling = false)
        assertEquals("an open list loads the page under the viewport", 1, source.calls)

        // The fling: 60 frames of ~33 rows — the shape of a real fling on a
        // 8 000-row list (2 000 rows in about a second).
        var first = 0
        repeat(60) {
            first += 33
            window.onVisible(first = first, last = first + 9, scrolling = true)
        }
        assertEquals("a flying viewport must not chase the pages it crosses", 1, source.calls)

        // It lands at row 1 980 and the finger lifts.
        window.onVisible(first = first, last = first + 9, scrolling = false)
        val forTheFling = source.calls

        // MEASURED: 1 page on open + the 2 the landed viewport covers (it
        // straddles rows 1 980–1 989, pages 30 and 31) = 3, against 31 for a
        // per-frame chase. The acceptance's ceiling is 3.
        assertEquals(3, forTheFling)
        assertTrue("the acceptance's cap", forTheFling <= 3)

        // Only the landing pages are in memory: everything crossed is dropped.
        assertEquals(setOf(30, 31), window.loadedPages.keys.toSet())
        assertNotNull("the landed page is there", window.rowAt(first))
        assertNotNull("and the rest of the landed viewport", window.rowAt(first + 9))
        assertNull("a crossed page was dropped", window.rowAt(10))

        // The next settled report preloads the page ahead, so the following
        // screen paints from memory.
        val before = source.calls
        window.onVisible(first = first, last = first + 9, scrolling = false)
        assertEquals(1, source.calls - before)
        assertTrue(window.loadedPages.keys.contains(32))
    }

    @Test
    fun aSlowScrollLoadsEveryPageOnce() {
        val source = FakeSource(libraryRows)
        val window = ListWindow(source, pageSize)
        window.onVisible(0, 9, scrolling = false)

        // A finger dragging: ~4 rows a frame, the list is being READ.
        var first = 0
        while (first < 1_200) {
            first += 4
            window.onVisible(first, first + 9, scrolling = true)
        }
        // Pages 0 … 18 are behind or under the viewport; each was fetched once.
        val expected = (0..(first + 9) / pageSize).toSet()
        assertTrue(
            "every page under the viewport is loaded: expected $expected, got ${window.loadedPages.keys}",
            window.loadedPages.keys.containsAll(expected),
        )
        assertEquals(
            "no page is fetched twice (${source.starts})",
            source.starts.size,
            source.starts.distinct().size,
        )
        assertNotNull(window.rowAt(first))
    }

    @Test
    fun memoryIsBoundedByTheKeepRadius() {
        val source = FakeSource(libraryRows)
        val window = ListWindow(source, pageSize)
        window.onVisible(0, 9, scrolling = false)
        // Jump 20 pages away (a search result, a "go to album").
        window.onVisible(20 * pageSize, 20 * pageSize + 9, scrolling = false)
        assertTrue(
            "pages beyond ${ListWindow.KeepPages} away are dropped, got ${window.loadedPages.keys}",
            window.loadedPages.keys.all { kotlin.math.abs(it - 20) <= ListWindow.KeepPages + 1 },
        )
        assertTrue("a 8 000-row list keeps a handful of rows", window.rows.size <= 9 * pageSize)
    }

    @Test
    fun anEmptyListAsksNothing() {
        val source = FakeSource(0)
        val window = ListWindow(source, pageSize)
        window.onVisible(0, 0, scrolling = false)
        assertEquals(0, source.calls)
        assertEquals(0, window.len)
    }

    @Test
    fun theLastPageIsShort() {
        val source = FakeSource(130)
        val window = ListWindow(source, pageSize)
        // The viewport straddles the last two pages: 64 rows of page 1 and the
        // 2 rows page 2 still has.
        window.onVisible(120, 129, scrolling = false)
        assertEquals(130, window.len)
        assertEquals(66, window.rows.size)
        assertNotNull(window.rowAt(129))
        assertNull("past the end", window.rowAt(130))
    }

    /** A source whose rows Rust patches in place: `kept` is the device's set. */
    private class KeptSource(private val rows: Int) : NzRowSource {
        val kept = mutableSetOf<Int>()
        override fun len(): Int = rows
        override fun window(start: Int, count: Int): List<TrackRow> =
            (start until minOf(start + count, rows)).map { nzDemoRow(it).copy(downloaded = it in kept) }
    }

    /**
     * Fix 7 of the 2026-12-03 audit: a download landed, Rust patched the open
     * list, and the row ON SCREEN must say « disponible hors-ligne » without a
     * scroll. `NzListRows.changed()` re-reads the pages a window holds — 2
     * `window()` calls for the 2 pages in memory, none for the 123 others of an
     * 8 000-row list — and writes only the row that moved (row 0 keeps its very
     * instance, so it does not recompose). Old code: the row stays `false`.
     */
    @Test
    fun aRowPatchedInRustRepaintsTheOpenWindow() {
        val source = KeptSource(libraryRows)
        val window = ListWindow(source, pageSize)
        window.onVisible(first = 0, last = 9, scrolling = false)
        window.onVisible(first = 1, last = 10, scrolling = false) // read: page 1 preloaded
        assertEquals(2, window.loadedPages.size)
        val untouched = window.rowAt(0)
        assertEquals(false, window.rowAt(3)?.downloaded)

        source.kept += 3
        NzListRows.changed()

        assertEquals("the row on screen says it at once", true, window.rowAt(3)?.downloaded)
        assertEquals("one window() per page in memory", 2, window.refreshes)
        assertEquals("a nudge is not a scroll: the fling counts stay", 2, window.requests)
        assertTrue("a row that did not move is not rewritten", untouched === window.rowAt(0))
        assertTrue("the window is registered", NzListRows.live() >= 1)
    }

    /** A title the server says is gone (or a heart) in a list on screen: the core announces, the row follows. */
    @Test
    fun aRowTheCoreAnnouncesRepaintsTheOpenWindow() {
        val source = KeptSource(libraryRows)
        val window = ListWindow(source, pageSize)
        window.onVisible(first = 0, last = 9, scrolling = false)
        val following = NzListRows.follow(CoroutineScope(Dispatchers.Unconfined))
        assertEquals("following costs nothing", 0, window.refreshes)

        source.kept += 3
        NzLikes.announced(listOf("deezer:3"))
        following.cancel()

        assertEquals(true, window.rowAt(3)?.downloaded)
        assertEquals("one window() per page in memory", 1, window.refreshes)
    }
}
