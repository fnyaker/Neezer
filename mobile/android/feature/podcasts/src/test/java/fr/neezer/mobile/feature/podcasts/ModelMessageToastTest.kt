package fr.neezer.mobile.feature.podcasts

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import fr.neezer.mobile.designsystem.NzToasts
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Audit 2026-12-08, MOBILEKT07-06: the show page and the Podcasts grid consumed every
 * message of their models (failure causes, confirmations) through a no-op default
 * `toast`. The default now raises the app's toast.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ModelMessageToastTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    @Before
    fun clear() {
        NzToasts.toasts.clear()
    }

    @Test
    fun aMessageBecomesOneToast() {
        rule.setContent { ModelMessageToast("L'archivage a été refusé : serveur occupé") }
        rule.waitForIdle()
        assertEquals(listOf("L'archivage a été refusé : serveur occupé"), NzToasts.toasts.map { it.text })
    }
}
