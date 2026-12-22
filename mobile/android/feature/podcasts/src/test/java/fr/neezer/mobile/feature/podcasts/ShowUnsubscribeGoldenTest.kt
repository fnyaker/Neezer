package fr.neezer.mobile.feature.podcasts

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.onAllNodesWithText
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

/**
 * « Se désabonner » on a show, the admin's (`Show.svelte:729`): the trash beside
 * « Exporter », and its confirmation — the question and two buttons, the app's
 * sheet. A member gets no button. Rendered and VERIFIED at 360 dp.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
class ShowUnsubscribeGoldenTest {

    @get:Rule
    val rule = ScreenGoldenRule(accessibilitySuppressions = AtfSuppressions.sheetVeil)

    private val state = ShowModel.State(
        id = "show-1",
        show = show("show-1", "Les Histoires", episodes = 12),
        loaded = 3,
        cards = (0 until 3).associateWith { episode("ep$it", title = "Épisode $it") },
    )

    private fun actions(admin: Boolean) = ShowActions(
        retry = {}, onVisible = { _, _, _ -> }, loadMore = {}, play = {}, playAll = {},
        playAt = { _, _ -> }, toggleAuto = {}, retryTranscribe = {}, toggleTranscribe = {},
        setLanguage = {}, setBacklog = {}, setBatchCount = {}, startBatch = {}, startOne = {},
        stopOne = {}, setSearchQuery = {}, retrySearch = {}, clearSearch = {}, toggleChapters = {},
        openSheet = {}, addMarker = { _, _ -> }, removeMarker = {}, openEpisode = {},
        consumeMessage = {},
        askUnsubscribe = if (admin) ({}) else null,
        export = {},
    )

    private fun host(admin: Boolean, confirm: Boolean) {
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Off) {
                Box(Modifier.fillMaxSize().background(Sillon.colors.bg)) {
                    ShowScreen(
                        state = state,
                        actions = actions(admin),
                        isAdmin = admin,
                        currentKey = null,
                        playing = false,
                        position = { 0.0 },
                    )
                    UnsubscribeSheet(visible = confirm, busy = false, onConfirm = {}, onDismiss = {})
                }
            }
        }
        rule.composeRule.waitForIdle()
    }

    @Test
    fun theAdminUnsubscribesFromMore() {
        host(admin = true, confirm = false)
        val c = rule.composeRule
        rule.capture("podcasts-emission-admin-360dp-f1.0.png")
        c.onNodeWithContentDescription("Plus d'actions sur l'émission").performClick()
        assertEquals(1, c.onAllNodesWithText("Se désabonner").fetchSemanticsNodes().size)
        rule.captureScreen("podcasts-emission-plus-360dp-f1.0.png")
        // One window left: the end-of-test accessibility check reads one root.
        c.onNodeWithText("Exporter").performClick()
        c.waitForIdle()
    }

    @Test
    fun aMemberHasNoTrash() {
        host(admin = false, confirm = false)
        val c = rule.composeRule
        c.onNodeWithContentDescription("Plus d'actions sur l'émission").performClick()
        assertEquals(1, c.onAllNodesWithText("Exporter").fetchSemanticsNodes().size)
        assertEquals(0, c.onAllNodesWithText("Se désabonner").fetchSemanticsNodes().size)
        c.onNodeWithText("Exporter").performClick()
        c.waitForIdle()
    }

    @Test
    fun theConfirmationIsTheQuestionAndTwoButtons() {
        host(admin = true, confirm = true)
        val c = rule.composeRule
        assertEquals(1, c.onAllNodesWithText("Se désabonner de ce podcast ?").fetchSemanticsNodes().size)
        assertEquals(1, c.onAllNodesWithText("Annuler").fetchSemanticsNodes().size)
        rule.capture("podcasts-se-desabonner-360dp-f1.0.png")
    }
}
