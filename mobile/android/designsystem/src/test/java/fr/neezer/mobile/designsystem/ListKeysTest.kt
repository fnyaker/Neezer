package fr.neezer.mobile.designsystem

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import uniffi.nz_ffi.TrackRow

/**
 * What a list of titles really receives: nothing, one title, more than a page,
 * 4 000 of them; the same title several times, a title with no key at all, and
 * none of the fields a row can do without. A real `LazyColumn` scrolled from end
 * to end: two equal keys throw inside its layout, and nowhere else.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class ListKeysTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private var size by mutableIntStateOf(0)

    /** One row in three repeats its neighbour, one in ten has an empty key. */
    private fun row(index: Int): TrackRow = nzDemoRow(index).copy(
        key = if (index % 10 == 9) "" else "row:${index / 3}",
        title = "Ligne $index",
        albumId = null,
        cover = null,
        artists = "",
        album = "",
    )

    private fun source(count: Int) = object : NzRowSource {
        override fun len(): Int = count

        override fun window(start: Int, count: Int): List<TrackRow> =
            (start until minOf(start + count, len())).map(::row)
    }

    @Test
    fun everyLengthScrollsToItsEndWithTheSameTitleTwice() {
        lateinit var list: LazyListState
        rule.setContent {
            key(size) {
                val window = remember { ListWindow(source(size)) }
                list = remember { LazyListState() }
                LaunchedEffect(Unit) {
                    snapshotFlow { list.layoutInfo.visibleItemsInfo.map { it.index } }.collect { shown ->
                        if (shown.isNotEmpty()) window.onVisible(shown.first(), shown.last(), scrolling = false)
                    }
                }
                LazyColumn(state = list, modifier = Modifier.fillMaxSize()) {
                    items(window.len, key = { index -> window.itemKey(index) }) { index ->
                        BasicText(window.rowAt(index)?.title ?: "…")
                    }
                }
            }
        }
        for (count in listOf(0, 1, 85, 4_000)) {
            rule.runOnIdle { size = count }
            rule.waitForIdle()
            assertEquals(count, list.layoutInfo.totalItemsCount)
            for (at in listOf(count / 2, count - 1, 0).filter { it in 0 until count }) {
                rule.runOnIdle { list.requestScrollToItem(at) }
                rule.waitForIdle()
                rule.onAllNodesWithText("Ligne $at").assertCountEquals(1)
            }
        }
    }

    @Test
    fun aTitleKeepsItsKeyWhenTheOneAboveGoes() {
        val rows = listOf("a", "b", "c", "b").mapIndexed { index, id -> nzDemoRow(index).copy(key = id) }
        fun keys(of: List<TrackRow>): List<String> {
            val window = ListWindow(object : NzRowSource {
                override fun len(): Int = of.size
                override fun window(start: Int, count: Int) = of.drop(start).take(count)
            })
            val before = window.itemKey(0)
            window.onVisible(0, of.size - 1, scrolling = false)
            assertNotEquals("a row that is not loaded is not the title", before, window.itemKey(0))
            return of.indices.map(window::itemKey)
        }
        assertEquals(listOf("a", "b", "c", "b#1"), keys(rows))
        assertEquals(listOf("b", "c", "b#1"), keys(rows.drop(1)))
    }

    /**
     * The lists that are not windowed (the picker's rows, similar titles, the
     * genres' releases, the shows, the styles) all go through `nzItems`: twice the
     * same row, twice no key at all, and a key that looks like a numbered one.
     */
    @Test
    fun aListAndAGridDrawEveryRowOfAnAnswerThatRepeatsItself() {
        val rows = listOf("a", "b", "a", "", "a#1", "", "a").mapIndexed { index, key -> key to "Ligne $index" }
        lateinit var column: LazyListState
        lateinit var grid: LazyGridState
        rule.setContent {
            column = rememberLazyListState()
            grid = rememberLazyGridState()
            Column(Modifier.fillMaxSize()) {
                LazyColumn(Modifier.weight(1f), state = column) {
                    nzItems(rows, key = { it.first }) { BasicText(it.second) }
                }
                LazyVerticalGrid(GridCells.Fixed(2), Modifier.weight(1f), state = grid) {
                    nzItems(rows, key = { it.first }) { BasicText(it.second) }
                }
            }
        }
        rule.waitForIdle()
        // Read from the layouts themselves: two equal keys throw in there.
        val expected = listOf("a", "b", "a#1", "", "a#1#1", "#1", "a#2")
        assertEquals(expected, column.layoutInfo.visibleItemsInfo.map { it.key })
        assertEquals(expected, grid.layoutInfo.visibleItemsInfo.map { it.key })
        rows.forEach { (_, text) -> rule.onAllNodesWithText(text).assertCountEquals(2) }
    }
}
