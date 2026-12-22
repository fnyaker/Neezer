package fr.neezer.mobile.app

import android.content.Intent
import android.net.Uri
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.AndroidComposeTestRule
import androidx.test.ext.junit.rules.ActivityScenarioRule
import fr.neezer.mobile.feature.playlist.PLAYLIST_MARKER

/**
 * Brings the tab bar out on a device with no server. The server and sign-in
 * screens carry no bar (a tab led to empty screens there), so the shell is
 * entered as a person without an account can enter it: a playlist link received
 * while the app runs, `singleTask`, the same activity.
 */
@OptIn(ExperimentalTestApi::class)
internal fun AndroidComposeTestRule<ActivityScenarioRule<MainActivity>, MainActivity>.enterShell() {
    runOnUiThread {
        activity.startActivity(
            Intent(Intent.ACTION_VIEW, Uri.parse("neezer://playlist/pl-shell"))
                .setClass(activity, MainActivity::class.java),
        )
    }
    waitUntilAtLeastOneExists(hasContentDescription(PLAYLIST_MARKER, substring = true), 15_000)
}
