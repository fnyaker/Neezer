package fr.neezer.mobile.feature.library

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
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
}
