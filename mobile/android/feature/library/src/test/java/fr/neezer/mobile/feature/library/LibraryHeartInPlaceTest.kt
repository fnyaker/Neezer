package fr.neezer.mobile.feature.library

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import fr.neezer.mobile.bridge.NzLikes
import fr.neezer.mobile.bridge.ScreenState
import fr.neezer.mobile.designsystem.NzTheme
import fr.neezer.mobile.designsystem.Sillon
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * « Favoris » on screen follows a heart tapped anywhere: the core patches its list
 * in place, and the screen shows the new one without the list being read again.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class LibraryHeartInPlaceTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun aHeartTappedElsewhereEntersAndLeavesTheListOnScreen() {
        val rows = FakeRows(LibraryFixtures.rows(3))
        val state = LibraryModel.State(leaf = LibraryLeaf.Favorites, favorites = ScreenState.Ready(rows))
        rule.setContent {
            NzTheme {
                Box(Modifier.fillMaxSize().background(Sillon.colors.bg)) {
                    LibraryScreen(state = state, actions = LibraryActions())
                }
            }
        }
        val before = rows.items
        rule.runOnUiThread {
            rows.items = listOf(LibraryFixtures.row("Venue du lecteur", 9)) + before
            NzLikes.announced(listOf("k-9"))
        }
        rule.onNodeWithText("Venue du lecteur").assertExists()
        rule.onNodeWithText("Sinnerman 1").assertExists()
        rule.runOnUiThread {
            rows.items = emptyList()
            NzLikes.announced(listOf("k-9"))
        }
        rule.waitForIdle()
        rule.onNodeWithText("Sinnerman 1").assertDoesNotExist()
        rule.onNodeWithText("Rien ici pour l'instant").assertExists()
    }
}
