package fr.neezer.mobile.feature.discovery

import androidx.compose.ui.test.junit4.v2.createComposeRule
import fr.neezer.mobile.bridge.NzForeground
import fr.neezer.mobile.designsystem.NzTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What only feeds the screen waits for it: no poll and no slide behind another app. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-xhdpi")
class BackgroundBeatTest {
    @get:Rule
    val rule = createComposeRule()

    @After
    fun back() = NzForeground.report(true)

    @Test
    fun theRecapsCardsWaitForThePerson() {
        rule.mainClock.autoAdvance = false
        var turned = 0
        rule.setContent {
            NzTheme {
                RecapScreen(
                    state = RecapModel.State(data = DiscoveryFixtures.recapDeck()),
                    actions = RecapActions(tap = { turned++ }),
                )
            }
        }
        rule.mainClock.advanceTimeBy(RecapModel.AUTO_MS / 2)
        rule.runOnUiThread { NzForeground.report(false) }
        rule.mainClock.advanceTimeBy(RecapModel.AUTO_MS * 3)
        assertEquals("nobody saw it", 0, turned)
        rule.runOnUiThread { NzForeground.report(true) }
        rule.mainClock.advanceTimeBy(RecapModel.AUTO_MS / 2)
        assertEquals("back: the card has its whole time", 0, turned)
        rule.mainClock.advanceTimeBy(RecapModel.AUTO_MS)
        assertEquals(1, turned)
    }

    @Test
    fun theDiscoveryIsNotPolledInTheBackground() {
        rule.mainClock.autoAdvance = false
        val service = FakeDiscoveryService()
        val model = ExplorerModel(
            service = service,
            player = FakePlayPort(),
            scope = CoroutineScope(Dispatchers.Unconfined),
            io = Dispatchers.Unconfined,
            toast = {},
        )
        model.load()
        rule.setContent { NzTheme { ExplorerStylesSection(model = model) } }
        rule.mainClock.advanceTimeByFrame()
        rule.runOnUiThread {
            model.chooseStyle(model.state.value.tiles.first())
            model.discover()
        }
        assertEquals(ExplorerModel.Phase.Pending, model.state.value.phase)
        rule.runOnUiThread { NzForeground.report(false) }
        val asked = service.pollReads
        rule.mainClock.advanceTimeBy(20_000)
        assertEquals("no request", asked, service.pollReads)
        rule.runOnUiThread { NzForeground.report(true) }
        rule.mainClock.advanceTimeBy(100)
        assertTrue("read at once on return", service.pollReads > asked)
    }
}
