package fr.neezer.mobile.bridge

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * MOBILEKT01-02: with no `libnz_ffi.so` (the host JVM has none, exactly like a
 * split APK on the wrong ABI) the app must reach Aide, not die in
 * `Application.onCreate`. Before the fix `Platform`'s initialiser threw an
 * `ExceptionInInitializerError` out of `NzBridge.install`.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PlatformLoadTest {
    @Test
    fun aMissingNativeLibraryIsADegradedModeNotACrash() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        NzBridge.install(app)
        assertNull("no core without the library", NzBridge.core)
        assertFalse(Platform.ready)
        assertNotNull("Aide must be able to say why", Platform.failure)
    }
}
