package fr.neezer.mobile.feature.nowplaying

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import fr.neezer.mobile.bridge.NzSwipe
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzTheme
import fr.neezer.mobile.designsystem.NzThemeKind
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import uniffi.nz_ffi.PlayerCommand

/**
 * **The cover strip follows the player; only a finger commands it.**
 *
 * The owner's report: « quand on skippait des sons, ça avait des fois tendance à
 * revenir sur un son d'avant ». A second « Suivant » during the first one's slide
 * cancels it on the page in between; that settled page was read as a swipe and
 * sent `Jump` BACK to the title just skipped. The player here answers each
 * command as the real one does, so what the strip sends is what would play.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class CoverStageSkipTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val size = 12
    private val port = FakePlayerPort(
        snapshot = FakePlayerPort.snapshot(index = 5u, len = size.toUInt()),
        queueRows = FakePlayerPort.queueOf(size),
    )
    private val model = NowPlayingModel(
        player = port,
        service = FakeService(),
        scope = CoroutineScope(Dispatchers.Unconfined),
        io = Dispatchers.Unconfined,
    )

    @Before
    fun strip() {
        model.refresh()
        rule.mainClock.autoAdvance = false
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Full) {
                val state by model.state.collectAsState()
                Box(Modifier.fillMaxWidth().testTag("strip")) { CoverStage(state, model) }
            }
        }
        frames(300)
    }

    private fun frames(ms: Long) {
        // Frame by frame: the settle in between is what is measured.
        repeat((ms / 16).toInt().coerceAtLeast(1)) {
            rule.mainClock.advanceTimeByFrame()
            rule.waitForIdle()
            answerJumps()
        }
    }

    private val jumps get() = port.commands.filterIsInstance<PlayerCommand.Jump>()
    private var answered = 0

    /** The player obeys a jump at once, as `Player::command` does. */
    private fun answerJumps() {
        while (answered < jumps.size) moveTo(jumps[answered++].index.toInt())
    }

    private fun moveTo(index: Int) = rule.runOnIdle {
        port.snapshot = port.snapshot.copy(
            version = port.snapshot.version + 1uL,
            index = index.toUInt(),
            current = FakePlayerPort.track(key = "${9001 + index}"),
        )
        model.onSnapshot(port.snapshot)
    }

    private fun drag(byPx: Float, release: Boolean = true) =
        rule.onNodeWithTag("strip").performTouchInput {
            down(center)
            repeat(8) { moveBy(Offset(byPx / 8, 0f), delayMillis = 16) }
            if (release) up()
        }

    @Test
    fun presses_during_the_slide_never_send_the_music_back() {
        for (gap in listOf(16L, 48L, 96L, 160L, 240L)) {
            moveTo(5)
            frames(1_200)
            port.commands.clear()
            answered = 0
            for (index in 6..8) {
                moveTo(index)
                frames(gap)
            }
            frames(1_200)
            assertEquals("presses $gap ms apart: the strip commanded", emptyList<PlayerCommand>(), port.commands)
            assertEquals(8, model.state.value.index)
        }
    }

    /** Any rhythm of « Suivant » / « Précédent »: the strip never commands. */
    @Test
    fun random_presses_never_command_the_player() {
        val seed = System.getenv("NZ_BURST_SEED")?.toLong() ?: 20261221L
        val dice = Random(seed)
        var index = 5
        val trace = mutableListOf<String>()
        repeat(40) {
            index = (index + listOf(-1, 1, 1, 1, 3, -4).random(dice)).coerceIn(0, size - 1)
            moveTo(index)
            val gap = dice.nextLong(1, 260)
            trace += "$index +${gap}ms"
            frames(gap)
            assertEquals("seed $seed: $trace", emptyList<PlayerCommand>(), port.commands)
        }
    }

    @Test
    fun a_swipe_plays_the_next_title_once() {
        drag(byPx = -400f)
        frames(1_500)
        assertEquals(listOf<PlayerCommand>(PlayerCommand.Jump(6u, "9007")), port.commands)
        assertEquals(6, model.state.value.index)
        drag(byPx = 400f)
        frames(1_500)
        assertEquals(PlayerCommand.Jump(5u, "9006"), port.commands.last())
        assertEquals(2, port.commands.size)
    }

    /**
     * « Inverser le glissement des titres »: the next title lies on the left, so the
     * finger goes right to bring it in, and the sleeves follow the finger still.
     */
    @Test
    fun the_option_turns_the_strip_over() {
        rule.runOnIdle { NzSwipe.setInverted(rule.activity, true) }
        frames(300)
        fun left(index: Int) = rule.onAllNodesWithTag("player-cover-slot").fetchSemanticsNodes()
            .map { it.positionInRoot.x }.sorted()[index]
        val before = left(1)
        drag(byPx = 60f, release = false)
        frames(48)
        assertTrue("the strip goes with the finger: $before then ${left(1)}", left(1) > before + 20f)
        rule.onNodeWithTag("strip").performTouchInput {
            repeat(8) { moveBy(Offset(340f / 8, 0f), delayMillis = 16) }
            up()
        }
        frames(1_500)
        assertEquals(listOf<PlayerCommand>(PlayerCommand.Jump(6u, "9007")), port.commands)
        drag(byPx = -400f)
        frames(1_500)
        assertEquals(PlayerCommand.Jump(5u, "9006"), port.commands.last())
    }

    @After
    fun natural() = NzSwipe.setInverted(rule.activity, false)

    /**
     * The title ends while a finger holds the strip and lets go where it was: the
     * finger chose nothing, so the music is not taken back to the title that ended.
     */
    @Test
    fun a_finger_that_goes_nowhere_does_not_undo_a_handover() {
        drag(byPx = -60f, release = false)
        frames(48)
        moveTo(6)
        frames(48)
        rule.onNodeWithTag("strip").performTouchInput {
            repeat(8) { moveBy(Offset(60f / 8, 0f), delayMillis = 16) }
            advanceEventTime(200)
            up()
        }
        frames(1_500)
        assertEquals(emptyList<PlayerCommand>(), port.commands)
        assertEquals(6, model.state.value.index)
    }
}
