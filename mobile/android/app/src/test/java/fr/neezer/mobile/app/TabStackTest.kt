package fr.neezer.mobile.app

import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.navigation.NavGraph
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * MOBILEKT01-01: after a first install the graph's start destination is Login,
 * and `replaceStackWith(Home)` pops it. A tab change aimed at the START
 * destination then popped nothing and pushed a new entry each time: the stack
 * grew without bound. Aimed at Home (the real root) it stays at one entry.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TabStackTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun tabsNeverStackWhenTheGraphStartedOnLogin() {
        lateinit var nav: NavHostController
        rule.setContent {
            nav = rememberNavController()
            NavHost(navController = nav, startDestination = Routes.Login) {
                composable<Routes.Login> { Text("login") }
                composable<Routes.Home> { Text("home") }
                composable<Routes.Search> { Text("search") }
                composable<Routes.Library> { Text("library") }
            }
        }
        rule.runOnIdle {
            nav.navigate(Routes.Home) {
                popUpTo(nav.graph.id) { inclusive = true }
                launchSingleTop = true
            }
        }
        rule.runOnIdle {
            repeat(3) {
                nav.openTab(Tab.Rechercher)
                nav.openTab(Tab.Bibliotheque)
                nav.openTab(Tab.Accueil)
            }
        }
        rule.runOnIdle {
            val entries = nav.currentBackStack.value.count { it.destination !is NavGraph }
            assertEquals("one entry, whatever the tab changes", 1, entries)
        }
    }
}
