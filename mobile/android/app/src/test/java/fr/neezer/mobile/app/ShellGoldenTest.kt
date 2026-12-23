package fr.neezer.mobile.app

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzTheme
import fr.neezer.mobile.designsystem.NzThemeKind
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.feature.nowplaying.MiniPlayer
import fr.neezer.mobile.feature.nowplaying.NoPlayerPort
import fr.neezer.mobile.feature.nowplaying.PlayerFeed
import fr.neezer.mobile.feature.nowplaying.PlayerPort
import fr.neezer.mobile.testkit.ScreenGoldenRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The shell of a phone on its side: the rail with the way back, the page, the mini player (its insets: `ShellRotationTest`). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w640dp-h360dp-land-xhdpi", application = android.app.Application::class)
class ShellGoldenTest {

    @get:Rule
    val rule = ScreenGoldenRule()

    @Test
    fun onItsSide() {
        PlayerFeed.install(Playing, subscribe = null)
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Off) {
                ShellFrame(
                    wide = true,
                    bottomBar = { MiniPlayer() },
                    rail = { RailItems(selected = 2, onPick = {}) },
                    backRow = { DetailBackRow(centered = true) {} },
                    content = {
                        Column(Modifier.fillMaxSize().padding(20.dp)) {
                            Text("Vieux frères", style = Sillon.type.title, color = Sillon.colors.tx)
                            Box(Modifier.padding(top = 12.dp).fillMaxSize().background(Sillon.colors.s2))
                        }
                    },
                    overlay = {},
                )
            }
        }
        rule.capture("app-coquille-640x360dp-f1.0.png")
    }

    /** A title is playing: with none, the mini player draws nothing. */
    private object Playing : PlayerPort by NoPlayerPort {
        override fun snapshot() = NoPlayerPort.snapshot().copy(
            state = uniffi.nz_ffi.PlayState.PLAYING,
            current = uniffi.nz_ffi.NowPlaying(
                key = "1", id = "1", title = "Le chant des sirènes", artists = "Fauve", album = "Vieux frères",
                albumId = null, artistId = null, cover = null, durationS = 215.0, isEpisode = false,
                quality = "320", source = "deezer", liked = false,
            ),
            index = 0u,
            len = 1u,
        )
    }
}
