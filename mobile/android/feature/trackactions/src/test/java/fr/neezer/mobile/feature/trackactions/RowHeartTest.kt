package fr.neezer.mobile.feature.trackactions

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import fr.neezer.mobile.designsystem.NzTheme
import fr.neezer.mobile.bridge.NzLikes
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** An album's or an artist's row heart: flips at once, writes once, a refusal flips it back. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class RowHeartTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val coreLookup = NzLikes.lookup

    @Before
    fun clean() {
        NzLikes.forget()
    }

    @After
    fun restore() {
        NzLikes.lookup = coreLookup
        NzLikes.forget()
    }

    @Test
    fun theHeartFlipsAtOnceAndARefusalFlipsItBack() {
        val writes = mutableListOf<Pair<String, Boolean>>()
        var fail = false
        val row = TrackActionsFixtures.row(liked = false)
        rule.setContent {
            NzTheme {
                RowHeart(row) { key, liked ->
                    writes += key to liked
                    if (fail) error("hors ligne")
                }
            }
        }

        rule.onNodeWithContentDescription("Ajouter Ouverture aux favoris").performClick()
        rule.waitForIdle()
        rule.onNodeWithContentDescription("Retirer Ouverture des favoris").assertExists()
        assertEquals(listOf(TrackActionsFixtures.KEY to true), writes)

        fail = true
        rule.onNodeWithContentDescription("Retirer Ouverture des favoris").performClick()
        rule.waitForIdle()
        rule.onNodeWithContentDescription("Retirer Ouverture des favoris").assertExists()
        assertEquals(listOf(TrackActionsFixtures.KEY to true, TrackActionsFixtures.KEY to false), writes)
    }

    /**
     * Two hearts of ONE title — the list behind the player and the player's own,
     * or two lists: a tap on one lights the other in the same frame (reported
     * 2026-12-03: « le bouton like ne se met pas bien à jour »). Before the
     * shared store each heart kept its own copy and the second stayed empty.
     */
    @Test
    fun aTapLightsEveryHeartOfTheSameTitle() {
        val row = TrackActionsFixtures.row(liked = false)
        rule.setContent {
            NzTheme {
                androidx.compose.foundation.layout.Column {
                    RowHeart(row) { _, _ -> }
                    RowHeart(row.copy(title = "Copie")) { _, _ -> }
                }
            }
        }
        rule.onNodeWithContentDescription("Ajouter Ouverture aux favoris").performClick()
        rule.waitForIdle()
        rule.onNodeWithContentDescription("Retirer Ouverture des favoris").assertExists()
        rule.onNodeWithContentDescription("Retirer Copie des favoris").assertExists()
    }

    /**
     * The core's starred set beats the flag the row had when its list was read:
     * a title liked elsewhere is lit here without re-reading the list.
     */
    @Test
    fun theCoreSetBeatsAStaleRowFlag() {
        NzLikes.lookup = { key -> if (key == TrackActionsFixtures.KEY) true else null }
        val row = TrackActionsFixtures.row(liked = false)
        rule.setContent { NzTheme { RowHeart(row) { _, _ -> } } }
        rule.onNodeWithContentDescription("Retirer Ouverture des favoris").assertExists()
    }
}
