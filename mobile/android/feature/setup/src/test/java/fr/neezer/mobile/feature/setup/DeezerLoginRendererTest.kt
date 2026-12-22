package fr.neezer.mobile.feature.setup

import android.app.Activity
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowToast

/** The login page's process killed by Android: the screen closes and says it, the app lives. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class DeezerLoginRendererTest {

    private fun webView(view: View): WebView? = when (view) {
        is WebView -> view
        is ViewGroup -> (0 until view.childCount).firstNotNullOfOrNull { webView(view.getChildAt(it)) }
        else -> null
    }

    @Test
    fun aDeadRendererClosesTheScreenAndSaysSo() {
        val controller = Robolectric.buildActivity(DeezerLoginActivity::class.java).setup()
        val activity = controller.get()
        val page = webView(activity.window.decorView)!!
        assertTrue("unanswered, Android kills the app", shadowOf(page).webViewClient.onRenderProcessGone(page, null))
        assertNull("out of the tree before anything draws it", webView(activity.window.decorView))
        assertTrue(shadowOf(page).wasDestroyCalled())
        assertTrue(activity.isFinishing)
        assertEquals(Activity.RESULT_CANCELED, shadowOf(activity).resultCode)
        assertEquals("La page de Deezer s'est arrêtée, réessayez", ShadowToast.getTextOfLatestToast())
        controller.pause().stop().destroy()
    }
}
