package fr.neezer.mobile.feature.trackactions

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import fr.neezer.mobile.bridge.NzErrors
import fr.neezer.mobile.designsystem.NzToasts
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/** Where a shared file is written, copied and handed over: the disk and the system. */
interface ShareFileSystem {
    /** A fresh app-private path for a file to be SAVED (not `cacheDir`: emptied under pressure). */
    fun scratch(): String

    /** The path a file to be SENT takes (`cache/shared/<name>`, what the FileProvider exposes). */
    fun outbox(name: String): String

    /** Copies [from] into the document the person chose. */
    fun copy(from: String, to: String)

    /** Removes the empty document the picker created (the download failed). */
    fun discard(to: String)

    fun delete(path: String)

    /** Hands [path] to the system's share sheet; `false` when nothing could take it. */
    fun send(path: String, mime: String, title: String): Boolean

    /**
     * Where a preview keeps what its stream brought (`cache/preview/audition.part`,
     * replaced by the next one and removed with it).
     */
    fun previewFile(): String
}

/**
 * The share sheet's « Télécharger » and « Partager » of a whole file, owned by
 * the PROCESS (rule 2): closing the sheet does not drop a 40 MB FLAC halfway,
 * and the result — or its CAUSE — arrives as a toast wherever the person is.
 *
 * One job at a time: a second press while one runs is ignored (the footer says
 * « Préparation… »). The core fetches on the `Bulk` lane, so the file yields to
 * what is playing (rule 1).
 */
