package fr.neezer.mobile.feature.nowplaying

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzTheme
import fr.neezer.mobile.designsystem.NzThemeKind
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import uniffi.nz_ffi.PlayerCommand

/**
 * What a thumb draws, on the real sheet over the real cover strip: the web's own
 * list (`webapp/test/data/thumb-paths.json`), every path finger down on the sleeve.
 * A pull down closes the player and changes no title; a title change does only that.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-xhdpi")
class ThumbPathTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val port = FakePlayerPort(
        snapshot = FakePlayerPort.snapshot(index = 5u, len = 12u),
        queueRows = FakePlayerPort.queueOf(12),
    )
    private val model = NowPlayingModel(
        player = port,
        service = FakeService(),
        scope = CoroutineScope(Dispatchers.Unconfined),
        io = Dispatchers.Unconfined,
    )

    private data class Path(val name: String, val want: String, val points: List<Triple<Long, Float, Float>>)

    private val paths: List<Path> by lazy {
        val all = JSONArray(File(System.getProperty("nz.repoRoot"), "webapp/test/data/thumb-paths.json").readText())
        List(all.length()) { i ->
            val o = all.getJSONObject(i)
            val points = o.getJSONArray("points")
            Path(o.getString("name"), o.getString("want"), List(points.length()) { k ->
                val p = points.getJSONArray(k)
                Triple(p.getLong(0), p.getDouble(1).toFloat(), p.getDouble(2).toFloat())
            })
        }
    }

    @Test
    fun everyPathGoesWhereItWasMeantTo() {
        model.refresh()
        rule.mainClock.autoAdvance = false
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Full) {
                PlayerSheetFrame(opened = NowPlayingState.open, onDismiss = { NowPlayingState.hide() }, onReopen = { NowPlayingState.show() }) {
                    val state by model.state.collectAsState()
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Box(Modifier.fillMaxWidth().testTag("strip")) { CoverStage(state, model) }
                    }
                }
            }
        }
        val wrong = mutableListOf<String>()
        // Every move, then one in three: a busy phone delivers the finger in leaps,
        // and one leap crosses the slop both ways at once.
        for (every in listOf(1, 3)) {
            for (path in paths) {
                NowPlayingState.show()
                // The fake player never follows a jump: the strip is brought back by a
                // change of title, the only thing that moves it without a finger.
                moveTo(0)
                frames(50)
                moveTo(5)
                frames(700)
                port.commands.clear()
                rule.onNodeWithTag("strip").performTouchInput {
                    val from = center
                    down(from)
                    var at = 0L
                    path.points.filterIndexed { i, _ -> i % every == every - 1 || i == path.points.lastIndex }
                        .forEach { (t, x, y) ->
                            moveTo(0, from + Offset(x.dp.toPx(), y.dp.toPx()), delayMillis = t - at)
                            at = t
                        }
                    up()
                }
                frames(900)
                val jump = port.commands.filterIsInstance<PlayerCommand.Jump>().map { it.index.toInt() }
                val got = when {
                    !NowPlayingState.open && jump.isEmpty() -> "close"
                    NowPlayingState.open && jump == listOf(6) -> "next"
                    NowPlayingState.open && jump == listOf(4) -> "previous"
                    else -> "open=${NowPlayingState.open} jumps=$jump"
                }
                if (got != path.want) wrong += "${path.name} /$every: $got"
            }
        }
        println("MEASURE thumb paths: ${wrong.size} wrong of ${paths.size * 2}")
        assertEquals(emptyList<String>(), wrong)
    }

    private fun frames(ms: Int) = repeat(ms / 16) {
        rule.mainClock.advanceTimeByFrame()
        rule.waitForIdle()
    }

    private fun moveTo(index: Int) = rule.runOnIdle {
        port.snapshot = port.snapshot.copy(
            version = port.snapshot.version + 1uL,
            index = index.toUInt(),
            current = FakePlayerPort.track(key = "${9001 + index}"),
        )
        model.onSnapshot(port.snapshot)
    }
}
