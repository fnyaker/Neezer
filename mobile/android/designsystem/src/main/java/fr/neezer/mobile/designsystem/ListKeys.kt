package fr.neezer.mobile.designsystem

import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridItemScope
import androidx.compose.foundation.lazy.grid.LazyGridItemSpanScope
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.runtime.Composable

/**
 * The keys of a lazy list's rows, each one once.
 *
 * Compose throws (« Key … was already used ») and the app closes when two rows on
 * screen share a key, and a row's own identity can come twice: a title twice in a
 * tracklist, a page read before a sort and the next one after it. The first row
 * keeps its key, a repeat is numbered, so nothing is hidden and a removal still
 * moves the rows below. A windowed list asks [itemKey], which numbers with this too;
 * `checkListKeys` (the root build file) keeps every list on them.
 */
fun <T> nzUniqueKeys(rows: Iterable<T>, key: (T) -> Any): List<String> {
    val taken = HashSet<String>()
    val counts = HashMap<String, Int>()
    return rows.map { row ->
        val own = key(row).toString()
        var unique = own
        while (!taken.add(unique)) {
            val rank = (counts[own] ?: 0) + 1
            counts[own] = rank
            unique = "$own#$rank"
        }
        unique
    }
}

/** `items(rows, key)` whose keys cannot repeat ([nzUniqueKeys]). */
fun <T> LazyListScope.nzItems(
    rows: List<T>,
    key: (T) -> Any,
    content: @Composable LazyItemScope.(T) -> Unit,
) {
    val keys = nzUniqueKeys(rows, key)
    items(rows.size, key = { index -> keys[index] }) { index -> content(rows[index]) }
}

/** The same for a grid; [span] when some of its rows take more than one column. */
fun <T> LazyGridScope.nzItems(
    rows: List<T>,
    key: (T) -> Any,
    span: (LazyGridItemSpanScope.(T) -> GridItemSpan)? = null,
    content: @Composable LazyGridItemScope.(T) -> Unit,
) {
    val keys = nzUniqueKeys(rows, key)
    val spans: (LazyGridItemSpanScope.(Int) -> GridItemSpan)? = span?.let { of ->
        val at: LazyGridItemSpanScope.(Int) -> GridItemSpan = { index -> of(this, rows[index]) }
        at
    }
    items(
        rows.size,
        key = { index -> keys[index] },
        span = spans,
    ) { index -> content(rows[index]) }
}
