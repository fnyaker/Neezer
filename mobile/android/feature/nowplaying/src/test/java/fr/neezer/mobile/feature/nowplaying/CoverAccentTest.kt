package fr.neezer.mobile.feature.nowplaying

import android.graphics.Bitmap
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import fr.neezer.mobile.designsystem.NzCoverColor
import fr.neezer.mobile.designsystem.NzCoverLoader
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * Pochette's accent follows the sleeve (reported 2026-12-04: « une sorte
 * d'orange, et c'est tout… j'ai skippé plusieurs fois… ça n'a pas changé »).
 * Before this watcher existed NOTHING computed a sleeve colour: every title
 * painted `#FF6B4A`, which `twoSleevesGiveTwoAccents` would have caught.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34])
class CoverAccentTest {
    @Test
    fun twoSleevesGiveTwoAccents() = runBlocking {
        val blue = CoverAccents.resolve("/api/cover/blue-${System.nanoTime()}", loaderOf(solid(0xFF1E3C96.toInt())))
        val red = CoverAccents.resolve("/api/cover/red-${System.nanoTime()}", loaderOf(solid(0xFFC81E1E.toInt())))
        // The web's own answers for those two colours (`accentFor`, run in Node).
        assertEquals("#386FFF", blue)
        assertEquals("#F02424", red)
        assertNotEquals(blue, red)
        assertNotEquals(NzCoverColor.ACCENT_FALLBACK, blue)
        // And it reads under the ink (`readableAccent`'s 4.5:1).
        for (hex in listOf(blue!!, red!!)) {
            val rgb = intArrayOf(hex.substring(1, 3).toInt(16), hex.substring(3, 5).toInt(16), hex.substring(5, 7).toInt(16))
            assertTrue("$hex lisible", NzCoverColor.contrast(rgb, intArrayOf(0x0C, 0x0C, 0x0B)) >= 4.5)
        }
    }

    @Test
    fun aSleevelessTitleIsTheDesignedFallbackWithNoDecode() = runBlocking {
        var decodes = 0
        val loader = object : NzCoverLoader {
            @Composable
            override fun Image(url: String, sizePx: Int) = Unit
            override suspend fun bitmap(url: String, sizePx: Int): ImageBitmap? {
                decodes++
                return null
            }
        }
        assertEquals("#FF6B4A", CoverAccents.resolve(null, loader))
        assertEquals(0, decodes)
    }

    @Test
    fun anUnreadableSleeveIsTheWebsFallbackAndIsNotKept() = runBlocking {
        var decodes = 0
        val url = "/api/cover/broken-${System.nanoTime()}"
        val loader = object : NzCoverLoader {
            @Composable
            override fun Image(url: String, sizePx: Int) = Unit
            override suspend fun bitmap(url: String, sizePx: Int): ImageBitmap? {
                decodes++
                return null
            }
        }
        // `dominantColor` resolves [60,40,90] on error: accentFor = #9060D8.
        assertEquals("#9060D8", CoverAccents.resolve(url, loader))
        assertEquals("#9060D8", CoverAccents.resolve(url, loader))
        assertEquals("the fallback is not memoised: the next visit tries again", 2, decodes)
    }

    @Test
    fun aSleeveIsDecodedOncePerUrl() = runBlocking {
        var decodes = 0
        val bitmap = solid(0xFF2E8B57.toInt())
        val loader = object : NzCoverLoader {
            @Composable
            override fun Image(url: String, sizePx: Int) = Unit
            override suspend fun bitmap(url: String, sizePx: Int): ImageBitmap {
                decodes++
                return bitmap
            }
        }
        val url = "/api/cover/green-${System.nanoTime()}"
        val first = CoverAccents.resolve(url, loader)
        val second = CoverAccents.resolve(url, loader)
        assertEquals("#2E8B57", first)
        assertEquals(first, second)
        assertEquals(1, decodes)
    }

    @Test
    fun noLoaderLeavesThePaintedColour() = runBlocking {
        assertNull(CoverAccents.resolve("/api/cover/none-${System.nanoTime()}", null))
    }

    private fun solid(argb: Int): ImageBitmap =
        Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888).apply { eraseColor(argb) }.asImageBitmap()

    private fun loaderOf(bitmap: ImageBitmap) = object : NzCoverLoader {
        @Composable
        override fun Image(url: String, sizePx: Int) = Unit
        override suspend fun bitmap(url: String, sizePx: Int): ImageBitmap = bitmap
    }
}
