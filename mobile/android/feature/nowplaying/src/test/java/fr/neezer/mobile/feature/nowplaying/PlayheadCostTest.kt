package fr.neezer.mobile.feature.nowplaying

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performCustomAccessibilityActionWithLabel
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import fr.neezer.mobile.bridge.NzNavigator
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzTheme
import fr.neezer.mobile.designsystem.NzThemeKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import uniffi.nz_ffi.PlayState
import uniffi.nz_ffi.PlayerCommand
import uniffi.nz_ffi.PositionInfo

/**
 * What a second of playback costs the open player (audit N24), and what its rail
 * says and takes from a screen reader (N18). Counts, on the test's own clock.
 */
@OptIn(androidx.compose.ui.test.ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xxhdpi")
class PlayheadCostTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val navigator = object : NzNavigator {
        override fun go(link: uniffi.nz_ffi.AppLink) = Unit
        override fun back() = Unit
        override fun openPlayer() = Unit
        override fun openQueue() = Unit
    }

    private val port = FakePlayerPort(
        snapshot = FakePlayerPort.snapshot(state = PlayState.PLAYING),
    ).apply { position = PositionInfo(60.0, 215.0, 215.0, true) }

    private val model = NowPlayingModel(
        player = port,
        service = FakeService(),
        scope = CoroutineScope(Dispatchers.Unconfined),
        io = Dispatchers.Unconfined,
    ).also { it.refresh() }

    private fun show() = rule.setContent {
        NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Off) {
            val state by model.state.collectAsState()
            PlayerSurface(state, model, navigator, lyrics = null, about = null, onClose = {})
        }
    }

    /** Every running recomposer's changes so far. */
    private fun recompositions(): Long = Recomposer.runningRecomposers.value.sumOf { it.changeCount }

    @Test
    fun aSecondOfMusicCostsAFewReadsAndOneRecomposition() {
        rule.mainClock.autoAdvance = false
        show()
        repeat(30) { rule.mainClock.advanceTimeByFrame() }
        var emissions = -1
        val watch = CoroutineScope(Dispatchers.Unconfined).launch { model.position.collect { emissions++ } }
        val reads = model.ticker.reads
        val composed = recompositions()
        // Ten seconds of a 60 Hz screen, the engine's clock moving with it.
        repeat(600) { frame ->
            port.position = PositionInfo(60.0 + frame / 60.0, 215.0, 215.0, true)
            rule.mainClock.advanceTimeByFrame()
        }
        watch.cancel()
        val perSecond = mapOf(
            "lectures" to (model.ticker.reads - reads) / 9.6,
            "émissions" to emissions / 9.6,
            "recompositions" to (recompositions() - composed) / 9.6,
        )
        println("MEASURE playhead per second at 60 Hz: $perSecond")
        assertTrue("$perSecond", perSecond.getValue("lectures") <= 12.0)
        assertTrue("$perSecond", perSecond.getValue("recompositions") <= 4.0)
        // And it moves: the time followed the ten seconds.
        rule.onNodeWithText("1:09").assertExists()
    }

    private fun rail() = rule.onNodeWithContentDescription("Position dans le titre")

    /** The finger's place is on screen on the frame of its move, whatever the reads do. */
    @Test
    fun theFingerIsFollowedOnItsOwnFrame() {
        port.snapshot = FakePlayerPort.snapshot(state = PlayState.PAUSED)
        model.onSnapshot(port.snapshot)
        show()
        rule.waitForIdle()
        val reads = model.ticker.reads
        rail().performTouchInput {
            down(Offset(width * 0.25f, centerY))
            moveBy(Offset(width * 0.25f, 0f))
        }
        rule.waitForIdle()
        val times = rule.onAllNodesWithText(":", substring = true).fetchSemanticsNodes()
            .map { it.config[SemanticsProperties.Text].joinToString() }
        println("MEASURE finger at the middle: $times")
        assertTrue("$times", "1:47" in times || "1:48" in times)
        assertEquals("the finger waits for no read", reads, model.ticker.reads)
        assertEquals("nothing is sought before the finger leaves", emptyList<PlayerCommand>(), port.commands)
        rail().performTouchInput { up() }
        rule.waitForIdle()
        val seek = port.commands.single() as PlayerCommand.Seek
        assertEquals(107.5, seek.s, 1.0)
    }

    @Test
    fun aScreenReaderReadsAndTurnsTheRail() {
        port.snapshot = FakePlayerPort.snapshot(state = PlayState.PAUSED)
        model.onSnapshot(port.snapshot)
        show()
        rule.waitForIdle()
        val config = rail().fetchSemanticsNode().config
        val range = config.getOrNull(SemanticsProperties.ProgressBarRangeInfo)
        println("MEASURE rail semantics: range=$range said=${config.getOrNull(SemanticsProperties.StateDescription)}")
        assertNotNull("the rail has no range", range)
        assertEquals(215f, range!!.range.endInclusive, 0.5f)
        assertEquals("1 minute sur 3 minutes 35 secondes", config.getOrNull(SemanticsProperties.StateDescription))
        rule.runOnIdle { config[SemanticsActions.SetProgress].action!!(120f) }
        rule.waitForIdle()
        assertEquals(120.0, (port.commands.single() as PlayerCommand.Seek).s, 0.5)
    }

    /** « EN LECTURE » is on the window's axis when the chips leave the room (N35). */
    @Test
    fun theHeaderIsCentredOnAWideWindow() {
        val state = model.state.value
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Off) {
                Box(Modifier.fillMaxSize()) {
                    Box(Modifier.requiredWidth(700.dp).testTag("header").fillMaxWidth()) {
                        PlayerHeader(state = state, model = model, nav = navigator, onClose = {}, wide = true)
                    }
                }
            }
        }
        val box = rule.onNodeWithTag("header").getUnclippedBoundsInRoot()
        val label = rule.onNodeWithText("EN LECTURE").getUnclippedBoundsInRoot()
        val off = ((label.left + label.right) / 2 - (box.left + box.right) / 2).value
        println("MEASURE header label off centre: $off dp")
        assertEquals(0f, off, 1f)
    }

    /** The mini card says what plays; its « Précédent » is the swipe's (N19). */
    @Test
    fun theMiniCardSaysWhatPlaysAndGoesBackAsItsSwipe() {
        // The process's one model, whichever test built it first: this player under it.
        PlayerFeed.usePortForTest(port, subscribe = null)
        val shown = NowPlayingSession.model
        shown.javaClass.getDeclaredField("player").apply { isAccessible = true }.set(shown, port)
        shown.onSnapshot(port.snapshot.copy(version = 1_000uL))
        shown.onQueueChanged(1_000)
        rule.setContent { NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Off) { MiniPlayer() } }
        rule.mainClock.autoAdvance = false
        val card = rule.onNodeWithContentDescription("Ouvrir le lecteur plein écran")
        val said = card.fetchSemanticsNode().config.getOrNull(SemanticsProperties.StateDescription)
        assertEquals("Le chant des sirènes, Fauve", said)
        assertEquals(listOf<PlayerCommand>(), port.commands)
        card.performCustomAccessibilityActionWithLabel("Précédent")
        println("MEASURE mini: said=$said commands=${port.commands}")
        assertTrue("${port.commands}", port.commands.single() is PlayerCommand.Jump)
    }
}
