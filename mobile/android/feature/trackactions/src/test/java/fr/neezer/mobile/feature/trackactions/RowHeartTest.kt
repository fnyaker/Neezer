package fr.neezer.mobile.feature.trackactions

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import fr.neezer.mobile.designsystem.NzTheme
import org.junit.Assert.assertEquals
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
}
