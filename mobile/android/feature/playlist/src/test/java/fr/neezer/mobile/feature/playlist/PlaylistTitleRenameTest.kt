package fr.neezer.mobile.feature.playlist

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzTheme
import fr.neezer.mobile.designsystem.NzThemeKind
import fr.neezer.mobile.designsystem.Sillon
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import uniffi.nz_ffi.PlaylistRole

/**
 * The name of a list the person manages is where they rename it: one tap on the
 * title opens the same editor as « ⋯ › Renommer » (Spotify's « Modifier les infos »
 * opens on the title too). A list the person only reads keeps a plain title.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class PlaylistTitleRenameTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private fun state(manages: Boolean): PlaylistModel.State {
        val page = PlaylistFixtures.page(
            rows = FakeRows(PlaylistFixtures.tracks(5)),
            role = if (manages) PlaylistRole.OWNER else PlaylistRole.VIEWER,
            editable = manages,
            canManage = manages,
        )
        return PlaylistModel.State(id = "pl-1", page = page, rows = page.rows)
    }

    private fun show(state: PlaylistModel.State, onMeta: () -> Unit) {
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Full) {
                Box(Modifier.fillMaxSize().background(Sillon.colors.bg)) {
                    PlaylistScreen(state = state, actions = PlaylistActions(openMeta = onMeta))
                }
            }
        }
    }

    @Test
    fun tappingTheNameOfAManagedListOpensTheRename() {
        var opened = 0
        val state = state(manages = true)
        show(state) { opened++ }
        rule.onNodeWithText(state.displayTitle)
            .assertHasClickAction()
            .performClick()
        assertEquals(1, opened)
    }

    @Test
    fun theNameOfAListThePersonOnlyReadsIsPlainText() {
        var opened = 0
        val state = state(manages = false)
        show(state) { opened++ }
        rule.onNodeWithText(state.displayTitle)
            .assertHasNoClickAction()
            .performClick()
        assertEquals("a reader's tap renames nothing", 0, opened)
    }
}
