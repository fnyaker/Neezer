package fr.neezer.mobile.feature.admin

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.onAllNodesWithText
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzSpacing
import fr.neezer.mobile.designsystem.NzTheme
import fr.neezer.mobile.designsystem.NzThemeKind
import fr.neezer.mobile.designsystem.Sillon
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

/**
 * « Renvoyer l'invitation » at 360 dp, as `InviteSheet.svelte` draws it: who it
 * is for and the validity the new link KEEPS, as facts — no duration chips (the
 * old sheet drew four inert ones, none selected). Rendered and VERIFIED.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
class InviteSheetGoldenTest {

    @get:Rule
    val rule = ScreenGoldenRule()

    @Test
    fun aResentInviteKeepsItsDurationAt360() {
        val model = AdminModel(
            service = FakeAdminService(),
            scope = CoroutineScope(Dispatchers.Unconfined),
            io = Dispatchers.Unconfined,
            toast = {},
            clock = { 0L },
        )
        model.open(AdminModel.SECTION_USERS)
        model.openInvite(AdminFixtures.invite())
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Off) {
                Box(Modifier.fillMaxSize().background(Sillon.colors.bg).padding(NzSpacing.m)) {
                    AdminPage(section = AdminModel.SECTION_USERS, model = model)
                }
            }
        }
        val c = rule.composeRule
        c.waitForIdle()
        assertEquals(1, c.onAllNodesWithText("Renvoyer l'invitation").fetchSemanticsNodes().size)
        assertEquals(1, c.onAllNodesWithText("7 jours").fetchSemanticsNodes().size)
        assertEquals(0, c.onAllNodesWithText("24 heures").fetchSemanticsNodes().size)
        assertEquals(0, c.onAllNodesWithText("Durée de validité").fetchSemanticsNodes().size)
        rule.capture("admin-renvoyer-invitation-360dp-f1.0.png")
    }

    @Test
    fun aNewInviteChoosesItsDurationAt360() {
        val model = AdminModel(
            service = FakeAdminService(),
            scope = CoroutineScope(Dispatchers.Unconfined),
            io = Dispatchers.Unconfined,
            toast = {},
            clock = { 0L },
        )
        model.open(AdminModel.SECTION_USERS)
        model.openInvite()
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Off) {
                Box(Modifier.fillMaxSize().background(Sillon.colors.bg).padding(NzSpacing.m)) {
                    AdminPage(section = AdminModel.SECTION_USERS, model = model)
                }
            }
        }
        val c = rule.composeRule
        c.waitForIdle()
        assertEquals(1, c.onAllNodesWithText("Inviter quelqu'un").fetchSemanticsNodes().size)
        assertEquals(1, c.onAllNodesWithText("24 heures").fetchSemanticsNodes().size)
        assertEquals(1, c.onAllNodesWithText("Durée de validité").fetchSemanticsNodes().size)
        rule.capture("admin-inviter-360dp-f1.0.png")
    }

    /** A pending invitation tapped: facts, the link unavailable, renew, revoke. */
    @Test
    fun anInvitationSheetAt360() {
        val model = AdminModel(
            service = FakeAdminService(),
            scope = CoroutineScope(Dispatchers.Unconfined),
            io = Dispatchers.Unconfined,
            toast = {},
            clock = {
                java.time.LocalDateTime.parse("2099-11-17T09:00:00")
                    .atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
            },
        )
        model.open(AdminModel.SECTION_USERS)
        model.openInviteDetail(AdminFixtures.invite())
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Off) {
                Box(Modifier.fillMaxSize().background(Sillon.colors.bg).padding(NzSpacing.m)) {
                    AdminPage(section = AdminModel.SECTION_USERS, model = model)
                }
            }
        }
        val c = rule.composeRule
        c.waitForIdle()
        assertEquals(1, c.onAllNodesWithText("Lien non disponible").fetchSemanticsNodes().size)
        // The web's `timeStyle: "short"`, and the model's clock (a fixed day).
        assertEquals(1, c.onAllNodesWithText("23 nov. 2099 à 09:00 (expire dans 6 j)").fetchSemanticsNodes().size)
        assertEquals(0, c.onAllNodesWithText("09:00:00", substring = true).fetchSemanticsNodes().size)
        assertEquals(1, c.onAllNodesWithText("Renvoyer l'invitation").fetchSemanticsNodes().size)
        assertEquals(1, c.onAllNodesWithText("Révoquer l'invitation").fetchSemanticsNodes().size)
        rule.capture("admin-invitation-360dp-f1.0.png")
    }
}
