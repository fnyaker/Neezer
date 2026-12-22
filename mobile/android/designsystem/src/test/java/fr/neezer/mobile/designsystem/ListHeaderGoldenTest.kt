package fr.neezer.mobile.designsystem

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import fr.neezer.mobile.testkit.ScreenGoldenRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** What stands above a list, at the three text sizes: one line, whole words or a glyph. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h400dp-xhdpi")
class ListHeaderGoldenTest {

    @get:Rule
    val rule = ScreenGoldenRule()

    @Test
    fun at100() = shot(1f)

    @Test
    @Config(sdk = [34], qualifiers = "w360dp-h400dp-xhdpi", fontScale = 1.3f)
    fun at130() = shot(1.3f)

    @Test
    @Config(sdk = [34], qualifiers = "w360dp-h400dp-xhdpi", fontScale = 2f)
    fun at200() = shot(2f)

    private fun shot(scale: Float) {
        rule.setContent(scale) {
            NzTheme(motion = NzMotionLevel.Off) {
                Column(
                    Modifier.fillMaxWidth().background(Sillon.colors.bg).padding(NzSpacing.pageX),
                    verticalArrangement = Arrangement.spacedBy(NzSpacing.m),
                ) {
                    NzActionLine(
                        play = { NzButton("Tout lire", onClick = {}, glyph = NzGlyph.Play) },
                        second = NzSecondAct("Mélanger", NzGlyph.Shuffle, {}),
                        icons = {
                            NzIconButton(NzGlyph.Download, "Télécharger", onClick = {}, outlined = true)
                            NzIconButton(NzGlyph.Heart, "Favori", onClick = {}, outlined = true)
                        },
                        more = { NzIconButton(NzGlyph.More, "Plus d'actions", onClick = {}, outlined = true) },
                    )
                    NzListTools(
                        query = "",
                        onQuery = {},
                        placeholder = "Rechercher dans 1 240 titres…",
                        label = "Rechercher",
                        sortName = "Trier",
                        sorted = true,
                        onSort = {},
                    )
                }
            }
        }
        rule.capture("designsystem-entete-liste-360dp-f$scale.png")
    }
}
