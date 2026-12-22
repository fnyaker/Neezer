package fr.neezer.mobile.feature.admin

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import fr.neezer.mobile.designsystem.NzMotionLevel
import fr.neezer.mobile.designsystem.NzSpacing
import fr.neezer.mobile.designsystem.NzTheme
import fr.neezer.mobile.designsystem.NzThemeKind
import fr.neezer.mobile.designsystem.Sillon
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

/**
 * « Comptes » at 360 dp, as `AdminUsers.svelte` draws its phone cards: the count
 * line in mono capitals over the two actions, the filter pills with their KNOWN
 * counts, then hairline-separated cards (role and state with their glyphs, the
 * last connection; an invitation says when it was created). Rendered and VERIFIED.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], qualifiers = "w360dp-h800dp-xhdpi")
class AdminUsersGoldenTest {

    @get:Rule
    val rule = ScreenGoldenRule()

    @Test
    fun theAccountsAsTheWebsPhoneCardsAt360() {
        // « il y a 17 j » whatever today is: the logins are dated FROM today (a
        // fixed date had the golden drift to « il y a 1 mois » in a month).
        val login = java.time.LocalDateTime.now().minusDays(17).minusHours(3).withNano(0).toString()
        val service = FakeAdminService().apply {
            page = AdminFixtures.usersPage(
                users = listOf(
                    AdminFixtures.user(id = "u-1", name = "Nadia", admin = true, lastLogin = login),
                    AdminFixtures.user(id = "u-2", name = "Léo", lastLogin = login),
                ),
            )
        }
        val model = AdminModel(
            service = service,
            scope = CoroutineScope(Dispatchers.Unconfined),
            io = Dispatchers.Unconfined,
            toast = {},
            clock = { 0L },
        )
        model.open(AdminModel.SECTION_USERS)
        rule.setContent {
            NzTheme(kind = NzThemeKind.Encre, motion = NzMotionLevel.Off) {
                Box(Modifier.fillMaxSize().background(Sillon.colors.bg).padding(NzSpacing.m)) {
                    AdminPage(section = AdminModel.SECTION_USERS, model = model)
                }
            }
        }
        val c = rule.composeRule
        c.waitForIdle()
        // « Tous » counts the 3 accounts and the 1 invitation; « Actifs » shows
        // no number while one account is still unloaded (2 of 3).
        c.onNodeWithText("4").assertExists()
        assertEquals(1, c.onAllNodesWithText("INVITATIONS EN ATTENTE").fetchSemanticsNodes().size)
        assertEquals(1, c.onAllNodesWithText("VOUS").fetchSemanticsNodes().size)
        c.onNodeWithText("Invitation créée", substring = true).assertExists()
        val card = c.onNodeWithContentDescription("Ouvrir le compte de Léo").getUnclippedBoundsInRoot()
        val height = (card.bottom - card.top).value
        println("MEASURE comptes: carte=${height}dp")
        assertTrue("a card is at least the SPA's 88 dp ($height)", height >= 88f - 0.5f)
        rule.capture("admin-comptes-360dp-f1.0.png")
    }
}
