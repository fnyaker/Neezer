package fr.neezer.mobile.designsystem

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import fr.neezer.mobile.testkit.ScreenGoldenRule
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import uniffi.nz_ffi.TrackRow

/** « À suivre · 24 titres · 1 h 05 »: how many follow, and how long they last. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h320dp-xhdpi")
class QueueHeadGoldenTest {

    @get:Rule
    val rule = ScreenGoldenRule()

    private class Rows(private val size: Int, private val each: Int) : NzRowSource {
        val asked = mutableListOf<Int>()
        override fun len(): Int = size
        override fun window(start: Int, count: Int): List<TrackRow> =
            (start until minOf(start + count, size)).map { nzDemoRow(it) }
        override fun secondsAfter(index: Int): Int {
            asked += index
            return (size - index - 1) * each
        }
    }

    private fun host(source: Rows, index: Int, scale: Float = 1f) = rule.setContent(scale) {
        NzTheme(motion = NzMotionLevel.Off) {
            Box(Modifier.fillMaxWidth().height(320.dp).background(Sillon.colors.bg).padding(16.dp)) {
                val actions = QueueEditorActions({ _, _ -> }, { _, _ -> }, { _, _ -> }, {}, saveAll = {})
                QueueEditorList(source, 1, index, source.len(), actions)
            }
        }
    }

    @Test
    fun theHeadSaysHowLongTheRestLasts() {
        val source = Rows(27, 163)
        host(source, index = 2)
        rule.composeRule.onNodeWithText("À SUIVRE · 24 TITRES").assertIsDisplayed()
        rule.composeRule.onNodeWithText("\u00A0· 1\u00A0H\u00A005").assertIsDisplayed()
        assertEquals("summed once, after the playing row", listOf(2), source.asked)
        rule.capture("designsystem-file-tete-360dp-f1.0.png")
    }

    /** The longest queue still fits a phone; at a large type the length goes whole. */
    @Test
    fun fourThousandTitlesFit() {
        host(Rows(4_000, 257), index = 0)
        rule.composeRule.onNodeWithText("\u00A0· 285\u00A0H").assertIsDisplayed()
    }

    @Test
    fun aLargeTypeDropsTheLengthWhole() {
        host(Rows(4_000, 257), index = 0, scale = 1.3f)
        rule.composeRule.onNodeWithText("À SUIVRE · ${nzNumber(3_999)} TITRES").assertIsDisplayed()
        rule.composeRule.onNodeWithText("\u00A0· 285\u00A0H").assertIsNotDisplayed()
        rule.capture("designsystem-file-tete-360dp-f1.3.png")
    }
}
