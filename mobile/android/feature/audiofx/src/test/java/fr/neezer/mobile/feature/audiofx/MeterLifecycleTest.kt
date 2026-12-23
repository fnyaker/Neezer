package fr.neezer.mobile.feature.audiofx

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The meter runs while its card is seen: never behind a dark screen. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MeterLifecycleTest {
    @get:Rule
    val rule = createComposeRule()

    @Test
    fun theMeterStopsWithTheScreenAndComesBackWithIt() {
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry(this)
        }
        rule.runOnUiThread { owner.lifecycle.currentState = Lifecycle.State.RESUMED }
        val backend = FakeAudioFx()
        val model = AudioFxModel(backend)
        rule.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) { MeterWhileSeen(model) }
        }
        rule.waitForIdle()
        assertEquals(true, backend.meterSubscribed)
        rule.runOnUiThread { owner.lifecycle.currentState = Lifecycle.State.CREATED }
        rule.waitForIdle()
        assertEquals("screen off", false, backend.meterSubscribed)
        val asked = backend.requests
        rule.mainClock.advanceTimeBy(500)
        assertEquals("no frame, no reading", asked, backend.requests)
        rule.runOnUiThread { owner.lifecycle.currentState = Lifecycle.State.RESUMED }
        rule.waitForIdle()
        assertEquals(2, backend.subscribeCalls)
    }
}
