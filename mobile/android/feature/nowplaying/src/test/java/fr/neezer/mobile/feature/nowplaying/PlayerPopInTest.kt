package fr.neezer.mobile.feature.nowplaying

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.unit.DpRect
import fr.neezer.mobile.bridge.NzNavigator
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzTheme
import fr.neezer.mobile.designsystem.NzThemeKind
import fr.neezer.mobile.designsystem.Sillon
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import kotlin.math.abs

/**
 * What lands a moment after the player opens must not move what is already there
 * (M16: « nothing that appears on its own animates into place by moving the
 * layout »). Two late arrivals the person saw:
 *
 *  * **the sung line** over the sleeve: it was an `if`, so the first line pushed
 *    up to two lines of text above the cover, and the cover — 48 % of the room
 *    LEFT under it — shrank, the whole centred block jumping with it;
 *  * **the genre** under « EN LECTURE »: the second line of the header's centre
 *    pushed the label up by half a line.
 *
 * Each case composes the same surface before and after the arrival and compares
 * the layout bounds of what was already on screen. Robolectric 360 dp, no clock.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class PlayerPopInTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val navigator = object : NzNavigator {
        override fun go(link: uniffi.nz_ffi.AppLink) = Unit
        override fun back() = Unit
        override fun openPlayer() = Unit
        override fun openQueue() = Unit
    }

    private fun model(): NowPlayingModel {
        val model = NowPlayingModel(
            player = FakePlayerPort(snapshot = FakePlayerPort.snapshot(state = uniffi.nz_ffi.PlayState.PAUSED)),
            service = FakeService(),
            scope = CoroutineScope(Dispatchers.Unconfined),
            io = Dispatchers.Unconfined,
        )
        model.refresh()
        return model
    }

    /** The sleeve in the middle of the strip (its neighbours peek on each side). */
    private fun centreSleeve(): DpRect {
        val all = rule.onAllNodesWithTag("player-cover-slot")
        val count = all.fetchSemanticsNodes().size
        return (0 until count).map { all[it].getUnclippedBoundsInRoot() }
            .minBy { abs((it.left + it.right).value / 2f - 180f) }
    }

    private fun near(a: DpRect, b: DpRect) =
        abs(a.top.value - b.top.value) < 0.5f && abs(a.bottom.value - b.bottom.value) < 0.5f

    @Test
    fun theSleeveDoesNotMoveWhenTheFirstSungLineLands() {
        val model = model()
        val lyrics = LyricsModel(
            service = FakeService(cachedLyrics = FakeService.lyrics()),
            scope = CoroutineScope(Dispatchers.Unconfined),
            io = Dispatchers.Unconfined,
        )
        lyrics.open("9001", "Fauve", "Le chant des sirènes")
        var withWords by mutableStateOf<LyricsModel?>(null)
        val playing = model.state.value
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Off) {
                Box(Modifier.fillMaxSize().background(Sillon.colors.bg)) {
                    PlayerSurface(
                        state = playing,
                        model = model,
                        nav = navigator,
                        lyrics = withWords,
                        about = null,
                        onClose = {},
                        liveReads = false,
                    )
                }
            }
        }
        rule.waitForIdle()
        val before = centreSleeve()
        val lyricBox = rule.onNodeWithTag(CUR_LYRIC_TAG).getUnclippedBoundsInRoot()

        lyrics.onPosition(25.0)
        assertTrue("the fixture sings a line at 25 s", !lyrics.state.value.activeText.isNullOrBlank())
        withWords = lyrics
        rule.waitForIdle()
        val after = centreSleeve()
        val lyricBoxAfter = rule.onNodeWithTag(CUR_LYRIC_TAG).getUnclippedBoundsInRoot()

        assertTrue("the sleeve stays put: $before → $after", near(before, after))
        assertTrue("the line's box keeps its height: $lyricBox → $lyricBoxAfter", near(lyricBox, lyricBoxAfter))
        assertTrue(
            "the box holds three of the line's 22 sp lines (${lyricBox.bottom - lyricBox.top})",
            (lyricBox.bottom - lyricBox.top).value >= 66f,
        )
    }

    /**
     * The label under the genre: alone, it sits in the middle of the row (the
     * web's `.ctx` centres a lone `.ctx-k`); when the genre lands it GLIDES up
     * half a line in 140 ms — never a one-frame jump — and the header keeps its
     * height, so nothing under it moves. (The first version held the label up
     * for every title, which left it off-centre whenever no genre came.)
     */
    @Test
    fun theHeaderLabelGlidesWhenTheGenreLands() {
        val model = model()
        val bare = model.state.value
        var state by mutableStateOf(bare)
        rule.mainClock.autoAdvance = false
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Full) {
                PlayerHeader(state = state, model = model, nav = navigator, onClose = {}, wide = false)
            }
        }
        rule.mainClock.advanceTimeBy(500)
        val header = rule.onRoot().getUnclippedBoundsInRoot()
        val alone = rule.onNodeWithText("EN LECTURE").getUnclippedBoundsInRoot()
        val rowMiddle = (header.top + header.bottom).value / 2f
        val aloneMiddle = (alone.top + alone.bottom).value / 2f
        assertEquals("alone, the label is in the middle of the row", rowMiddle, aloneMiddle, 2f)

        state = bare.copy(style = "Électro · 120 BPM", styleKey = bare.current?.key)
        rule.waitForIdle() // applies the write; the clock stays where it is
        // ~80 ms of the 140: the write is composed on the first frame and the
        // glide starts on the next.
        repeat(5) { rule.mainClock.advanceTimeByFrame() }
        val gliding = rule.onNodeWithText("EN LECTURE").getUnclippedBoundsInRoot()
        rule.mainClock.advanceTimeBy(500)
        rule.onNodeWithText("Électro · 120 BPM").assertExists()
        val landed = rule.onNodeWithText("EN LECTURE").getUnclippedBoundsInRoot()
        println("MEASURE label: alone=${alone.top} gliding=${gliding.top} landed=${landed.top}")
        assertTrue("the label went up: ${alone.top} → ${landed.top}", landed.top.value < alone.top.value - 4f)
        assertTrue(
            "80 ms in, it is on its way, not there yet (${gliding.top} between ${landed.top} and ${alone.top})",
            gliding.top.value < alone.top.value - 0.25f && gliding.top.value > landed.top.value + 0.25f,
        )
        assertEquals(alone.left.value, landed.left.value, 0.5f)
        val headerAfter = rule.onRoot().getUnclippedBoundsInRoot()
        assertEquals("the header keeps its height", (header.bottom - header.top).value, (headerAfter.bottom - headerAfter.top).value, 0.5f)
    }
}
