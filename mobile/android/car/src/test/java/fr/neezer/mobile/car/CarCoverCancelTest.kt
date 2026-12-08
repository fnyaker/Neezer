package fr.neezer.mobile.car

import android.app.Application
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * MOBILEKT01-07: a cover whose load is cancelled before its coroutine ran must
 * not leave its waiting entry behind (every later load of the URL then waited
 * for a transfer that never existed, for the life of the process).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CarCoverCancelTest {
    @Test
    fun aCancelledLoadDoesNotWedgeTheNextOneForTheSameUrl() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val url = "https://e-cdns-images.dzcdn.net/images/cover/abc/250x250.jpg"
        val first = CarCovers.load(app, url, 96) { }
        first?.cancel()
        val answered = CountDownLatch(1)
        CarCovers.load(app, url, 96) { answered.countDown() }
        var done = false
        repeat(100) {
            shadowOf(Looper.getMainLooper()).idle()
            if (!done) done = answered.await(50, TimeUnit.MILLISECONDS)
        }
        assertTrue("the second load must be answered", done)
    }
}
