package fr.neezer.mobile.feature.library

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import fr.neezer.mobile.designsystem.NzTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A library row's « + » (`TrackRow.svelte`'s `.add`): one tap to the playlist
 * picker, where the duration stood — the web's row on a phone. Without it the
 * picker was two taps away (« ⋯ », then « Ajouter à une playlist »).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class LibraryRowAddTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun thePlusOfARowAddsThatRowAndNotAnother() {
        val added = mutableListOf<String>()
        val row = LibraryFixtures.row("Ouverture", 0)
        rule.setContent {
            NzTheme {
                LibraryTrackRow(
                    row = row,
                    playing = false,
                    onClick = {},
                    onMore = {},
                    onSwipeQueue = {},
                    onAdd = { added += row.key },
                )
            }
        }

        rule.onNodeWithContentDescription("Ajouter Ouverture à une playlist").performClick()

        assertEquals(listOf(row.key), added)
    }

    @Test
    fun theHeartOfARowLikesThatRow() {
        val liked = mutableListOf<String>()
        val row = LibraryFixtures.row("Ouverture", 0)
        rule.setContent {
            NzTheme {
                LibraryTrackRow(
                    row = row,
                    playing = false,
                    onClick = {},
                    onMore = {},
                    onSwipeQueue = {},
                    liked = false,
                    onLike = { liked += row.key },
                )
            }
        }

        rule.onNodeWithContentDescription("Ajouter Ouverture aux favoris").performClick()

        assertEquals(listOf(row.key), liked)
    }

    /**
     * A row with its heart and its « + » draws no ⋯ (the web's phone row): the
     * menu is a long press on the row, and TalkBack reads it as an action.
     */
    @Test
    fun aRowWithItsOwnActionsOpensItsMenuOnALongPress() {
        var menus = 0
        var plays = 0
        val row = LibraryFixtures.row("Ouverture", 0)
        rule.setContent {
            NzTheme {
                LibraryTrackRow(
                    row = row,
                    playing = false,
                    onClick = { plays++ },
                    onMore = { menus++ },
                    onSwipeQueue = {},
                    onAdd = {},
                    liked = true,
                    onLike = {},
                    number = 1,
                )
            }
        }

        rule.onNodeWithContentDescription("Plus d'actions pour Ouverture").assertDoesNotExist()
        rule.onNodeWithText("Ouverture").performTouchInput { longClick() }
        rule.waitForIdle()

        assertEquals("the long press opens the menu", 1, menus)
        assertEquals("and plays nothing", 0, plays)
        val actions = rule.onNode(hasClickAction() and hasText("Ouverture", substring = true))
            .fetchSemanticsNode().config.getOrNull(SemanticsActions.OnLongClick)
        assertEquals("Plus d'actions pour Ouverture", actions?.label)
    }
}
