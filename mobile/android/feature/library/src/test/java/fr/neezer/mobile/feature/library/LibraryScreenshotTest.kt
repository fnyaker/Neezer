package fr.neezer.mobile.feature.library

import androidx.compose.foundation.background
import fr.neezer.mobile.designsystem.NZ_TRACK_HEADS_TAG
import org.junit.Assert.assertTrue
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.test.performTouchInput
import fr.neezer.mobile.bridge.ScreenState
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzSpacing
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
import uniffi.nz_ffi.LibraryTree

/**
 * The library list, rendered and VERIFIED: a 60-character title and a long
 * artist line, at 360 and 412 dp and at the 1.0 and 1.3 font scales (plan T3's
 * matrix).
 *
 * T3 replaced MB8's write-only captures with these goldens: the long title is
 * the state a golden has to freeze, because that is where a row clips. S2's own
 * page-margin and list-tail assertions stay below — T3 adds the pixels, it does
 * not duplicate S2's geometry.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h900dp-xhdpi")
class LibraryGoldenTest {

    /**
     * The one suppression: [NzSheet]'s tap-anywhere veil is a full-window
     * clickable with no speakable text (ATF's `SpeakableTextPresentCheck`) — a
     * real finding in the design system's file, shared by every sheet, whose fix
     * is not this lot's. The sort sheet is the only screen here that opens one;
     * the matcher is the exact shape of that node, never a global mute.
     */
    @get:Rule
    val rule = ScreenGoldenRule(accessibilitySuppressions = AtfSuppressions.sheetVeil)

    @Test
    fun longTitlesAt360() = shot(360, 1.0f)

    @Test
    @Config(sdk = [34], qualifiers = "w360dp-h900dp-xhdpi", fontScale = 1.3f)
    fun longTitlesAt360At130Percent() = shot(360, 1.3f)

    @Test
    @Config(sdk = [34], qualifiers = "w412dp-h900dp-xhdpi")
    fun longTitlesAt412() = shot(412, 1.0f)

    @Test
    @Config(sdk = [34], qualifiers = "w412dp-h900dp-xhdpi", fontScale = 1.3f)
    fun longTitlesAt412At130Percent() = shot(412, 1.3f)

    private fun shot(width: Int, scale: Float) {
        // The app's wiring: every favourite row carries its heart and its « + »
        // (`LibraryEntry` hands both), so the golden draws what a person sees.
        render(longTitlesState(), scale) {
            LibraryScreen(state = longTitlesState(), actions = LibraryActions(add = {}, like = {}))
        }
        rule.capture("library-bibliotheque-liste-${width}dp-f$scale.png")
    }

    /**
     * « Titres » is the web's `<TrackList numbered headers />`: « # » over the
     * numbers, « TITRE » over the names, row 1 numbered 1, and the heart of a
     * favourite in the heart's ink. Fails on the old screen (no headings, no
     * numbers).
     */
    @Test
    fun theFavouritesAreNumberedUnderTheirHeadings() {
        render(favoritesState()) {
            LibraryScreen(state = favoritesState(), actions = LibraryActions(add = {}, like = {}))
        }
        rule.composeRule.onNodeWithTag(NZ_TRACK_HEADS_TAG).assertExists()
        rule.composeRule.onNodeWithText("1", useUnmergedTree = true).assertExists()
        rule.composeRule.onAllNodesWithContentDescription("Retirer Ouverture 0 des favoris").assertCountEquals(1)
        val heads = rule.composeRule.onNodeWithTag(NZ_TRACK_HEADS_TAG).getUnclippedBoundsInRoot()
        val one = rule.composeRule.onNodeWithText("1", useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertTrue("the headings sit above row 1", heads.bottom.value <= one.top.value + 0.5f)
        val title = rule.composeRule.onNodeWithText("TITRE", useUnmergedTree = true).getUnclippedBoundsInRoot()
        val name = rule.composeRule.onNodeWithText("Ouverture 0", useUnmergedTree = true).getUnclippedBoundsInRoot()
        // 8 + 44 + 8 dp: « TITRE » starts over the sleeve, 40 + 12 dp before the name.
        assertEquals("« TITRE » starts over the sleeve", name.left.value - 52f, title.left.value, 1f)
    }

    /**
     * La feuille de tri ouverte, sur la porte touchée : c'est ce qu'une personne
     * voit après son tap, donc ce qu'un golden doit figer — six lignes, la coche
     * sur l'ordre courant, l'interrupteur « Décroissant », dans les deux thèmes.
     */
    @Test
    fun theSortSheetAt360() = sortSheetShot(NzThemeKind.Encre, "encre")

    @Test
    fun theSortSheetOnPapierAt360() = sortSheetShot(NzThemeKind.Papier, "papier")

    /** « Musique | Podcasts » (`LibraryNav.svelte`'s `.cat-group`), the music world. */
    @Test
    fun theWorldSelectorOnMusicAt360() = worldShot(LibraryWorld.Music, "musique")

    /** The podcasts world: same head, the selector, « Abonnements », the shows. */
    @Test
    fun theWorldSelectorOnPodcastsAt360() = worldShot(LibraryWorld.Podcasts, "podcasts")

    /**
     * Lot D2b: the favourites' export sheet as a person gets it after « Exporter »
     * — « Exporter », « « Favoris » », Service / Audio / Liste and NO « Lien », the
     * server's formats — at 360 dp and 1.3, the worst width and the biggest type.
     */
    @Test
    @Config(sdk = [34], qualifiers = "w360dp-h900dp-xhdpi", fontScale = 1.3f)
    fun theFavouritesExportSheetAt360At130Percent() {
        val model = fr.neezer.mobile.feature.playlist.ExportModel(
            service = FakeExportService(),
            sharer = FakeSharer(),
            scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined),
            io = kotlinx.coroutines.Dispatchers.Unconfined,
            toast = { _, _ -> },
        )
        model.open(fr.neezer.mobile.feature.playlist.ExportTarget.Favorites)
        val export = model.state.value
        render(favoritesState(), 1.3f) {
            LibraryScreen(
                state = favoritesState(),
                actions = LibraryActions(add = {}, like = {}),
                export = export,
                exportActions = model.flow.actions(),
            )
        }
        rule.composeRule.waitForIdle()
        rule.capture("library-favoris-export-360dp-f1.3.png")
    }

    /**
     * « Télécharger le ZIP » running for the favourites: the chosen format kept,
     * the rows still, one progress line (« 13 Mo reçus ») and « Annuler » — at
     * 360 dp and 1.3, where the line and the button share one row.
     */
    @Test
    @Config(sdk = [34], qualifiers = "w360dp-h900dp-xhdpi", fontScale = 1.3f)
    fun theFavouritesZipRunningAt360At130Percent() {
        val model = fr.neezer.mobile.feature.playlist.ExportModel(
            service = FakeExportService(),
            sharer = FakeSharer(),
            scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined),
            io = kotlinx.coroutines.Dispatchers.Unconfined,
            toast = { _, _ -> },
        )
        model.open(fr.neezer.mobile.feature.playlist.ExportTarget.Favorites)
        val export = model.state.value
        val archive = fr.neezer.mobile.feature.playlist.ArchiveJob(
            target = fr.neezer.mobile.feature.playlist.ExportTarget.Favorites,
            fmt = "opus320",
            fileName = "Favoris.zip",
            bytes = 13L * 1024 * 1024,
        )
        render(favoritesState(), 1.3f) {
            LibraryScreen(
                state = favoritesState(),
                actions = LibraryActions(add = {}, like = {}),
                export = export,
                exportActions = model.flow.actions(),
                archive = archive,
            )
        }
        rule.composeRule.waitForIdle()
        rule.capture("library-favoris-export-zip-360dp-f1.3.png")
    }

    private fun worldShot(world: LibraryWorld, name: String) {
        rule.setContent(1f) {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Full) {
                Box(Modifier.fillMaxSize().background(Sillon.colors.bg)) {
                    LibraryScreen(
                        state = favoritesState(),
                        actions = LibraryActions(),
                        world = world,
                        podcasts = {
                            Box(
                                Modifier
                                    .fillMaxSize()
                                    .padding(NzSpacing.pageX),
                            ) {
                                androidx.compose.material3.Text(
                                    "Les émissions",
                                    style = Sillon.type.body,
                                    color = Sillon.colors.dim,
                                )
                            }
                        },
                    )
                }
            }
        }
        rule.composeRule.waitForIdle()
        rule.capture("library-bibliotheque-monde-360dp-f1.0-$name.png")
    }

    private fun sortSheetShot(kind: NzThemeKind, name: String) {
        rule.setContent(1f) {
            NzTheme(kind = kind, motion = NzMotionLevel.Full) {
                Box(Modifier.fillMaxSize().background(Sillon.colors.bg)) {
                    LibraryScreen(state = favoritesState(), actions = LibraryActions())
                }
            }
        }
        rule.composeRule
            .onNodeWithContentDescription("Trier les favoris — Ordre d'origine, croissant")
            .performClick()
        rule.composeRule.waitForIdle()
        rule.capture("library-bibliotheque-tri-360dp-f1.0-$name.png")
    }

    /**
     * « Téléchargés » (`Library.svelte`'s `downloaded` leaf): « Tout lire », the
     * search that counts them and the rows. Fails on the old screen (no
     * such leaf in the strip).
     */
    @Test
    fun theDownloadedLeafAt360() {
        val state = favoritesState().copy(
            leaf = LibraryLeaf.Downloaded,
            downloaded = ScreenState.Ready(FakeRows(LibraryFixtures.rows(5))),
        )
        render(state)
        rule.composeRule.onNodeWithText("Tout lire").assertExists()
        // `TrackBrowser`'s search and sort, as the web draws them over the list.
        rule.composeRule.onNodeWithText("Rechercher dans 5 titres…").assertExists()
        rule.composeRule.onNodeWithContentDescription("Trier les téléchargements — Ordre d'origine, croissant").assertExists()
        rule.capture("library-telecharges-360dp-f1.0.png")
    }

    /** Nothing on the device: « Rien hors-ligne », and « Explorer » to go find some. */
    @Test
    fun theDownloadedLeafEmptyAt360() {
        val state = favoritesState().copy(
            leaf = LibraryLeaf.Downloaded,
            downloaded = ScreenState.Ready(FakeRows(emptyList())),
        )
        render(state)
        rule.composeRule.onNodeWithText("Rien hors-ligne").assertExists()
        rule.composeRule.onNodeWithText("Explorer").assertExists()
        assertEquals(0, rule.composeRule.onAllNodesWithText("Tout lire").fetchSemanticsNodes().size)
        rule.capture("library-telecharges-vide-360dp-f1.0.png")
    }

    /**
     * « Indisponibles » (`UnavailableList.svelte` on a phone): the bar's box and
     * count, each row's box, the dead mark, « artiste · durée · dans … » and
     * « Remplacer ». Then two ticked and the button armed.
     */
    @Test
    fun theUnavailableLeafAt360() {
        render(deadState())
        rule.composeRule.onNodeWithText("4 titres").assertExists()
        rule.composeRule.onNodeWithText("Ascenseur · 3:00 · dans Voyage, Été").assertExists()
        assertEquals(4, rule.composeRule.onAllNodesWithText("Remplacer").fetchSemanticsNodes().size)
        rule.capture("library-indisponibles-360dp-f1.0.png")
    }

    @Test
    fun theUnavailableLeafArmedAt360() {
        render(deadState().copy(deadSelected = setOf("k-0", "k-2"), deadConfirming = true))
        rule.composeRule.onNodeWithText("2 sélectionnés").assertDoesNotExist()
        rule.composeRule.onNodeWithText("Supprimer 2 titres").assertExists()
        rule.composeRule.onNodeWithText("Annuler").assertExists()
        rule.capture("library-indisponibles-confirmer-360dp-f1.0.png")
    }

    /**
     * The « + » menu as the web's (`Library.svelte#addMenu`): « Importer des
     * fichiers audio » and, for an administrator, « Synchroniser depuis Deezer ».
     * Fails on the old sheet (neither item).
     */
    @Test
    fun theAddMenuOfAnAdministratorAt360() {
        render(favoritesState()) {
            LibraryScreen(
                state = favoritesState(),
                actions = LibraryActions(importFiles = {}, syncDeezer = {}),
            )
        }
        rule.composeRule.onNodeWithContentDescription("Ajouter à la bibliothèque").performClick()
        rule.composeRule.onNodeWithText("Importer des fichiers audio").assertExists()
        rule.composeRule.onNodeWithText("Synchroniser depuis Deezer").assertExists()
        rule.capture("library-ajouter-admin-360dp-f1.0.png")
    }

    /** A person who is not an administrator has no sync to start. */
    @Test
    fun theAddMenuHidesTheSyncFromAPerson() {
        render(favoritesState()) {
            LibraryScreen(state = favoritesState(), actions = LibraryActions(importFiles = {}))
        }
        rule.composeRule.onNodeWithContentDescription("Ajouter à la bibliothèque").performClick()
        rule.composeRule.onNodeWithText("Importer des fichiers audio").assertExists()
        rule.composeRule.onNodeWithText("Synchroniser depuis Deezer").assertDoesNotExist()
    }

    /**
     * An upload running (rule 2): « Import… 2 / 5 » over its bar under the head,
     * and the « + » disabled; « Mes fichiers » empty offers the import itself.
     */
    @Test
    fun anUploadSaysSoUnderTheHeadAt360() {
        val state = favoritesState().copy(
            leaf = LibraryLeaf.Local,
            local = ScreenState.Ready(FakeRows(emptyList())),
        )
        render(state) {
            LibraryScreen(
                state = state,
                actions = LibraryActions(importFiles = {}),
                imports = LibraryImports.State(upload = LibraryImports.Upload(2, 5)),
            )
        }
        rule.composeRule.onNodeWithText("Import… 2 / 5").assertExists()
        rule.composeRule.onNodeWithText("Importer des fichiers").assertExists()
        rule.composeRule.onNodeWithText("Tout lire").assertDoesNotExist()
        rule.capture("library-import-en-cours-360dp-f1.0.png")
    }

    private fun deadState() = favoritesState().copy(
        leaf = LibraryLeaf.Unavailable,
        unavailable = ScreenState.Ready(
            FakeRows(
                listOf(
                    LibraryFixtures.row("Ouverture", 0),
                    LibraryFixtures.row("Sinnerman", 1, "Nina Simone"),
                    LibraryFixtures.row("Une chanson au titre bien trop long pour la ligne", 2),
                    LibraryFixtures.row("Le matin", 3, "June"),
                ).map { it.copy(unavailable = true) },
            ),
        ),
        unavailablePlaces = listOf("Voyage, Été", "", "Route, Dimanche matin, Cuisine", ""),
    )

    /**
     * No playlist and no folder: the empty card offers « Nouvelle playlist » (the
     * web's button), and the tap opens the same sheet as the « + » menu. Fails
     * on the old screen (a title and nothing to do).
     */
    @Test
    fun noPlaylistOffersToCreateOne() {
        val empty = favoritesState().copy(
            leaf = LibraryLeaf.Playlists,
            tree = ScreenState.Ready(LibraryTree(folders = emptyList(), playlists = emptyList(), sections = emptyList())),
        )
        render(empty) { LibraryScreen(state = empty, actions = LibraryActions()) }
        rule.composeRule.onNodeWithText("Aucune playlist").assertExists()
        rule.composeRule.onNodeWithText("Nouvelle playlist").performClick()
        rule.composeRule.waitForIdle()
        rule.composeRule.onNodeWithText("Créer").assertExists()
        rule.capture("library-playlists-vide-360dp-f1.0.png")
    }

    private fun render(
        state: LibraryModel.State,
        fontScale: Float = 1f,
        content: @Composable () -> Unit = { LibraryScreen(state = state, actions = LibraryActions()) },
    ) {
        rule.setContent(fontScale) {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Full) {
                Box(Modifier.fillMaxSize().background(Sillon.colors.bg)) { content() }
            }
        }
    }

    /**
     * The matrix's state: twelve rows, the first with a 60-character title and a
     * four-name artist line — the worst case an 8 000-row library puts in a row.
     */
    private fun longTitlesState(): LibraryModel.State {
        val rows = listOf(
            LibraryFixtures.row(
                title = "L'homme qui marchait sur les toits de la ville endormie avant l'aube",
                position = 0,
                artists = "Ascenseur, June, Nina Simone, Orchestre de la nuit",
            ),
        ) + (1 until 12).map { index ->
            LibraryFixtures.row(
                title = if (index % 2 == 0) "Ouverture $index" else "Sinnerman $index",
                position = index,
                artists = "Ascenseur",
            )
        }
        return LibraryModel.State(
            leaf = LibraryLeaf.Favorites,
            favorites = ScreenState.Ready(FakeRows(rows)),
            artists = ScreenState.Ready(LibraryFixtures.artists()),
            albums = ScreenState.Ready(LibraryFixtures.albums()),
            tree = ScreenState.Ready(LibraryFixtures.tree()),
            local = ScreenState.Ready(FakeRows(rows.take(3))),
            unavailable = ScreenState.Ready(FakeRows(emptyList())),
            dislikes = ScreenState.Ready(FakeRows(emptyList())),
            usage = LibraryFixtures.usage(),
            foldersSupported = true,
        )
    }

    /**
     * S2 : la Bibliothèque commence à 20 dp et sa liste s'arrête 40 dp avant le
     * bas (la coquille fournit l'inset ; la liste n'ajoute plus 128 dp de vide).
     */
    @Test
    fun thePageMarginAndTheListTail() {
        render(favoritesState(count = 60))
        rule.composeRule.waitForIdle()
        val head = rule.composeRule.onNodeWithTag(LIBRARY_HEAD_TAG).getUnclippedBoundsInRoot()
        println("MEASURE s2 bibliotheque: head.top=${head.top.value}dp")
        assertEquals("la page commence à 20 dp", 20f, head.top.value, 1f)

        rule.composeRule.onNodeWithTag(LIBRARY_LIST_TAG).performScrollToNode(hasText("Sinnerman 59"))
        rule.composeRule.onNodeWithTag(LIBRARY_LIST_TAG).performTouchInput { swipeUp() }
        rule.composeRule.waitForIdle()
        val last = rule.composeRule
            .onNode(hasText("Sinnerman 59") and hasClickAction())
            .getUnclippedBoundsInRoot()
        val root = rule.composeRule.onRoot().getUnclippedBoundsInRoot()
        println(
            "MEASURE s2 bibliotheque tail: last.bottom=${last.bottom.value}dp " +
                "root.bottom=${root.bottom.value}dp",
        )
        assertEquals(
            "la liste s'arrête 40 dp au-dessus du bas",
            40f,
            root.bottom.value - last.bottom.value,
            1f,
        )
    }

    private fun favoritesState(count: Int = 12) = LibraryModel.State(
        leaf = LibraryLeaf.Favorites,
        favorites = ScreenState.Ready(FakeRows(LibraryFixtures.rows(count))),
        artists = ScreenState.Ready(LibraryFixtures.artists()),
        albums = ScreenState.Ready(LibraryFixtures.albums()),
        tree = ScreenState.Ready(LibraryFixtures.tree()),
        local = ScreenState.Ready(FakeRows(LibraryFixtures.rows(3))),
        unavailable = ScreenState.Ready(FakeRows(emptyList())),
        dislikes = ScreenState.Ready(FakeRows(listOf(LibraryFixtures.row("Trop fort", 0, "Bruit")))),
        usage = LibraryFixtures.usage(),
        foldersSupported = true,
    )
}
