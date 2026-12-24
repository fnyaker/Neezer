package fr.neezer.mobile.designsystem

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import fr.neezer.mobile.bridge.NzLikes
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import uniffi.nz_ffi.ListHandle
import uniffi.nz_ffi.TrackRow
import java.lang.ref.WeakReference

/**
 * Where a list's rows come from: `len()` and a page of at most [pageSize] rows.
 *
 * It is an interface of its own, not `ListHandle`, so the window's policy is
 * testable on the JVM against a fake 8 000-row source — the counts the MB1
 * acceptance asks for are counts of calls to [window], and a fake is what makes
 * that an assertion instead of a hope. [asRowSource] adapts the real handle.
 */
interface NzRowSource : NzPageSource<TrackRow> {
    /** Seconds of the rows after [index] (-1: of them all); 0 when the source cannot say. */
    fun secondsAfter(index: Int): Int = 0
}

/** The same two calls for a list whose rows are not tracks (the genre tree). */
interface NzPageSource<out T> {
    fun len(): Int

    fun window(start: Int, count: Int): List<T>
}

/**
 * The real `ListHandle` (a UniFFI object) as a source.
 *
 * The handle is CAPTURED in a local (`val handle = this`) and the object calls it
 * THROUGH that name. Written as `= object : NzRowSource { override fun len() =
 * len() }` — which is what this function used to be — every member resolves to
 * ITSELF, because the object's own `len`/`window` shadow the extension receiver:
 * the first screen that windowed a real handle died with `StackOverflowError`
 * (`ListWindowKt$asRowSource$1.len` in a loop, emulator-5680, MB6). That it
 * COMPILED at all was the tell: `len()` returned `Int` while `ListHandle.len()`
 * returns `UInt`, so a call to the handle could never have type-checked — the
 * resolution had to be the override. `RowSourceTest` on the device now holds it.
 */
fun ListHandle.asRowSource(): NzRowSource {
    val handle = this
    return object : NzRowSource {
        override fun len(): Int = handle.len().toInt()

        override fun window(start: Int, count: Int): List<TrackRow> = handle.window(
            start.coerceAtLeast(0).toUInt(),
            count.coerceAtLeast(0).toUInt(),
        )

        override fun secondsAfter(index: Int): Int =
            handle.secondsAfter(index).coerceAtMost(Int.MAX_VALUE.toUInt()).toInt()
    }
}

/**
 * The window of a long list: the rows a `LazyColumn` is showing, the page they
 * belong to, and nothing else.
 *
 * A page is [pageSize] rows (64, the FFI's `window` comfort zone). The policy is
 * the SPA's (`VirtualList`/`grow.js`: fetch as the viewport nears the edge, drop
 * what is far behind), restated for a list that can also be FLUNG:
 *
 *  * the viewport asks through [onVisible]; the pages covering it are loaded;
 *  * **a page the finger only crossed is never fetched.** A fling of 2 000 rows
 *    on an 8 000-row list moves the viewport ~33 rows a frame; chasing each
 *    page would be 31 `window()` calls for rows nobody read. So when the
 *    viewport JUMPED since the previous report (more than [jumpRows] rows), the
 *    window keeps what it has, and the page the fling lands on is fetched once,
 *    when the scroll settles (`scrolling = false`) — measured: **2** windows for
 *    a 2 000-row fling, against 31 for a chase (ListWindowTest holds the count,
 *    the acceptance's ceiling is 3);
 *  * one page AHEAD is preloaded once settled (the next screen paints from
 *    memory), and every page more than four pages away is dropped, so a
 *    4 000-row queue costs a few dozen rows of memory, not 4 000.
 *
 * [rows] is a snapshot map: a screen reads it in composition and recomposes when
 * a page lands. A page that is not loaded yet draws a skeleton — never a blank
 * row (`Skeleton`), and never a request for a row nobody looked at.
 */