class ShareFileJobs(
    private val scope: CoroutineScope,
    private val fs: ShareFileSystem,
    private val io: CoroutineDispatcher = Dispatchers.IO,
    private val toast: (String) -> Unit = { NzToasts.show(it) },
    private val causeText: (Throwable) -> String = { NzErrors.text(it) },
) {
    /** The job running: which title, and whether it is a send. */
    data class Running(val key: String, val send: Boolean, val fileName: String)

    private val _state = MutableStateFlow<Running?>(null)
    val state: StateFlow<Running?> = _state.asStateFlow()

    /** The preview's scratch file: app-private, replaced by the next preview. */
    fun previewFile(): String = fs.previewFile()

    /** [fetch]es the file, then copies it into [destination] (a SAF document). */
    fun save(key: String, fileName: String, destination: String, fetch: suspend (String) -> Long) {
        if (_state.value != null) return
        _state.value = Running(key, send = false, fileName = fileName)
        toast("Téléchargement lancé")
        scope.launch {
            var scratch: String? = null
            try {
                val path = withContext(io) { fs.scratch() }.also { scratch = it }
                withContext(io) {
                    fetch(path)
                    fs.copy(path, destination)
                }
                toast("« $fileName » enregistré")
            } catch (e: CancellationException) {
                withContext(kotlinx.coroutines.NonCancellable + io) { runCatching { fs.discard(destination) } }
                throw e
            } catch (e: Exception) {
                withContext(io) { runCatching { fs.discard(destination) } }
                toast("Échec du téléchargement : ${failure(e)}")
            } finally {
                scratch?.let { path ->
                    withContext(kotlinx.coroutines.NonCancellable + io) {
                        runCatching { fs.delete(path) }
                        runCatching { fs.delete("$path.part") }
                    }
                }
                _state.value = null
            }
        }
    }

    /** [fetch]es the file under its own name, then hands it to the system's sheet. */
    fun send(key: String, fileName: String, title: String, fetch: suspend (String) -> Long) {
        if (_state.value != null) return
        _state.value = Running(key, send = true, fileName = fileName)
        scope.launch {
            try {
                val path = withContext(io) { fs.outbox(fileName) }
                withContext(io) { fetch(path) }
                if (!fs.send(path, shareMime(fileName), title)) {
                    toast("Aucune application ne peut recevoir ce fichier.")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                toast("Échec du partage : ${failure(e)}")
            } finally {
                _state.value = null
            }
        }
    }

    private fun failure(e: Throwable): String = shareFailure(e)
        ?: (e as? java.io.IOException)?.message?.takeIf { it.isNotBlank() }
        ?: causeText(e)
}

/** The real disk: `files/shares` to save from, `cache/shared` to send from. */
class AndroidShareFileSystem(context: Context) : ShareFileSystem {
    private val app = context.applicationContext
    private val saving = File(app.filesDir, "shares")
    private val sending = File(app.cacheDir, "shared/titles")

    override fun scratch(): String {
        saving.mkdirs()
        // What a killed process left behind: only one job runs at a time.
        saving.listFiles()?.forEach { it.delete() }
        return File(saving, UUID.randomUUID().toString()).path
    }

    override fun outbox(name: String): String {
        sending.mkdirs()
        // The last file sent is no longer needed once another is: the receiving
        // app copied it when the person picked it.
        sending.listFiles()?.forEach { it.delete() }
        return File(sending, name).path
    }

    override fun copy(from: String, to: String) {
        val output = app.contentResolver.openOutputStream(Uri.parse(to), "wt")
            ?: throw java.io.IOException("le fichier choisi n'a pas pu être ouvert")
        File(from).inputStream().use { input -> output.use { input.copyTo(it, 64 * 1024) } }
    }

    override fun discard(to: String) {
        runCatching { android.provider.DocumentsContract.deleteDocument(app.contentResolver, Uri.parse(to)) }
    }

    override fun delete(path: String) {
        File(path).delete()
    }

    override fun previewFile(): String {
        val dir = File(app.cacheDir, "preview")
        dir.mkdirs()
        return File(dir, "audition.part").path
    }

    override fun send(path: String, mime: String, title: String): Boolean {
        val uri = runCatching {
            FileProvider.getUriForFile(app, "${app.packageName}.fileprovider", File(path))
        }.getOrNull() ?: return false
        val send = Intent(Intent.ACTION_SEND)
            .setType(mime)
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        // The grant travels with the chooser only through ClipData.
        send.clipData = ClipData.newRawUri(File(path).name, uri)
        val chooser = Intent.createChooser(send, title).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { app.startActivity(chooser) }.isSuccess
    }
}

/** The process's one [ShareFileJobs] (the sheet comes and goes). */
object ShareFiles {
    @Volatile
    private var shared: ShareFileJobs? = null

    fun get(context: Context): ShareFileJobs = shared ?: synchronized(this) {
        shared ?: ShareFileJobs(
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
            fs = AndroidShareFileSystem(context),
        ).also { shared = it }
    }
}

/**
 * A title streamed for a sheet's own decoder (`nz-core`'s `Audition`, over
 * `GET /api/stream/<id>[?q=]`): what the web's dedicated `Audio` element reads.
 * [readAt] BLOCKS until its bytes arrived — the decoder's own thread calls it.
 */
interface PreviewSource {
    /** The file's length, `-1` while the server generates it. */
    fun size(): Long

    /** Up to [size] bytes at [position]; empty at the end of the file. */
    fun readAt(position: Long, size: Int): ByteArray

    /** Stops the request; nothing more is read. */
    fun close()
}

/** [PreviewSource] over the core's `ShareAudition`. */
class NzPreviewSource(private val audition: uniffi.nz_ffi.ShareAudition) : PreviewSource {
    override fun size(): Long = audition.size()
    override fun readAt(position: Long, size: Int): ByteArray =
        audition.readAt(position.coerceAtLeast(0).toULong(), size.coerceAtLeast(0).toUInt())
    override fun close() {
        // The request stops first; then the handle itself is freed (UniFFI's own `close`).
        audition.stop()
        audition.close()
    }
}

/**
 * A preview's own player — never the app's queue: the web gives the share
 * sheet's « Pré-écoute » and the replacement sheet's « Écouter » their own
 * `Audio` element. `MediaPlayer` reads the title through a [PreviewSource]
 * (a `MediaDataSource`): the server's stream as it arrives, a seek re-asked
 * from its byte only when it lands where nothing arrived yet. No session, no
 * notification, no focus fight with the app's engine (the sheet pauses it).
 */
interface ClipPreview {
    /**
     * Plays [source] from [fromSeconds] (into the TITLE) at [volume] (0..1,
     * the player's level and the title's normalization); `false` when it
     * could not start. Blocks while the decoder opens: call it off the main
     * thread.
     */
    fun play(source: PreviewSource, fromSeconds: Double, volume: Float): Boolean

    /** The loudness landed while it plays (`setPreviewGain(g, false)`). */
    fun setVolume(volume: Float) {}

    fun pause()

    /** Seconds into the title while it plays; `null` once it stopped or ended. */
    fun position(): Double?

    /**
     * Lets the player go. Close the [PreviewSource] FIRST: a decoder blocked in
     * its [PreviewSource.readAt] holds the player for as long as the link takes
     * to die. Never blocks the caller.
     */
    fun release()
}

object NoClipPreview : ClipPreview {
    override fun play(source: PreviewSource, fromSeconds: Double, volume: Float): Boolean = false
    override fun pause() = Unit
    override fun position(): Double? = null
    override fun release() = Unit
}

class AndroidClipPreview(
    /** Where a player is freed: `MediaPlayer.release()` waits for its decoder, so never on the main thread. */
    private val freeing: java.util.concurrent.Executor = Dispatchers.IO.asExecutor(),
) : ClipPreview {
    // Written by the thread that plays, taken by the one that releases.
    private val held = java.util.concurrent.atomic.AtomicReference<android.media.MediaPlayer?>()
    private val player: android.media.MediaPlayer? get() = held.get()

    override fun play(source: PreviewSource, fromSeconds: Double, volume: Float): Boolean {
        release()
        val media = android.media.MediaPlayer()
        val started = runCatching { start(media, source, fromSeconds, volume) }.isSuccess
        if (started) held.set(media) else free(media)
        return started
    }

    private fun start(media: android.media.MediaPlayer, source: PreviewSource, fromSeconds: Double, volume: Float) {
        media.setAudioAttributes(
            android.media.AudioAttributes.Builder()
                .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC)
                .build(),
        )
        media.setDataSource(StreamedSource(source))
        val level = volume.coerceIn(0f, 1f)
        media.setVolume(level, level)
        media.prepare()
        if (fromSeconds > 0) media.seekTo((fromSeconds * 1000).toInt())
        media.start()
    }

    private fun free(media: android.media.MediaPlayer) = freeing.execute { runCatching { media.release() } }

    override fun setVolume(volume: Float) {
        val level = volume.coerceIn(0f, 1f)
        runCatching { player?.setVolume(level, level) }
    }

    override fun pause() {
        runCatching { player?.pause() }
    }

    override fun position(): Double? = runCatching {
        val media = player ?: return null
        if (!media.isPlaying) null else media.currentPosition / 1000.0
    }.getOrNull()

    override fun release() {
        held.getAndSet(null)?.let(::free)
    }
}

/**
 * `MediaDataSource` over a [PreviewSource]. `-1` is the end of the file, and a
 * failed read (a dead link, said by the core after its own timeout) ends it
 * too: `MediaPlayer` then stops, and the sheet says the preview stopped.
 */
private class StreamedSource(private val source: PreviewSource) : android.media.MediaDataSource() {
    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (size <= 0) return 0
        val bytes = runCatching { source.readAt(position, size) }.getOrNull() ?: return -1
        if (bytes.isEmpty()) return -1
        val n = minOf(bytes.size, size)
        System.arraycopy(bytes, 0, buffer, offset, n)
        return n
    }

    override fun getSize(): Long = source.size()

    // The sheet owns the source: it closes it once, with the sheet.
    override fun close() = Unit
}
