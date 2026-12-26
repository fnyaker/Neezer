package fr.neezer.mobile.feature.playlist

import androidx.activity.ComponentActivity
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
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
 * A playlist the person only READS (a public, shared or Deezer one) carries the
 * web's `TrackBrowser` toolbar: search, sort, order and « Télécharger la liste »,
 * which is dimmed and refuses a press while its lots are sent. The list the
 * person may edit keeps its own toolbar, without that button (`Playlist.svelte`).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class PlaylistReadOnlyToolbarTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private fun state(editable: Boolean): PlaylistModel.State {
        val page = PlaylistFixtures.page(
            rows = FakeRows(PlaylistFixtures.tracks(20)),
            role = if (editable) PlaylistRole.OWNER else PlaylistRole.VIEWER,
            editable = editable,
            canManage = editable,
        )
        return PlaylistModel.State(id = "pl-1", page = page, rows = page.rows)
    }

    @Test
    fun a_read_only_list_searches_sorts_and_archives_like_the_web() {
        var current by mutableStateOf(state(editable = false))
        var archived = 0
        var more by mutableStateOf(false)
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Full) {
                Box(Modifier.fillMaxSize().background(Sillon.colors.bg)) {
                    PlaylistScreen(
                        state = current,
                        actions = PlaylistActions(openMore = { more = true }),
                    )
                    PlaylistMoreSheet(current.copy(more = more), PlaylistSheetActions(archiveAll = { archived++ }))
                }
            }
        }
        rule.onNodeWithText("Rechercher dans cette liste…").assertExists()
        rule.onNodeWithContentDescription("Trier par : ", substring = true).performClick()
        rule.onNodeWithText("Décroissant").assertExists()
        rule.onNodeWithText(PlaylistSort.Title.label).performClick()
        rule.waitForIdle()
        rule.onNodeWithContentDescription(PLAYLIST_MORE_LABEL).performClick()
        rule.onNodeWithText("Archiver sur le serveur").assertIsEnabled().performClick()
        assertEquals(1, archived)

        current = current.copy(archiving = true)
        rule.waitForIdle()
        rule.onNodeWithText("Archiver sur le serveur").assertIsNotEnabled().performClick()
        assertEquals("a busy button sends nothing more", 1, archived)
    }

    @Test
    fun the_editable_list_keeps_its_own_toolbar_without_the_archive() {
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Full) {
                Box(Modifier.fillMaxSize().background(Sillon.colors.bg)) {
                    PlaylistScreen(state = state(editable = true), actions = PlaylistActions())
                    PlaylistMoreSheet(state(editable = true).copy(more = true), PlaylistSheetActions())
                }
            }
        }
        rule.onNodeWithText("Rechercher dans la playlist…").assertExists()
        rule.onNodeWithText("Archiver sur le serveur").assertDoesNotExist()
        rule.onNodeWithText("Modifier").assertExists()
    }

    /** « Modifier » is offered on an empty list too, as the web's menu. */
    @Test
    fun an_empty_list_can_be_edited_from_its_menu() {
        val page = PlaylistFixtures.page(
            rows = FakeRows(emptyList()),
            meta = PlaylistFixtures.meta().copy(nbTracks = 0u),
        )
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Full) {
                PlaylistMoreSheet(
                    PlaylistModel.State(id = "pl-1", page = page, rows = page.rows, more = true),
                    PlaylistSheetActions(),
                )
            }
        }
        rule.onNodeWithText("Modifier").assertExists()
        rule.onNodeWithText("Mélanger l'ordre des titres").assertDoesNotExist()
    }
}
