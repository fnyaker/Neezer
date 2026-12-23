package fr.neezer.mobile.bridge

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** A write outlives its screen, never its account. */
@OptIn(ExperimentalCoroutinesApi::class)
class NzWritesTest {
    @Before
    fun main() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun nobody() {
        NzWrites.accountIs(null)
        Dispatchers.resetMain()
    }

    @Test
    fun whatTheLastPersonStartedEndsWithThem() {
        val account = NzWrites.scope
        val process = NzWrites.process
        NzWrites.accountIs(null)
        val signingIn = account.launch { awaitCancellation() }
        NzWrites.accountIs("ada")
        assertTrue("an invitation signs in on this scope", signingIn.isActive)
        NzWrites.accountIs("ada")
        assertTrue("the same person read again", signingIn.isActive)

        val listener = process.launch { awaitCancellation() }
        NzWrites.accountIs("bob")
        assertTrue("ada's work is not bob's", signingIn.isCancelled)
        assertTrue("the app's own listeners stay", listener.isActive)

        val bobs = CompletableDeferred<Unit>()
        account.launch(start = CoroutineStart.UNDISPATCHED) { bobs.complete(Unit) }
        assertTrue("the scope still serves", bobs.isCompleted)
        val left = account.launch { awaitCancellation() }
        NzWrites.accountIs(null)
        assertFalse("signed out", left.isActive)
        listener.cancel()
    }
}
