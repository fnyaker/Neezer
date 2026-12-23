package fr.neezer.mobile.designsystem

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** `stores.js#createToasts`, rule for rule (W17). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class ToastsTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private fun host() {
        rule.runOnUiThread { NzToasts.clear() }
        rule.setContent { NzTheme(motion = NzMotionLevel.Off) { NzToastHost() } }
        rule.mainClock.autoAdvance = false
    }

    private fun say(block: () -> Unit) {
        rule.runOnUiThread(block)
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(32)
    }

    @After
    fun empty() = rule.runOnUiThread { NzToasts.clear() }

    /** « Suivant » four times at the end of a queue piled four « Fin de la file ». */
    @Test
    fun theSameSentenceIsOnePillAndItsTimeStartsOver() {
        host()
        repeat(4) { say { NzToasts.show("Fin de la file") } }
        rule.onAllNodesWithText("Fin de la file").assertCountEquals(1)
        rule.mainClock.advanceTimeBy(2_000)
        say { NzToasts.show("Fin de la file") }
        rule.mainClock.advanceTimeBy(2_000)
        rule.onAllNodesWithText("Fin de la file").assertCountEquals(1)
        rule.mainClock.advanceTimeBy(1_000)
        rule.onAllNodesWithText("Fin de la file").assertCountEquals(0)
    }

    /** Two clears in a row: one pill, and its « Annuler » is the second's. */
    @Test
    fun theNewestActionIsTheOneThatRunsAndItStaysLongEnoughToReach() {
        host()
        val undone = mutableListOf<Int>()
        for (n in 1..2) say { NzToasts.show("File vidée", "Annuler", { undone += n }) }
        rule.mainClock.advanceTimeBy(5_500)
        rule.onNodeWithText("Annuler").performClick()
        assertEquals(listOf(2), undone)
    }

    /** A burst never pushes an « Annuler » off the screen. */
    @Test
    fun fourAtMostAndThePlainOnesGoFirst() {
        host()
        say { NzToasts.show("File vidée", "Annuler", {}) }
        for (n in 1..5) say { NzToasts.show("Échec $n") }
        rule.onNodeWithText("Annuler").assertExists()
        rule.onNodeWithText("Échec 2").assertDoesNotExist()
        for (n in 3..5) rule.onNodeWithText("Échec $n").assertExists()
    }

    /** Another account: the last one's « Annuler » would act under this one. */
    @Test
    fun anotherAccountIsLeftTheWordsNotTheActions() {
        host()
        say { NzToasts.show("Titre retiré", "Annuler", {}) }
        say { NzToasts.show("Session expirée, reconnecte-toi") }
        say { NzToasts.dropActions() }
        assertEquals(listOf("Session expirée, reconnecte-toi"), NzToasts.toasts.map { it.text })
    }
}
