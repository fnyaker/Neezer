package fr.neezer.mobile.app

import android.content.Intent
import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A link or a share opens once: Android hands the same intent back after a kill. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class IntentReplayTest {
    private val done = mutableListOf<String>()

    private fun act(intent: Intent, replayed: Boolean) =
        actOn(intent, replayed, share = { done += "share $it" }, link = { done += "link $it" })

    @Test
    fun aReplayedLinkOrShareIsNotActedOnAgain() {
        val link = Intent(Intent.ACTION_VIEW, Uri.parse("neezer://remote/claim"))
        val share = Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_TEXT, "https://youtu.be/x")
        act(link, replayed = false)
        act(share, replayed = false)
        act(link, replayed = true)
        act(share, replayed = true)
        assertEquals(listOf("link neezer://remote/claim", "share https://youtu.be/x"), done)
    }
}
