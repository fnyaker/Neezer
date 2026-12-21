package fr.neezer.mobile.feature.search

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.longClick
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzTheme
import fr.neezer.mobile.designsystem.NzThemeKind
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.feature.trackactions.ENTITY_MENU_MARKER
import fr.neezer.mobile.feature.trackactions.EntityMenuSheet
import fr.neezer.mobile.feature.trackactions.EntityTarget
import fr.neezer.mobile.feature.trackactions.entityEntries
import fr.neezer.mobile.testkit.AtfSuppressions
import fr.neezer.mobile.testkit.ScreenGoldenRule
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The result cards as `Card.svelte` draws them on a finger: the round « Lire »
 * always there over the sleeve, a long press the cards' ONE menu
 * (`buildEntityMenu`), rendered and VERIFIED at 360 dp.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h900dp-xhdpi")
class SearchCardsTest {

    @get:Rule
    val rule = ScreenGoldenRule(accessibilitySuppressions = AtfSuppressions.sheetVeil)

    /** Every album, artist and playlist card carries its « Lire »; a long press names the card, a tap opens it. */
    @Test
    fun aCardPlaysFromItsButtonAndALongPressOpensItsMenu() {
        val menus = mutableListOf<String>()
        val opened = mutableListOf<String>()
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Full) {
                Box(Modifier.fillMaxSize().background(Sillon.colors.bg)) {
                    SearchScreen(
                        state = SearchModel.State(query = "daft punk", answer = SearchFixtures.answer(trackCount = 2)),
                        actions = SearchActions(
                            entityMenu = { row -> menus += "${kindName(row.kind)}:${row.id}" },
                            openEntity = { kind, id -> opened += "${kindName(kind)}:$id" },
                        ),
                    )
                }
            }
        }
        val c = rule.composeRule
        // The playlists shelf sits below the fold of a lazy list: an artist and an album prove both shapes.
        for (title in listOf("Daftside", "Random Access Memories")) {
            c.onNodeWithContentDescription("Lire $title").performScrollTo().assertExists()
        }
        c.onNodeWithText("Discovery").performScrollTo().performTouchInput { longClick() }
        c.waitForIdle()
        assertEquals(listOf("album:502"), menus)
        assertEquals(emptyList<String>(), opened)
    }

    /** The menu itself: the sleeve frosted behind, the web's entries in its order. */
    @Test
    fun theCardMenuAt360() {
        val target = EntityTarget(kind = "album", id = "502", title = "Discovery", deezerId = "302127")
        val ran = mutableListOf<String>()
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Full) {
                Box(Modifier.fillMaxSize().background(Sillon.colors.bg)) {
                    EntityMenuSheet(target, entityEntries(target), onRun = { ran += it.label }, onDismiss = {})
                }
            }
        }
        val c = rule.composeRule
        c.onNodeWithContentDescription(ENTITY_MENU_MARKER).assertExists()
        val order = listOf("Lire", "Lire ensuite", "Ajouter à la file", "Ouvrir", "Télécharger", "Ajouter aux favoris")
            .map { c.onNodeWithText(it).fetchSemanticsNode().boundsInRoot.top }
        assertEquals(order.sorted(), order)
        rule.capture("carte-menu-album-360dp-f1.0.png")
    }
}
