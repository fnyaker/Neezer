package fr.neezer.mobile.feature.nowplaying

import androidx.activity.ComponentActivity
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import fr.neezer.mobile.bridge.NzNavigator
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzTheme
import fr.neezer.mobile.designsystem.NzThemeKind
import fr.neezer.mobile.feature.nowplaying.NowPlayingState.Pane
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import uniffi.nz_ffi.AppLink

/**
 * The player's title (`MobileNowPlaying.svelte`'s `.t`): a tap opens its album,
 * a long press what the title IS — its « À propos ». A title with no album still
 * answers the long press, and a tap on it goes nowhere.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class PlayerTitleInfoTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val links = mutableListOf<AppLink>()
    private val navigator = object : NzNavigator {
        override fun go(link: AppLink) {
            links += link
        }
        override fun back() = Unit
        override fun openPlayer() = Unit
        override fun openQueue() = Unit
    }

    @After
    fun reset() = NowPlayingState.hide()

    private fun render(current: uniffi.nz_ffi.NowPlaying) {
        val model = NowPlayingModel(
            player = FakePlayerPort(snapshot = FakePlayerPort.snapshot(current = current)),
            service = FakeService(),
            scope = CoroutineScope(Dispatchers.Unconfined),
            io = Dispatchers.Unconfined,
        )
        model.refresh()
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Off) {
                val state by model.state.collectAsState()
                PlayerSurface(
                    state = state,
                    model = model,
                    nav = navigator,
                    lyrics = null,
                    about = null,
                    onClose = {},
                    liveReads = false,
                )
            }
        }
        rule.waitForIdle()
    }

    /** The title's node: the one that answers a long press with its label. */
    private fun title(text: String) = rule.onNode(
        hasText(text) and SemanticsMatcher("long press opens « À propos »") {
            it.config.getOrNull(SemanticsActions.OnLongClick)?.label == TITLE_INFO_LABEL
        },
    )

    @Test
    fun aTapOpensTheAlbumALongPressItsInfo() {
        NowPlayingState.hide()
        render(FakePlayerPort.track())
        title("Le chant des sirènes").performTouchInput { longClick() }
        rule.waitForIdle()
        assertEquals(Pane.About, NowPlayingState.pane)
        assertEquals("a long press leaves for nowhere", emptyList<AppLink>(), links)

        NowPlayingState.closePane()
        title("Le chant des sirènes").performClick()
        rule.waitForIdle()
        assertEquals(listOf<AppLink>(AppLink.Album("501")), links)
    }

    @Test
    fun aTitleWithoutAnAlbumStillShowsItsInfo() {
        NowPlayingState.hide()
        render(FakePlayerPort.track(albumId = null))
        title("Le chant des sirènes").performTouchInput { longClick() }
        rule.waitForIdle()
        assertEquals(Pane.About, NowPlayingState.pane)
        assertEquals(emptyList<AppLink>(), links)
    }
}
