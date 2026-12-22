package fr.neezer.mobile.bridge

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/** « The last action wins », for a button whose play waits for the network. */
@OptIn(ExperimentalCoroutinesApi::class)
class LateStartTest {

    /** The core's counter, and what was played under a ticket that still stood. */
    private class Core {
        var choice = 0
        val played = mutableListOf<String>()
    }

    private class Player(val core: Core, val mine: Int? = null) : LatePlayer<Player> {
        override fun atTap() = Player(core, ++core.choice)

        override fun stillChosen() = mine == null || mine == core.choice

        override fun tappedAgain() = stillChosen()

        fun play(id: String) {
            if (stillChosen()) core.played += id
        }
    }

    private val core = Core()
    private val busy = mutableListOf<String?>()
    private val failures = mutableListOf<String?>()
    private val gates = mutableMapOf<String, CompletableDeferred<Unit>>()
    private var asked = 0

    private fun LateStart<Player>.tap(id: String) =
        begin(id, Player(core), { failures += it.message }) { player ->
            asked++
            gates[id]?.await()
            player.play(id)
        }

    private fun TestScope.starts() = LateStart<Player>(this) { busy += it }

    @Test
    fun theLastTapPlaysWhateverTheOrderOfTheAnswers() = runTest {
        gates["a"] = CompletableDeferred()
        gates["b"] = CompletableDeferred()
        val starts = starts()
        starts.tap("a")
        advanceUntilIdle()
        starts.tap("b")
        advanceUntilIdle()
        gates.getValue("b").complete(Unit)
        gates.getValue("a").complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf("b"), core.played)
        assertEquals("one spinner, the last one's, then none", listOf("a", "b", null), busy)
    }

    /** Tapped again while it loads: one request, unless something else came between. */
    @Test
    fun theSameTapIsOneRequestUntilSomethingElseIsChosen() = runTest {
        gates["a"] = CompletableDeferred()
        val starts = starts()
        starts.tap("a")
        advanceUntilIdle()
        starts.tap("a")
        advanceUntilIdle()
        assertEquals(1, asked)
        core.choice++
        starts.tap("a")
        advanceUntilIdle()
        assertEquals(2, asked)
        gates.getValue("a").complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf("a"), core.played)
    }

    /** A failure is told only to who still waits for it. */
    @Test
    fun aFailureAfterAnotherChoiceIsSilent() = runTest {
        val starts = starts()
        gates["a"] = CompletableDeferred()
        starts.tap("a")
        advanceUntilIdle()
        core.choice++
        gates.getValue("a").completeExceptionally(IllegalStateException("late"))
        advanceUntilIdle()
        gates["b"] = CompletableDeferred<Unit>().apply { completeExceptionally(IllegalStateException("told")) }
        starts.tap("b")
        advanceUntilIdle()
        assertEquals(listOf<String?>("told"), failures)
        assertEquals(null, busy.last())
    }
}