open class PageWindow<T : Any>(
    private val source: NzPageSource<T>,
    val pageSize: Int = 64,
) {
    init {
        require(pageSize > 0) { "pageSize must be positive" }
    }

    /** The list's length as the source last reported it. */
    val len: Int = source.len()

    /** Rows by absolute index. Missing = not loaded yet. */
    val rows = mutableStateMapOf<Int, T>()

    /** Pages in memory, for a test and for `dropped` bookkeeping. */
    val loadedPages = mutableStateMapOf<Int, Unit>()

    /** How many `window()` calls this window has made — the acceptance's count. */
    var requests: Int = 0
        private set

    /** How many `window()` CALLS the acceptance allows for one fling. */
    val requestsForFling: Int get() = requests

    /** How many `window()` calls [refreshLoaded] made (kept apart from [requests]). */
    var refreshes: Int = 0
        private set

    private var previousFirst: Int? = null

    /**
     * The row in a person's hand, -1 for none: its page stays however far the
     * list goes. Dropped, the row turned into a skeleton under another key and
     * took the finger's gesture with it.
     */
    internal var held: Int = -1

    /** True from the first jumped report until the viewport lands again. */
    private var flying = false

    /** The row at [index], or `null` while its page is not loaded. */
    fun rowAt(index: Int): T? = rows[index]

    /**
     * Report the viewport: rows [first] … [last] are on screen, and whether the
     * list is [scrolling]. A caller passes `scrolling = listState.isScrollInProgress`.
     */
    fun onVisible(first: Int, last: Int, scrolling: Boolean) {
        if (len <= 0) return
        val from = pageOf(first)
        val to = pageOf(last)
        val previous = previousFirst
        previousFirst = first
        val firstReport = previous == null
        val jumped = previous != null && kotlin.math.abs(first - previous) > jumpRows

        if (scrolling && jumped) {
            // Flying: keep the pages we have, drop what fell far behind, and do
            // not fetch a page the finger only crossed.
            flying = true
            evictAround(from)
            return
        }
        for (page in from..to) load(page)
        if (flying) {
            // The landing after a fling: the page under the viewport, nothing
            // else. The page ahead is preloaded by the next report, once the
            // list is really being read.
            flying = false
            evictAround(from)
            return
        }
        // One page ahead, so the next screen paints from memory — but only once
        // the list has really been READ (a second report): the page that opens a
        // screen is the one under the viewport, and a list whose first report
        // preloaded would pay for a page nobody scrolled to. Measured: this is
        // what keeps a 2 000-row fling at 3 window() calls instead of 4.
        if (!scrolling && !firstReport) load(to + 1)
        if (!scrolling) evictAround(from)
    }

    /**
     * The pages of rows [first] … [last], read before the first frame. Not a
     * viewport report: the first [onVisible] still opens the screen's policy.
     */
    fun prime(first: Int, last: Int) {
        if (len <= 0) return
        for (page in pageOf(first.coerceAtMost(len - 1))..pageOf(last.coerceAtMost(len - 1))) load(page)
    }

    /** Rows a viewport may move in one report before it counts as a jump (a fling). */
    val jumpRows: Int get() = pageSize / 8

    private fun pageOf(index: Int): Int = (index.coerceAtLeast(0)) / pageSize

    private fun load(page: Int) {
        if (page < 0 || page >= pageCount) return
        if (loadedPages.containsKey(page)) return
        val start = page * pageSize
        val count = minOf(pageSize, len - start)
        if (count <= 0) return
        val page0 = source.window(start, count)
        requests += 1
        page0.forEachIndexed { offset, row -> rows[start + offset] = row }
        loadedPages[page] = Unit
    }

    /**
     * Re-reads the pages this window HOLDS (never one it does not): Rust patched
     * its rows in place (a download landed or went, `NzListRows.changed`), and
     * a page already painted would otherwise keep its old copy until scrolled
     * away. Only rows that differ are written, so a row that did not move does
     * not recompose. Answers how many `window()` calls it made — one per page
     * in memory (two on an open screen), no network: the rows are Rust's.
     */
    fun refreshLoaded(): Int {
        var calls = 0
        for (page in loadedPages.keys.sorted()) {
            val start = page * pageSize
            val count = minOf(pageSize, len - start)
            if (count <= 0) continue
            val fresh = source.window(start, count)
            calls += 1
            refreshes += 1
            fresh.forEachIndexed { offset, row ->
                val index = start + offset
                if (rows[index] != row) rows[index] = row
            }
        }
        return calls
    }

    private fun evictAround(page: Int) {
        val keep = (page - KeepPages)..(page + KeepPages)
        val drop = loadedPages.keys.filter { it !in keep && (held < 0 || it != pageOf(held)) }
        for (p in drop) {
            loadedPages.remove(p)
            val start = p * pageSize
            for (i in start until minOf(start + pageSize, len)) rows.remove(i)
        }
    }

    private val pageCount: Int get() = (len + pageSize - 1) / pageSize

    private companion object {
        const val KeepPages = ListWindow.KeepPages
    }
}

/** The [PageWindow] of a track list, told when Rust patches its rows ([NzListRows]). */
class ListWindow(source: NzRowSource, pageSize: Int = 64) : PageWindow<TrackRow>(source, pageSize) {
    init {
        NzListRows.register(this)
    }

    // Counted once per change of the rows in memory, not once per row.
    private val keys by derivedStateOf {
        val loaded = rows.entries.sortedBy { it.key }
        loaded.map { it.key }.zip(nzUniqueKeys(loaded) { it.value.key }).toMap()
    }

    internal fun keyAt(index: Int): String? = keys[index]

    companion object {
        /** Pages kept on each side of the viewport: "dropped beyond 4 pages away". */
        const val KeepPages = 4
    }
}

