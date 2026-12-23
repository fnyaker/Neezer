package fr.neezer.mobile.designsystem

import androidx.compose.foundation.layout.width
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/** The slider's two promises: the value at once, the thumb damped. */
@RunWith(RobolectricTestRunner::class)
class NzSliderMotionTest {
    @get:Rule
    val rule = createComposeRule()

    @Test
    fun the_thumb_never_teleports_nor_overshoots() {
        for (fps in listOf(30, 60, 120)) {
            val thumb = NzSliderThumb(0f)
            var biggest = 0f
            var frames = 0
            while (thumb.x < 0.999f) {
                val before = thumb.x
                thumb.step(1f, 1f / fps)
                assertTrue("monotone, no overshoot", thumb.x >= before && thumb.x <= 1.00001f)
                biggest = maxOf(biggest, thumb.x - before)
                frames++
                assertTrue("within a second", frames < fps)
            }
            if (fps >= 60) assertTrue("one frame drew $biggest of the rail", biggest < 0.2f)
        }
    }

    @Test
    fun a_drag_applies_the_real_stop_at_once_and_rests_on_it() {
        val said = mutableListOf<Float>()
        var finished = 0
        var value by mutableFloatStateOf(0f)
        rule.setContent {
            NzTheme {
                NzSlider(
                    value = value,
                    onValueChange = { said += it; value = it },
                    onValueChangeFinished = { finished++ },
                    label = "Durée",
                    presets = listOf(0f, 0.25f, 1f),
                    modifier = Modifier.width(220.dp),
                )
            }
        }
        val slider = rule.onNodeWithContentDescription("Durée")
        // The clock stands still: no frame is drawn, the value is there anyway.
        rule.mainClock.autoAdvance = false
        slider.performTouchInput {
            down(Offset(width * 0.05f, centerY))
            moveTo(Offset(width * 0.2f, centerY))
            moveTo(Offset(width * 0.4f, centerY))
        }
        assertEquals(0.25f, said.last(), 0f)
        assertEquals(0, finished)
        slider.performTouchInput { up() }
        rule.mainClock.autoAdvance = true
        rule.waitForIdle()
        assertEquals(1, finished)
        assertEquals(0.25f, value, 0f)
        assertEquals("each stop is said once", said.distinct(), said)
    }

    @Test
    fun a_playback_position_is_sought_once_and_composes_nothing() {
        val seeks = mutableListOf<Float>()
        val scrubs = mutableListOf<Float?>()
        var composed = 0
        var at by mutableFloatStateOf(0.1f)
        rule.setContent {
            NzTheme {
                SideEffect { composed++ }
                NzSeekSlider(
                    value = { at },
                    onScrub = { scrubs += it },
                    onSeek = { seeks += it; at = it },
                    modifier = Modifier.width(220.dp).semantics { contentDescription = "Position" },
                )
            }
        }
        val slider = rule.onNodeWithContentDescription("Position")
        rule.waitForIdle()
        val before = composed
        repeat(20) { rule.runOnIdle { at += 0.005f } }
        rule.waitForIdle()
        assertEquals("the clock recomposes nothing", before, composed)

        slider.performTouchInput {
            down(Offset(width * 0.2f, centerY))
            repeat(6) { moveBy(Offset(width * 0.05f, 0f)) }
        }
        assertTrue("the finger is followed: $scrubs", scrubs.size >= 5)
        assertEquals("nothing is sought while it holds", emptyList<Float>(), seeks)
        slider.performTouchInput { up() }
        rule.waitForIdle()
        assertEquals("one seek", 1, seeks.size)
        assertEquals(0.5f, seeks.single(), 0.01f)
        assertEquals("and the times are the clock's again", null, scrubs.last())

        slider.performTouchInput {
            down(Offset(width * 0.5f, centerY))
            moveBy(Offset(width * 0.3f, 0f))
            cancel()
        }
        rule.waitForIdle()
        assertEquals("a gesture taken back seeks nothing", 1, seeks.size)
        assertEquals(null, scrubs.last())

        slider.performTouchInput { click(Offset(width * 0.5f, centerY)) }
        rule.waitForIdle()
        assertEquals("a tap seeks once", 2, seeks.size)
    }

    @Test
    fun a_screen_reader_reaches_every_preset() {
        var value by mutableFloatStateOf(0f)
        rule.setContent {
            NzTheme {
                NzSlider(value = value, onValueChange = { value = it }, label = "Niveau", presets = listOf(0f, 0.375f, 1f))
            }
        }
        val slider = rule.onNodeWithContentDescription("Niveau")
        fun by(delta: Float) {
            slider.performSemanticsAction(SemanticsActions.SetProgress) { it(value + delta) }
            rule.waitForIdle()
        }
        by(0.05f)
        assertEquals(0.375f, value, 0f)
        by(0.05f)
        assertEquals(1f, value, 0f)
        by(-0.05f)
        assertEquals(0.375f, value, 0f)
    }
}
