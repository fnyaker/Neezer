package fr.neezer.mobile.designsystem

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.RowScope
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.click
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.performTouchInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import uniffi.nz_ffi.MenuPerson
import uniffi.nz_ffi.TrackRow

/**
 * `ArtistLine.svelte` on the phone: each credited name of a row is a target of
 * its own, and the rest of the row keeps its own gestures.
 *
 *  * which range of « Alpha feat. Beta » is which artist (pure, the line is the
 *    server's and is searched, never rebuilt);
 *  * a tap on a name opens THAT artist and does not play the row;
 *  * a long press on a name is the artist's menu, not the row's;
 *  * a tap and a long press anywhere else are still the row's (play, menu);
 *  * without the shell's door the line is plain text and the row is whole.
 *
 * Counted, not timed: each assertion is the list of calls a gesture made. The
 * text nodes are read UNMERGED: a clickable row merges its children, and the
 * merged node's bounds are the whole row's.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class ArtistLineTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val alpha = MenuPerson(id = "27", name = "Alpha")
    private val beta = MenuPerson(id = "75", name = "Beta")

    private val calls = mutableListOf<String>()

    private val doors = NzTrackDoors(
        openArtist = { calls += "artist:${it.id}" },
        artistMenu = { calls += "artist-menu:${it.id}" },
    )

    private fun row(line: String, people: List<MenuPerson>): TrackRow =
        nzDemoRow(1).copy(title = "Ouverture", artists = line, artistRefs = people)

    private fun render(row: TrackRow, withDoors: Boolean = true, trailing: (@androidx.compose.runtime.Composable RowScope.() -> Unit)? = null) {
        rule.setContent {
            NzTheme(motion = NzMotionLevel.Off) {
                CompositionLocalProvider(LocalNzTrackDoors provides if (withDoors) doors else null) {
                    TrackRowView(
                        row = row,
                        playing = false,
                        onClick = { calls += "play" },
                        onMore = { calls += "menu" },
                        onSwipeQueue = { calls += "queue" },
                        trailing = trailing,
                    )
                }
            }
        }
        rule.waitForIdle()
    }

    @Test
    @org.robolectric.annotation.GraphicsMode(org.robolectric.annotation.GraphicsMode.Mode.NATIVE)
    fun zzNativeLongPress() {
        render(row("Alpha", listOf(alpha)))
        rule.onNodeWithText("Alpha", useUnmergedTree = true).performTouchInput { longClick(center) }
        rule.waitForIdle()
        assertEquals(listOf("artist-menu:27"), calls)
    }

    @Test
    fun zzDiagnostic() {
        render(row("Alpha, Beta", listOf(alpha, beta)))
        val text = rule.onNodeWithText("Alpha, Beta", useUnmergedTree = true).fetchSemanticsNode()
        val all = rule.onRoot(useUnmergedTree = true).fetchSemanticsNode()
        val sb = StringBuilder()
        fun dump(n: androidx.compose.ui.semantics.SemanticsNode, depth: Int) {
            sb.append("\nDIAG " + "  ".repeat(depth) + n.id + " " + n.boundsInRoot + " " + n.config.toString().take(300))
            n.children.forEach { dump(it, depth + 1) }
        }
        dump(all, 0)
        sb.append("\nDIAG text bounds=" + text.boundsInRoot + " actions=" + text.config.getOrNull(androidx.compose.ui.semantics.SemanticsActions.CustomActions)?.map { it.label })
        org.junit.Assert.fail(sb.toString())
    }

    // -- the ranges ------------------------------------------------------------

    @Test
    fun eachCreditedNameIsItsOwnRangeOfTheServersLine() {
        val spans = nzArtistSpans("Alpha feat. Beta", listOf(alpha, beta))
        assertEquals(listOf(0 to 5, 12 to 16), spans.map { it.start to it.end })
        assertEquals(listOf("27", "75"), spans.map { it.person.id })
    }

    @Test
    fun aNameIsMatchedOnWordsAndInAnyOrder() {
        val ali = MenuPerson(id = "1", name = "Ali")
        // « Ali » is not the start of « Alicia »: the second word is.
        assertEquals(listOf(8 to 11), nzArtistSpans("Alicia, Ali", listOf(ali)).map { it.start to it.end })
        // The guest named first in the line still links, and case does not matter.
        val spans = nzArtistSpans("BETA & alpha", listOf(alpha, beta))
        assertEquals(listOf("75", "27"), spans.map { it.person.id })
        // A credit the line does not spell is no target; an id-less one neither.
        assertTrue(nzArtistSpans("Gamma", listOf(alpha)).isEmpty())
        assertTrue(nzArtistSpans("Alpha", listOf(MenuPerson(id = "", name = "Alpha"))).isEmpty())
    }

    // -- the gestures ------------------------------------------------------------

    @Test
    fun aTapOnTheSecondNameOpensThatArtistAndPlaysNothing() {
        render(row("Alpha, Beta", listOf(alpha, beta)))
        rule.onNodeWithText("Alpha, Beta", useUnmergedTree = true).performTouchInput { click(Offset(right - 3f, centerY)) }
        rule.waitForIdle()
        assertEquals(listOf("artist:75"), calls)
        calls.clear()
        rule.onNodeWithText("Alpha, Beta", useUnmergedTree = true).performTouchInput { click(Offset(3f, centerY)) }
        rule.waitForIdle()
        assertEquals(listOf("artist:27"), calls)
    }

    @Test
    fun aLongPressOnANameIsTheArtistsMenuNotTheRows() {
        render(row("Alpha", listOf(alpha)))
        rule.onNodeWithText("Alpha", useUnmergedTree = true).performTouchInput { longClick(center) }
        rule.waitForIdle()
        assertEquals(listOf("artist-menu:27"), calls)
    }

    @Test
    fun theRestOfTheRowKeepsItsTapAndItsLongPress() {
        // The phone row (heart and « + » in their own cell): the menu is the
        // long press, and a tap on the title plays.
        render(row("Alpha", listOf(alpha))) {}
        rule.onNodeWithText("Ouverture", useUnmergedTree = true).performTouchInput { click(center) }
        rule.waitForIdle()
        assertEquals(listOf("play"), calls)
        calls.clear()
        rule.onNodeWithText("Ouverture", useUnmergedTree = true).performTouchInput { longClick(center) }
        rule.waitForIdle()
        assertEquals(listOf("menu"), calls)
    }

    @Test
    fun aRowWithItsMoreButtonAlsoOpensItsMenuOnALongPress() {
        // `TrackRow.svelte`: « right-click or long-press anywhere on it opens its
        // menu » — the ⋯ is a second door, not the only one.
        render(row("Alpha", listOf(alpha)))
        rule.onNodeWithText("Ouverture", useUnmergedTree = true).performTouchInput { longClick(center) }
        rule.waitForIdle()
        assertEquals(listOf("menu"), calls)
    }

    @Test
    fun withoutTheShellsDoorTheLineIsPlainAndTheRowWhole() {
        render(row("Alpha", listOf(alpha)), withDoors = false)
        rule.onNodeWithText("Alpha", useUnmergedTree = true).performTouchInput { click(center) }
        rule.waitForIdle()
        assertEquals(listOf("play"), calls)
    }
}
