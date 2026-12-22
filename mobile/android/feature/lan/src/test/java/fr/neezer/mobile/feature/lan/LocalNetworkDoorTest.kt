package fr.neezer.mobile.feature.lan

import android.app.Application
import android.provider.Settings
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The permission button always does something: Android's dialog, or the app's settings. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class LocalNetworkDoorTest {

    @Test
    fun onlyASecondRefusalClosesAndroidsDialog() {
        assertFalse("never asked, or swiped away", dialogIsBlocked(refusedOnce = false, rationale = false))
        assertFalse("refused once: it asks again", dialogIsBlocked(refusedOnce = true, rationale = true))
        assertTrue("refused twice", dialogIsBlocked(refusedOnce = true, rationale = false))
    }

    @Test
    fun theDoorIsThisAppsPageInTheSettings() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        openAppSettings(app)
        val opened = shadowOf(app).nextStartedActivity
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, opened.action)
        assertEquals("package:${app.packageName}", opened.dataString)
    }
}
