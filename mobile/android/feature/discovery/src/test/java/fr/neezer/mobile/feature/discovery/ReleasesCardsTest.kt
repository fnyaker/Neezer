package fr.neezer.mobile.feature.discovery

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import fr.neezer.mobile.bridge.ScreenState
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzTheme
import fr.neezer.mobile.designsystem.NzThemeKind
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.testkit.ScreenGoldenRule
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Nouveautés as cards (`routes/Releases.svelte`): on the page at once, two columns
 * on a phone, the open release's titles under its row, and the gestures of a card.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h1400dp-xhdpi")
class ReleasesCardsTest {

    @get:Rule
    val rule = ScreenGoldenRule()

    private var state by mutableStateOf(ReleasesModel.State(screen = ScreenState.Ready(DiscoveryFixtures.releases())))
    private val done = mutableListOf<String>()

    private fun open() = rule.setContent {
        NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Off) {
            Box(Modifier.fillMaxSize().background(Sillon.colors.bg)) {
                ReleasesScreen(
                    state = state,
                    actions = ReleasesActions(
                        play = { done += "lire ${it.key}" },
                        playAt = { release, at -> done += "lire ${release.key} à $at" },
                        toggle = { done += "titres $it" },
                        favorite = { done += "favori ${it.key}" },
                        openShelf = { done += "étagère $it" },
                        openRelease = { done += "album ${it.key}" },
                        releaseMenu = { done += "menu ${it.key}" },
                        trackMenu = { done += "menu du titre ${it.title}" },
                    ),
                )
            }
        }
    }

    private fun top(text: String) = rule.composeRule.onNodeWithText(text, useUnmergedTree = true).getUnclippedBoundsInRoot().top

    /** No button stands before the releases: every one is a card, in the server's order. */
    @Test
    fun theReleasesShowAtOnce() {
        open()
        for (title in listOf("Le matin", "Pas encore lue", "Voisin")) {
            rule.composeRule.onNodeWithText(title, useUnmergedTree = true).assertExists()
        }
        for (gone in listOf("Afficher", "Replier", "Autres sorties", "Tout voir")) {
            rule.composeRule.onAllNodesWithText(gone, useUnmergedTree = true).assertCountEquals(0)
        }
        assertEquals("two on a row", top("Le matin"), top("Pas encore lue"))
        assertTrue("the third under them", top("Voisin") > top("Le matin") + 150.dp)
    }

    /** « 2 titres » asks, the titles come under the whole row, the cards below move down. */
    @Test
    fun theTitlesOpenUnderTheRow() {
        open()
        val before = top("Voisin")
        rule.composeRule.onAllNodesWithText("2 titres").assertCountEquals(1)
        rule.composeRule.onNodeWithText("2 titres").performClick()
        assertEquals(listOf("titres 501"), done)

        state = openedReleases()
        rule.composeRule.waitForIdle()
        val titles = rule.composeRule.onNodeWithTag(RELEASE_TITLES_TAG).getUnclippedBoundsInRoot()
        assertEquals("the page's whole width", 320f, (titles.right - titles.left).value, 1f)
        assertTrue("under the row", titles.top > top("Pas encore lue"))
        assertTrue("the next row went down", top("Voisin") >= titles.bottom && top("Voisin") > before)

        rule.composeRule.onNodeWithText("Suite").performClick()
        rule.composeRule.onNodeWithText("Suite").performSemanticsAction(SemanticsActions.OnLongClick)
        assertEquals(listOf("titres 501", "lire 501 à 1", "menu du titre Suite"), done)
    }

    /** The round « Lire », the card, its long press and its heart are four gestures. */
    @Test
    fun aCardPlaysOpensHoldsAndKeeps() {
        open()
        rule.composeRule.onNodeWithContentDescription("Lire Pas encore lue").performClick()
        val card = rule.composeRule.onNode(hasText("Pas encore lue")).assertHasClickAction()
        card.performSemanticsAction(SemanticsActions.OnClick)
        card.performSemanticsAction(SemanticsActions.OnLongClick)
        assertEquals(listOf("lire 503", "album 503", "menu 503"), done)
    }

    /** A door is a name and a count; it opens its shelf. */
    @Test
    fun aDoorOpensItsShelf() {
        open()
        rule.composeRule.onNodeWithText("Tes artistes").performClick()
        assertEquals(listOf("étagère artists"), done)
    }

    /** 120 releases: a screenful is composed, and the last one comes as one scrolls. */
    @Test
    fun aLongFeedComesAsOneScrolls() {
        state = ReleasesModel.State(screen = ScreenState.Ready(DiscoveryFixtures.manyReleases(120)))
        open()
        val composed = rule.composeRule
            .onAllNodesWithText("Sortie ", substring = true, useUnmergedTree = true)
            .fetchSemanticsNodes().size
        assertTrue("$composed cards composed", composed in 4..24)
        rule.composeRule.onNodeWithText("Sortie 120", useUnmergedTree = true).assertDoesNotExist()
        rule.composeRule.onNodeWithTag(RELEASES_GRID_TAG).performScrollToNode(hasText("Sortie 120"))
        rule.composeRule.onNodeWithText("Sortie 120", useUnmergedTree = true).assertExists()
    }
}

/** No screen: the sums alone (the accessibility check of the class above needs one). */
class ReleaseColumnsTest {
    /** `Releases.svelte#.releases`: two columns on a phone, then as many as fit 180 dp. */
    @Test
    fun theColumnsFollowTheWidth() {
        assertEquals(2, releaseColumns(360.dp).count)
        assertEquals(155f, releaseColumns(360.dp).width.value, 0.01f)
        assertEquals(2, releaseColumns(600.dp).count)
        assertEquals(3, releaseColumns(640.dp).count)
        assertEquals(4, releaseColumns(840.dp).count)
        assertEquals(6, releaseColumns(1280.dp).count)
    }
}

/** The same page on a tablet: the doors side by side, four columns, the titles under the row. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w840dp-h900dp-xhdpi")
class ReleasesWideGoldenTest {

    @get:Rule
    val rule = ScreenGoldenRule()

    @Test
    fun releasesAt840() {
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Full) {
                Box(Modifier.fillMaxSize().background(Sillon.colors.bg)) {
                    ReleasesScreen(state = openedReleases(), actions = ReleasesActions(favorite = {}))
                }
            }
        }
        rule.capture("discovery-nouveautes-840dp-f1.0.png")
    }
}
