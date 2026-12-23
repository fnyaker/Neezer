package fr.neezer.mobile.feature.playlist

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.assertIsDisplayed
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzTheme
import fr.neezer.mobile.designsystem.NzThemeKind
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.testkit.AtfSuppressions
import fr.neezer.mobile.testkit.ScreenGoldenRule
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import uniffi.nz_ffi.LibraryTree

/**
 * The ⋯ menu's folder and car entries and « Déplacer vers », rendered and
 * VERIFIED at 360 dp (`Playlist.svelte#playlistMenu`, `MoveToFolderSheet.svelte`).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h900dp-xhdpi")
class PlaylistFolderSheetTest {

    @get:Rule
    val rule = ScreenGoldenRule(accessibilitySuppressions = AtfSuppressions.sheetVeil)

    private fun state(): PlaylistModel.State {
        val page = PlaylistFixtures.page(rows = FakeRows(PlaylistFixtures.tracks(20)))
        return PlaylistModel.State(id = "p1", page = page, rows = page.rows, more = true)
    }

    /**
     * In a folder, not pinned: the web's order, each entry one tap.
     */
    @Test
    @Config(sdk = [35], qualifiers = "w360dp-h1280dp-xhdpi")
    fun theMenuNamesTheFolderAndCarEntriesInTheWebsOrder() {
        val pressed = mutableListOf<String>()
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Full) {
                Box(Modifier.fillMaxSize().background(Sillon.colors.bg)) {
                    PlaylistMoreSheet(
                        state(),
                        PlaylistSheetActions(
                            moveToFolder = { pressed += "move" },
                            removeFromFolder = { pressed += "remove" },
                            toggleCar = { pressed += "car" },
                            tagGenre = { pressed += "genre" },
                        ),
                    )
                }
            }
        }
        val c = rule.composeRule
        val order = listOf(
            "Ajouter des titres",
            "Modifier",
            "Exporter",
            "Déplacer vers un dossier…",
            "Retirer du dossier",
            "Épingler pour la voiture",
            "Donner un genre",
            "Mélanger l'ordre des titres",
            "Collaborateurs",
        ).map { c.onNodeWithText(it).fetchSemanticsNode().boundsInRoot.top }
        assertEquals(order.sorted(), order)
        rule.capture("playlist-menu-dossier-360dp-f1.0.png")
        c.onNodeWithText("Déplacer vers un dossier…").performClick()
        c.onNodeWithText("Retirer du dossier").performClick()
        c.onNodeWithText("Épingler pour la voiture").performClick()
        assertEquals(listOf("move", "remove", "car"), pressed)
        // The sheet stops at 640 dp and scrolls: at its end, no row is cut in two
        // (one cut by the edge measures 17 dp to the check that follows a test).
        c.onNodeWithText("Supprimer la playlist").performScrollTo().assertIsDisplayed()
    }

    /** Outside the library and already pinned: no folder entry, « Retirer de la voiture ». */
    @Test
    fun aListOutsideTheLibraryHasNoFolderEntryAndAPinSaysRemove() {
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Full) {
                PlaylistMoreSheet(state(), PlaylistSheetActions(toggleCar = {}, carPinned = true))
            }
        }
        val c = rule.composeRule
        c.onNodeWithText("Déplacer vers un dossier…").assertDoesNotExist()
        c.onNodeWithText("Retirer du dossier").assertDoesNotExist()
        c.onNodeWithText("Retirer de la voiture").assertExists()
    }

    /** « Déplacer vers »: the root, the folders with their counts, the tick on the current one. */
    @Test
    fun theMoveSheetAt360() {
        val tree = PlaylistFolderModelTest.tree(folderOf = mapOf("p1" to "f1"))
        val model = PlaylistFolderModel(
            service = StaticFolders(tree),
            pins = null,
            scope = CoroutineScope(Dispatchers.Unconfined),
            toast = {},
        )
        model.start("p1")
        model.openMove()
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Full) {
                Box(Modifier.fillMaxSize().background(Sillon.colors.bg)) {
                    val s = model.state.collectAsStateValue()
                    PlaylistMoveSheet(s, "Route du soir", model)
                }
            }
        }
        val c = rule.composeRule
        c.onNodeWithContentDescription("Déplacer vers Voyage, 1 playlist").assertIsSelected()
        c.onNodeWithText("Dossier actuel · Voyage").assertExists()
        c.onNodeWithText("Nouveau dossier…").assertExists()
        rule.capture("playlist-deplacer-vers-360dp-f1.0.png")
        c.onNodeWithText("Nouveau dossier…").performClick()
        c.onNodeWithText("Créer et déplacer").assertExists()
        rule.capture("playlist-deplacer-vers-nouveau-360dp-f1.0.png")
    }

    private class StaticFolders(private val tree: LibraryTree) : PlaylistFolderService {
        override fun cached(): LibraryTree = tree
        override suspend fun tree(): LibraryTree = tree
        override suspend fun move(playlistId: String, folder: String?): LibraryTree = tree
        override suspend fun createFolder(title: String): LibraryTree = tree
    }
}

@androidx.compose.runtime.Composable
private fun <T> kotlinx.coroutines.flow.StateFlow<T>.collectAsStateValue(): T =
    this.collectAsState().value
