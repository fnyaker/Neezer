package fr.neezer.mobile.bridge

import android.app.Application
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import uniffi.nz_ffi.NoHandle
import uniffi.nz_ffi.NzCore

/** One foreground signal for the core and for the polls, and what a poll's beat does with it. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class NzForegroundTest {
    private class FakeCore : NzCore(NoHandle) {
        val told = mutableListOf<Boolean>()
        override fun setForeground(foreground: Boolean) {
            told += foreground
        }

        override fun refreshPlaylistsIfStale() = Unit
    }

    @After
    fun reset() {
        ForegroundWatcher.stop()
        NzForeground.report(true)
    }

    /** The process's lifecycle, moved by hand, through the watcher the app already had. */
    @Test
    fun theSignalFollowsTheAppsOwnWatcher() {
        val process = ProcessLifecycleOwner.get().lifecycle as LifecycleRegistry
        val core = FakeCore()
        process.currentState = Lifecycle.State.CREATED
        ForegroundWatcher.start(ApplicationProvider.getApplicationContext(), core)
        assertFalse("a process without a screen is not seen", NzForeground.visible.value)
        process.currentState = Lifecycle.State.RESUMED
        assertTrue(NzForeground.visible.value)
        process.currentState = Lifecycle.State.CREATED
        assertFalse(NzForeground.visible.value)
        assertEquals("the core heard the same", listOf(true, false), core.told)
    }

    @Test
    fun aBeatWaitsItsTimeOnScreenAndNoneOfItAway() = runTest {
        var beats = 0
        backgroundScope.launch {
            while (true) {
                pollBeat(1_000)
                beats++
            }
        }
        runCurrent()
        advanceTimeBy(999)
        runCurrent()
        assertEquals(0, beats)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(1, beats)

        advanceTimeBy(500)
        NzForeground.report(false)
        advanceTimeBy(3_600_000)
        runCurrent()
        assertEquals("an hour away", 1, beats)
        NzForeground.report(true)
        runCurrent()
        assertEquals("one beat at once", 2, beats)
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals("then the usual rhythm", 3, beats)
    }
}
