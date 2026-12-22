package fr.neezer.mobile.bridge

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.isActive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A page's model across « Retour », and what a long chain of pages keeps. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class EntryModelTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private class Page(val id: Int, val scope: CoroutineScope)

    /** One back stack entry, as `NavHost` hands it to its content. */
    private class Entry : ViewModelStoreOwner {
        override val viewModelStore = ViewModelStore()
    }

    private val core = Any()
    private val stack = mutableListOf<Entry>()
    private var shown by mutableStateOf<Int?>(null)
    private val built = mutableListOf<Page>()
    private var page: Page? = null

    private fun host() = rule.setContent {
        val at = shown ?: return@setContent
        CompositionLocalProvider(LocalViewModelStoreOwner provides stack[at]) {
            androidx.compose.runtime.key(at) {
                page = rememberEntryModel(core) { scope -> Page(at, scope).also { built += it } }
            }
        }
    }

    private fun go(to: Int): Page {
        while (stack.size <= to) stack += Entry()
        shown = to
        rule.waitForIdle()
        return page!!
    }

    @Test
    fun backFindsTheSameModelStillAlive() {
        host()
        val first = go(0)
        go(1)
        assertTrue("its reads go on behind the next page", first.scope.isActive)
        assertSame(first, go(0))
        assertEquals(2, built.size)
        // The entry is popped for good.
        go(1)
        rule.runOnUiThread { stack[0].viewModelStore.clear() }
        assertFalse(first.scope.isActive)
    }

    /** Fifty artists opened in a chain hold the last eight, not fifty. */
    @Test
    fun aLongChainKeepsTheLastPagesOnly() {
        host()
        repeat(50) { go(it) }
        val alive = built.filter { it.scope.isActive }.map { it.id }
        assertEquals((50 - NzEntryModels.KEPT until 50).toList(), alive)
        // Far back, the page builds its model again.
        val old = built[3]
        assertNotSame(old, go(3))
        assertTrue(page!!.scope.isActive)
        assertEquals(NzEntryModels.KEPT, built.count { it.scope.isActive })
    }
}
