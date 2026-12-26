package fr.neezer.mobile.feature.playlist

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzTheme
import fr.neezer.mobile.designsystem.NzThemeKind
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.testkit.ScreenGoldenRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * The playlist, rendered and VERIFIED: twenty rows at 360 dp (plan T3's matrix).
 *
 * T3 replaced MB9's write-only captures with this golden: the row is the unit
 * the owner's playlist page is made of, and a title that grows or a duration
 * that drifts is a regression the comparison catches at 1 dp. Robolectric draws
 * the real [PlaylistScreen] over [PlaylistFixtures]'s rows (worker rule 7).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h900dp-xhdpi")
class PlaylistGoldenTest {

    @get:Rule
    val rule = ScreenGoldenRule()

    @Test
    fun twentyRowsAt360() {
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Full) {
                Box(Modifier.fillMaxSize().background(Sillon.colors.bg)) {
                    PlaylistScreen(
                        state = twentyRows(),
                        // The app hands every row its heart and « + » (`PlaylistEntry`).
                        actions = PlaylistActions(add = {}, like = {}),
                        wide = false,
                    )
                }
            }
        }
        val top = rule.composeRule.onNodeWithText(PlaylistFixtures.track(0).title).fetchSemanticsNode().boundsInRoot.top
        println("MEASURE n21 playlist: premier titre a ${top / 2} dp")
        rule.capture("playlist-liste-20-360dp-f1.0.png")
    }

    /** « Reprendre », where it goes on, « Depuis le début », in the three themes. */
    @Test
    fun aPlaylistLeftOnTheWay() {
        var kind by mutableStateOf(NzThemeKind.Encre)
        val state = twentyRows().copy(
            left = uniffi.nz_ffi.PlaylistLeft(12u, 95u, "Un titre assez long pour manquer de place ici"),
            offered = true,
        )
        rule.setContent {
            NzTheme(kind = kind, motion = NzMotionLevel.Full) {
                Box(Modifier.fillMaxSize().background(Sillon.colors.bg)) {
                    PlaylistScreen(state = state, actions = PlaylistActions(add = {}, like = {}), wide = false)
                }
            }
        }
        for (theme in NzThemeKind.entries) {
            kind = theme
            rule.composeRule.waitForIdle()
            rule.composeRule.onNodeWithText("Reprendre").assertExists()
            rule.composeRule.onNodeWithText("1:35").assertExists()
            rule.capture("playlist-reprendre-360dp-${theme.name.lowercase()}.png")
        }
    }

    /** Edit mode: the grip, « Monter » / « Descendre », the sleeve, « Retirer », every other row on `--s2`. */
    @Test
    fun theEditModeAt360() {
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Full) {
                Box(Modifier.fillMaxSize().background(Sillon.colors.bg)) {
                    PlaylistScreen(state = twentyRows().copy(editing = true), actions = PlaylistActions(), wide = false)
                }
            }
        }
        rule.capture("playlist-edition-360dp-f1.0.png")
    }

    /** The name and the description, edited in the band. */
    @Test
    fun theRenameAt360() {
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Full) {
                Box(Modifier.fillMaxSize().background(Sillon.colors.bg)) {
                    PlaylistScreen(
                        state = twentyRows().copy(editingMeta = true, draftTitle = "Route du soir"),
                        actions = PlaylistActions(),
                        wide = false,
                    )
                }
            }
        }
        rule.capture("playlist-renommer-360dp-f1.0.png")
    }

    /** The suggestions are rows of the list: heart, « + », the same margins. */
    @Test
    fun theSuggestionsAreTitles() {
        val some = PlaylistFixtures.page(rows = FakeRows(PlaylistFixtures.tracks(3)))
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Full) {
                Box(Modifier.fillMaxSize().background(Sillon.colors.bg)) {
                    PlaylistScreen(
                        state = PlaylistModel.State(
                            id = "pl-1",
                            page = some,
                            rows = some.rows,
                            recs = RecsUi.Ready((30..34).map(PlaylistFixtures::track)),
                        ),
                        actions = PlaylistActions(add = {}, like = {}),
                        wide = false,
                    )
                }
            }
        }
        rule.composeRule.onNodeWithContentDescription("Ajouter Titre 30 à la playlist").assertExists()
        rule.capture("playlist-suggestions-360dp.png")
    }

    @Test
    @Config(sdk = [35], qualifiers = "w360dp-h900dp-xhdpi", fontScale = 1.3f)
    fun theHeadAt130Percent() = head(1.3f)

    @Test
    @Config(sdk = [35], qualifiers = "w360dp-h900dp-xhdpi", fontScale = 2f)
    fun theHeadAt200Percent() = head(2f)

    /** What stands above the first title (N21): it was under the mini player at 360 dp. */
    private fun head(scale: Float) {
        rule.setContent(scale) {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Full) {
                Box(Modifier.fillMaxSize().background(Sillon.colors.bg)) {
                    PlaylistScreen(state = twentyRows(), actions = PlaylistActions(add = {}, like = {}), wide = false)
                }
            }
        }
        rule.capture("playlist-entete-360dp-f$scale.png")
    }

    /** Twenty rows, editable, with the owner's name in the band. */
    /**
     * The import's first screen as `Import.svelte`'s `.intro`: the title, the
     * field and « Importer » on ONE row, the four sources. No paragraph telling
     * what the screen does (rule 5): it said « Colle le lien d'une playlist
     * qu'on t'a partagée… » over four lines at 360 dp.
     */
    @Test
    fun importAt360() {
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Full) {
                Box(Modifier.fillMaxSize().background(Sillon.colors.bg)) {
                    ImportPhases(state = ImportModel.State(), modifier = Modifier.fillMaxSize())
                }
            }
        }
        rule.composeRule.onNodeWithText("Colle le lien", substring = true).assertDoesNotExist()
        val field = rule.composeRule.onNodeWithText("https://open.spotify.com/playlist/…").fetchSemanticsNode().boundsInRoot
        val button = rule.composeRule.onNodeWithText("Importer").fetchSemanticsNode().boundsInRoot
        // The field and the button share a line, as on the web.
        org.junit.Assert.assertTrue("same row: $field / $button", button.top < field.bottom && field.top < button.bottom)
        rule.capture("playlist-import-360dp-f1.0.png")
    }

    private fun twentyRows(): PlaylistModel.State {
        val page = PlaylistFixtures.page(
            rows = FakeRows(PlaylistFixtures.tracks(20)),
            members = listOf(
                PlaylistFixtures.owner(),
                uniffi.nz_ffi.PlaylistMember("u2", "camille", uniffi.nz_ffi.PlaylistRole.EDITOR, null),
            ),
        )
        return PlaylistModel.State(
            id = "pl-1",
            page = page,
            rows = page.rows,
            recs = RecsUi.Ready(listOf(PlaylistFixtures.track(9_000), PlaylistFixtures.track(9_001))),
        )
    }
}
