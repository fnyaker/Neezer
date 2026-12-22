package fr.neezer.mobile.feature.trackactions

import android.content.Context
import android.media.MediaPlayer
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowMediaPlayer
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream

/** The two Android halves the models' fakes stand for: the preview's player and the picked file. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PreviewAndPickedFilesTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()
    private val players = mutableListOf<MediaPlayer>()

    @After
    fun tearDown() = ShadowMediaPlayer.resetStaticState()

    private fun state(index: Int) = shadowOf(players[index]).state

    /**
     * `MediaPlayer.release()` waits for its decoder: it is handed over, never run
     * by the caller, and it frees THAT player, not the one started since.
     */
    @Test
    fun aPlayerIsFreedOffTheCallersThread() {
        ShadowMediaPlayer.setMediaInfoProvider { ShadowMediaPlayer.MediaInfo(60_000, 0) }
        ShadowMediaPlayer.setCreateListener { player, _ -> players += player }
        val freeing = ArrayDeque<Runnable>()
        val preview = AndroidClipPreview(freeing = { freeing.addLast(it) })

        assertTrue(preview.play(ShareSheetModelTest.FakeSource(), 0.0, 1f))
        preview.release()
        assertNotEquals("not freed by the caller", ShadowMediaPlayer.State.END, state(0))
        assertTrue(preview.play(ShareSheetModelTest.FakeSource(), 0.0, 1f))

        freeing.removeFirst().run()
        assertTrue(freeing.isEmpty())
        assertEquals(ShadowMediaPlayer.State.END, state(0))
        assertEquals(ShadowMediaPlayer.State.STARTED, state(1))
    }

    /** A player whose stream could not be read is freed too. Old: it was never held, so never released. */
    @Test
    fun aPlayerThatCannotStartIsFreed() {
        ShadowMediaPlayer.setMediaInfoProvider { throw IllegalStateException("lien mort") }
        ShadowMediaPlayer.setCreateListener { player, _ -> players += player }
        val preview = AndroidClipPreview(freeing = { it.run() })
        assertFalse(preview.play(ShareSheetModelTest.FakeSource(), 0.0, 1f))
        assertEquals(ShadowMediaPlayer.State.END, state(0))
    }

    private fun files(): List<File> =
        File(context.cacheDir, "upload").walkTopDown().filter { it.name != "upload" }.toList()

    private fun document(name: String, stream: InputStream): String {
        val uri = Uri.parse("content://docs/$name")
        shadowOf(context.contentResolver).registerInputStream(uri, stream)
        return uri.toString()
    }

    /** The disk fills, the provider dies: nothing stays in `cache/upload/`. Old: the partial file. */
    @Test
    fun aCopyThatFailsLeavesNothing() {
        val dying = object : InputStream() {
            private var left = 100_000
            override fun read(): Int = if (left-- > 0) 1 else throw IOException("ENOSPC")
        }
        val address = document("a", dying)
        assertThrows(IOException::class.java) { AndroidPickedFiles(context).copy(address) }
        assertEquals(emptyList<File>(), files())
    }

    /** Two imports of one name are two files, and each takes its folder away. */
    @Test
    fun twoFilesOfOneNameStayApart() {
        val picked = AndroidPickedFiles(context)
        val first = picked.copy(document("1", ByteArrayInputStream("un".toByteArray())))
        val second = picked.copy(document("2", ByteArrayInputStream("deux".toByteArray())))
        assertEquals("fichier", first.name)
        assertEquals(first.name, second.name)
        assertEquals("un", File(first.path).readText())
        assertEquals("deux", File(second.path).readText())
        picked.delete(first.path)
        assertEquals("deux", File(second.path).readText())
        picked.delete(second.path)
        assertEquals(emptyList<File>(), files())
    }
}
