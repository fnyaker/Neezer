package fr.neezer.mobile.feature.setup

import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** The app's own update: its real progress, and a file that is never fetched twice. */
@OptIn(ExperimentalCoroutinesApi::class)
class UpdaterTest {

    private class Host : UpdateHost {
        val gate = CompletableDeferred<Unit>()
        var progress: (Int) -> Unit = {}
        var fetches = 0
        var allowed = true
        val opened = mutableListOf<String>()

        override suspend fun fetch(progress: (Int) -> Unit): File {
            fetches++
            this.progress = progress
            gate.await()
            return File("neezer.apk")
        }

        override suspend fun verify(apk: File) = UpdateDecision.Install

        override fun canInstall() = allowed

        override fun openInstaller(apk: File) {
            opened += "installer"
        }

        override fun openPermission() {
            opened += "permission"
        }
    }

    private val host = Host()
    private val visible = MutableStateFlow(true)

    private fun TestScope.updater() =
        Updater(backgroundScope, host, visible, UnconfinedTestDispatcher(testScheduler))

    @Test
    fun theProgressIsTheDownloads() = runTest(UnconfinedTestDispatcher()) {
        val updater = updater()
        updater.start()
        assertEquals(UpdateEvent.Download(0.0), updater.event.value)
        host.progress(42)
        assertEquals(UpdateEvent.Download(0.42), updater.event.value)
        updater.start()
        assertEquals("a second tap is the same download", 1, host.fetches)
        host.gate.complete(Unit)
        assertEquals(listOf("installer"), host.opened)
        updater.forgetEnded()
        assertNull(updater.event.value)
    }

    /** The phone pocketed meanwhile: Android would drop the installer; it waits for the return. */
    @Test
    fun aFileThatLandsInTheBackgroundIsInstalledOnReturn() = runTest(UnconfinedTestDispatcher()) {
        val updater = updater()
        updater.start()
        visible.value = false
        host.gate.complete(Unit)
        assertEquals(emptyList<String>(), host.opened)
        updater.forgetEnded()
        assertEquals("still owed", UpdateEvent.Download(1.0), updater.event.value)
        visible.value = true
        assertEquals(listOf("installer"), host.opened)
        visible.value = false
        visible.value = true
        assertEquals("once", listOf("installer"), host.opened)
    }

    /** Refused, then allowed: the verified file is still there. */
    @Test
    fun aRefusedPermissionKeepsTheFile() = runTest(UnconfinedTestDispatcher()) {
        host.allowed = false
        val updater = updater()
        updater.start()
        host.gate.complete(Unit)
        assertEquals(UpdateEvent.Permission, updater.event.value)
        visible.value = false
        visible.value = true
        assertEquals(UpdateEvent.Error("permission"), updater.event.value)
        host.allowed = true
        updater.start()
        assertEquals(listOf("permission", "installer"), host.opened)
        assertEquals("~10 MB, once", 1, host.fetches)
    }
}
