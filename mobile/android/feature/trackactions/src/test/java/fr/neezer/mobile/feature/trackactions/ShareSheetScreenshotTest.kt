package fr.neezer.mobile.feature.trackactions

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzTheme
import fr.neezer.mobile.designsystem.NzThemeKind
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.testkit.AtfSuppressions
import fr.neezer.mobile.testkit.ScreenGoldenRule
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import uniffi.nz_ffi.ShareWaveformData
import uniffi.nz_ffi.TrackShareData

/**
 * The share sheet at a phone's 360 dp, VERIFIED: the « Lien » tab with a live
 * link (the box, « Expire… · Dernière écoute… », « Révoquer ce lien »), the
 * same tab before any link, the confirmation, « Extrait » (the timeline around
 * the playhead, the tools, the bounds) and « Fichier complet » with its three
 * formats. The tabs, the clip's tools and the footer fit 360 dp on one line each.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class ShareSheetScreenshotTest {

    @get:Rule
    val rule = ScreenGoldenRule(accessibilitySuppressions = AtfSuppressions.sheetVeil)

    private fun model(live: TrackShareData?, source: String = "deezer", playhead: Double? = null): ShareSheetModel {
        val port = ShareSheetModelTest.FakePort().apply {
            this.live = live
            // A song's shape: quiet intro, verses, a loud chorus, an outro.
            wave = ShareWaveformData(
                peaks = List(480) { i ->
                    val x = i / 480.0
                    val body = when {
                        x < 0.08 -> 0.25
                        x < 0.35 -> 0.55
                        x < 0.55 -> 0.9
                        x < 0.8 -> 0.6
                        else -> 0.35
                    }
                    (body * (0.7 + 0.3 * kotlin.math.abs(kotlin.math.sin(i * 0.9)))).toFloat()
                },
                duration = 181.0,
            )
        }
        return ShareSheetModel(
            row = TrackActionsFixtures.row(title = "Sinnerman", source = source),
            port = port,
            files = ShareFileJobs(
                scope = CoroutineScope(Dispatchers.Unconfined),
                fs = ShareSheetModelTest.FakeFs(),
                io = Dispatchers.Unconfined,
                toast = {},
                causeText = { "" },
            ),
            sharer = RecordingSharer(),
            copy = { true },
            scope = CoroutineScope(Dispatchers.Unconfined),
            io = Dispatchers.Unconfined,
            toast = {},
            causeText = { "" },
            playhead = { playhead },
        )
    }

    private fun render(model: ShareSheetModel) {
        rule.setContent(1f) {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Full) {
                Box(Modifier.fillMaxSize().background(Sillon.colors.bg)) {
                    val state by model.state.collectAsState()
                    ShareSheet(
                        model = model,
                        state = state,
                        preparing = false,
                        actions = ShareSheetActions(
                            setMode = model::setMode,
                            setFormat = model::setFormat,
                            askRevoke = model::askRevoke,
                            cancelRevoke = model::cancelRevoke,
                            setClipFormat = model::setClipFormat,
                            setSelection = model::setSelection,
                            setCursor = model::setCursor,
                            edgeToCursor = model::edgeToCursor,
                        ),
                    )
                }
            }
        }
    }

    private val live = TrackShareData(
        id = "share-abc",
        url = "https://neezer.example/t/k3J9xQ2mPq8vLw0aZr",
        expiry = "Expire le 3 janvier 2027",
        listened = "Dernière écoute le 01/12/2026",
    )

    @Test
    fun theLinkTabWithALiveLinkAt360() {
        render(model(live))
        rule.composeRule.onNodeWithText("01/12/2026", substring = true).assertExists()
        rule.composeRule.onNodeWithText("Révoquer ce lien").assertExists()
        rule.composeRule.onNodeWithText("Copier").assertExists()
        // The footer holds its two buttons on one line, inside the sheet.
        val copy = rule.composeRule.onNodeWithText("Copier").getUnclippedBoundsInRoot()
        val share = rule.composeRule.onNodeWithText("Partager le lien").getUnclippedBoundsInRoot()
        assertEquals("one footer line", copy.top.value, share.top.value, 1f)
        assertTrue("inside 360 dp", share.right.value <= 360f)
        rule.capture("partage-lien-360dp-f1.0.png")
    }

    @Test
    fun theLinkTabBeforeAnyLinkAt360() {
        render(model(null))
        rule.composeRule.onNodeWithText("Ce titre n'a pas encore de lien public.").assertExists()
        rule.composeRule.onNodeWithText("Copier").assertDoesNotExist()
        rule.composeRule.onNodeWithText("Révoquer ce lien").assertDoesNotExist()
        rule.capture("partage-sans-lien-360dp-f1.0.png")
    }

    @Test
    fun aRevocationAsksFirstAt360() {
        val model = model(live)
        render(model)
        rule.composeRule.onNodeWithText("Révoquer ce lien").performClick()
        rule.composeRule.onNodeWithText("Révoquer ce lien ?").assertExists()
        rule.composeRule.onNodeWithText("Annuler").assertExists()
        rule.capture("partage-revoquer-360dp-f1.0.png")
    }

    @Test
    fun theWholeFileTabAt360() {
        val model = model(live)
        render(model)
        rule.composeRule.onNodeWithText("Fichier complet").performClick()
        rule.composeRule.onNodeWithText("Titre complet · 3:01").assertExists()
        // The whole file has no clip to fit to (the web's `mode === "clip"`).
        rule.composeRule.onNodeWithContentDescription("Ajuster à la sélection").assertDoesNotExist()
        rule.composeRule.onNodeWithText("Original").assertIsSelected()
        rule.composeRule.onNodeWithText("MP3 320").performClick()
        rule.composeRule.waitForIdle()
        assertEquals("mp3", model.state.value.format.fmt)
        rule.composeRule.onNodeWithText("Télécharger").assertExists()
        rule.capture("partage-fichier-360dp-f1.0.png")
    }

    @Test
    fun theClipTabAt360() {
        val model = model(live, playhead = 75.0)
        render(model)
        rule.composeRule.onNodeWithText("Extrait").performClick()
        rule.composeRule.waitForIdle()
        rule.composeRule.onNodeWithText("Extrait").assertIsSelected()
        // The three tabs hold one line inside the sheet.
        val link = rule.composeRule.onNodeWithText("Lien").getUnclippedBoundsInRoot()
        val full = rule.composeRule.onNodeWithText("Fichier complet").getUnclippedBoundsInRoot()
        assertEquals("one tab line", link.top.value, full.top.value, 1f)
        assertTrue("tabs inside 360 dp", full.right.value <= 360f)
        rule.composeRule.onNodeWithText("DÉBUT").assertExists()
        rule.composeRule.onNodeWithText("0:30").assertExists() // « Durée »
        rule.composeRule.onNodeWithText("Ajuster").assertExists()
        rule.composeRule.onNodeWithText("MP3 320").assertIsSelected()
        // The tools hold one row inside the card.
        val fit = rule.composeRule.onNodeWithText("Ajuster").getUnclippedBoundsInRoot()
        assertTrue("« Ajuster » inside 360 dp", fit.right.value <= 360f)
        rule.composeRule.onNodeWithText("Télécharger").assertExists()
        assertEquals(60.0, model.state.value.clip.selection.start, 1e-9)
        rule.capture("partage-extrait-360dp-f1.0.png")
    }

    @Test
    fun anEpisodeHasNoLinkTab() {
        render(model(null, source = "podcast"))
        rule.composeRule.onNodeWithText("Lien").assertDoesNotExist()
        rule.composeRule.onNodeWithText("Extrait").assertIsSelected()
        rule.composeRule.onNodeWithText("Fichier complet").performClick()
        rule.composeRule.onNodeWithText("Épisode complet · 3:01").assertExists()
        rule.composeRule.onNodeWithText("MP3 d'origine").assertExists()
        rule.composeRule.onNodeWithText("MP3 320").assertDoesNotExist()
    }
}