/**
 * A row's `LazyColumn` key: THE key of every windowed list of titles.
 *
 * The title's own key, so a row keeps its item when one above it goes (keyed by
 * its index, every row below was rebuilt and `animateItem` had nothing to move);
 * then its rank among the same titles, because a list may hold a title twice and
 * Compose throws on two equal keys (« Key … was already used »: the downloaded
 * titles crashed on it). The rank is counted over the LOADED rows, so it costs no
 * request; a page that is not loaded draws a skeleton under a key of its own.
 * `checkListKeys` (the root build file) refuses a list keyed by the title alone.
 */
fun ListWindow.itemKey(index: Int): String = keyAt(index) ?: "skeleton:$index"

/**
 * The window a `LazyColumn` over a `ListHandle` reads.
 *
 * ```kotlin
 * val window = rememberListWindow(handle)
 * val state = rememberLazyListState()
 * LaunchedEffect(state) {
 *     snapshotFlow { state.firstVisibleItemIndex to state.isScrollInProgress }
 *         .collect { (first, scrolling) ->
 *             window.onVisible(first, first + VisibleRows, scrolling)
 *         }
 * }
 * LazyColumn(state = state) { items(window.len) { i -> Row(window.rowAt(i)) } }
 * ```
 */
@Composable
fun rememberListWindow(handle: ListHandle, pageSize: Int = 64): ListWindow {
    val source = remember(handle) { handle.asRowSource() }
    return remember(source, pageSize) { ListWindow(source, pageSize) }
}

/**
 * The place of a list that is not [ready] yet. A lazy list clamps the place it
 * restores to the rows it has: laid out over a skeleton, « Retour » lost it. The
 * skeleton gets a state of its own, and the kept one waits for the rows.
 *
 * @param tab the list shown, on a page that has several: another one starts at its
 *   top, before its first layout. The page coming back on the same one does not.
 */
@Composable
fun rememberNzListPlace(ready: Boolean, tab: String = ""): LazyListState {
    val kept = rememberLazyListState()
    val waiting = remember { LazyListState() }
    var shown by rememberSaveable { mutableStateOf(tab) }
    SideEffect {
        if (shown == tab) return@SideEffect
        shown = tab
        kept.requestScrollToItem(0)
        waiting.requestScrollToItem(0)
    }
    return if (ready) kept else waiting
}

/**
 * A new [window] over the list [state] already shows holds the visible page from
 * its FIRST frame.
 *
 * A removal answers a new handle, so a new, empty window: filled by an effect, it
 * drew one frame of « pending » rows, every key changed, and the whole list
 * blinked instead of the rows below moving up (`animateItem`). Call it before the
 * `LazyColumn`; [offset] is how many items sit above the window's first row. The
 * page read here is the one the first [ListWindow.onVisible] would have read.
 */
@Composable
fun NzPrimeWindow(window: PageWindow<*>, state: LazyListState, offset: Int = 0, rows: Int = 12) {
    remember(window) {
        // Unobserved: a scroll must not recompose the caller.
        val first = Snapshot.withoutReadObservation { state.firstVisibleItemIndex - offset }.coerceAtLeast(0)
        window.prime(first, first + rows)
        window
    }
}

/**
 * The windows on screen, told when Rust patched rows in place.
 *
 * `nz-core` patches every open list itself (`lists::Registry::set_downloaded`:
 * a title that landed on the device says « disponible hors-ligne » in each list
 * that shows it), but a [ListWindow] keeps the pages it already fetched, so a
 * row on screen would keep its old copy. [changed] makes every live window
 * re-read the pages it holds — the hearts have `NzLikes`; this is the same
 * nudge for flags Rust owns, and it reaches every window however it was built
 * (`rememberListWindow`, a feature's own `ListWindow(source)`), because a
 * window registers itself.
 *
 * WEAK references: a screen that dropped its window is not kept alive here.
 */
object NzListRows {
    private val windows = ArrayList<WeakReference<ListWindow>>()

    internal fun register(window: ListWindow) {
        synchronized(windows) {
            windows.removeAll { it.get() == null }
            windows += WeakReference(window)
        }
    }

    /**
     * Rows changed in Rust: every live window re-reads its pages. Call it on the
     * MAIN thread (it writes Compose state and reads the handles, as a scroll
     * does). Answers how many `window()` calls it cost, for a test's count.
     */
    fun changed(): Int {
        val live = synchronized(windows) {
            windows.removeAll { it.get() == null }
            windows.mapNotNull { it.get() }
        }
        // One window whose handle is gone (a destroyed UniFFI object) must not
        // stop the others: its rows stay as they were, which is what a scroll
        // would have shown too.
        return live.sumOf { window -> runCatching { window.refreshLoaded() }.getOrDefault(0) }
    }

    /**
     * The core's « these rows changed » ([NzLikes.version]): a heart, or a title
     * the server just said is gone while a list shows it. Once per process,
     * on a [scope] of the main thread.
     */
    fun follow(scope: CoroutineScope): Job = scope.launch {
        NzLikes.version.drop(1).collect { changed() }
    }

    /** How many windows are still alive (a test's count). */
    fun live(): Int = synchronized(windows) {
        windows.removeAll { it.get() == null }
        windows.size
    }
}
