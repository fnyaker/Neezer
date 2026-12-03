package fr.neezer.mobile.feature.playlist

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzTheme
import fr.neezer.mobile.designsystem.NzThemeKind
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.testkit.AtfSuppressions
import fr.neezer.mobile.testkit.ScreenGoldenRule
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import uniffi.nz_ffi.PlaylistMember
import uniffi.nz_ffi.PlaylistRole

/**
 * A shared list's live facts at 360 dp, rendered and VERIFIED: who edited it and
 * when, the folder it is filed in, the probe's pill, the ⋯ a viewer reaches, and
 * the private titles' note (`Playlist.svelte`, `PlaylistMembersSheet.svelte`).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h900dp-xhdpi")
class PlaylistLiveGoldenTest {

    @get:Rule
    val rule = ScreenGoldenRule(accessibilitySuppressions = AtfSuppressions.sheetVeil)

    private val members = listOf(
        PlaylistFixtures.owner(),
        PlaylistMember("u2", "camille", PlaylistRole.EDITOR, null),
    )

    private fun viewer(): PlaylistModel.State {
        val page = PlaylistFixtures.page(
            rows = FakeRows(PlaylistFixtures.tracks(20)),
            meta = PlaylistFixtures.meta().copy(lastEditedBy = "camille", lastEditedAt = "2026-11-18T10:00:00"),
            role = PlaylistRole.VIEWER,
            editable = false,
            canManage = false,
            members = members,
        )
        return PlaylistModel.State(id = "pl-1", page = page, rows = page.rows, changedBy = "camille")
    }

    @Test
    fun aViewersSharedListSaysWhoChangedItAndWhereItIsFiled() {
        var opened = 0
        var refreshed = 0
        var folder = 0
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Full) {
                Box(Modifier.fillMaxSize().background(Sillon.colors.bg)) {
                    PlaylistScreen(
                        state = viewer(),
                        actions = PlaylistActions(
                            openMore = { opened++ },
                            refreshChanged = { refreshed++ },
                            folder = "Voyage",
                            openFolder = { folder++ },
                        ),
                    )
                }
            }
        }
        val c = rule.composeRule
        c.onNodeWithText("Modifié par camille · 18 nov. à 10:00").assertExists()
        rule.capture("playlist-partagee-vivante-360dp-f1.0.png")
        c.onNodeWithText("Modifiée par camille — actualiser").performClick()
        c.onNodeWithText("Dossier · Voyage").performClick()
        c.onNodeWithContentDescription("Plus d'actions : exporter, collaborateurs, renommer, supprimer")
            .performClick()
        assertEquals(listOf(1, 1, 1), listOf(refreshed, folder, opened))
    }

    @Test
    fun theCollaboratorsSayHowManyTitlesStayPrivate() {
        val base = viewer()
        val page = base.page!!.copy(meta = base.page!!.meta.copy(privateTracks = 3u))
        val state = base.copy(
            page = page,
            members = PlaylistModel.MembersUi(
                members = members,
                membersVersion = 1,
                role = PlaylistRole.VIEWER,
                canManage = false,
                admin = false,
            ),
        )
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Full) {
                Box(Modifier.fillMaxSize().background(Sillon.colors.bg)) {
                    PlaylistMembersSheet(state, PlaylistSheetActions())
                }
            }
        }
        rule.composeRule.onNodeWithText("3 titres privés ne seront pas visibles par les autres.").assertExists()
        rule.capture("playlist-collaborateurs-prives-360dp-f1.0.png")
    }
}
