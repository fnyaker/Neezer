package fr.neezer.mobile.bridge

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.annotation.DelicateCoilApi
import coil3.asImage
import coil3.decode.DataSource
import coil3.fetch.Fetcher
import coil3.fetch.ImageFetchResult
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import uniffi.nz_ffi.NzException

/**
 * A picture that failed is asked again while its row is there (`Cover.svelte`), a
 * few times and never in a storm. It used to keep the groove until the row was
 * drawn anew.
 */
@OptIn(DelicateCoilApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CoverRetryTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private val asked = AtomicInteger()

    @After
    fun reset() = SingletonImageLoader.reset()

    /** Draws one sleeve whose first [failures] tries fail; every wait is virtual. */
    private fun draw(failures: Int) {
        SingletonImageLoader.setUnsafe { context ->
            ImageLoader.Builder(context).components {
                add(
                    Fetcher.Factory<NzCoverRequest> { _, _, _ ->
                        Fetcher {
                            if (asked.getAndIncrement() < failures) throw NzException.Timeout()
                            ImageFetchResult(
                                Bitmap.createBitmap(8, 8, Bitmap.Config.ARGB_8888).asImage(),
                                false,
                                DataSource.DISK,
                            )
                        }
                    },
                )
            }.build()
        }
        rule.setContent { Box(Modifier.size(44.dp)) { CoilCovers.Image("/api/cover/501", 88) } }
        rule.waitUntil(30_000) { asked.get() == 1 }
    }

    private fun tries(expected: Int) {
        // Coil works on real threads: each virtual minute lets one answer land.
        repeat(8) {
            rule.waitForIdle()
            Thread.sleep(50)
            rule.mainClock.advanceTimeBy(61_000)
        }
        assertEquals(expected, asked.get())
    }

    @Test
    fun aSleeveThatFailedIsAskedAgainThenLeftAloneOnceShown() {
        draw(failures = 1)
        tries(2)
    }

    @Test
    fun aSleeveNobodyGivesCostsFourRequestsAndNoMore() {
        draw(failures = 1_000)
        tries(4)
    }

    @Test
    fun whatWillNotChangeIsNotAskedAgain() {
        assertNull(nzCoverRetryMs(NzException.Invalid("Adresse de pochette refusée"), 0))
        assertNull(nzCoverRetryMs(NzException.Session(), 0))
        assertNull("the link's return asks", nzCoverRetryMs(NzException.Offline(), 0))
        assertNull(nzCoverRetryMs(NzException.Timeout(), 3))
    }
}
