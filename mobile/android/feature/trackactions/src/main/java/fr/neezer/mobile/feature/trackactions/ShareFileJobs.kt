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

    /** The one file the clip preview plays (`cache/preview/clip.mp3`, overwritten). */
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

    /** The preview's file: app-private, overwritten by the next preview. */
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
        return File(dir, "clip.mp3").path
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
 * The clip preview's own player: a local file (the clip the server cut), never
 * the app's queue. `MediaPlayer` because the file is on disk and short — no
 * session, no notification, no focus fight with the app's engine (which the
 * sheet pauses before it plays).
 */
interface ClipPreview {
    /** Plays [path] from [fromSeconds]; `false` when it could not start. */
    fun play(path: String, fromSeconds: Double): Boolean

    fun pause()

    /** Seconds into the file while it plays; `null` once it stopped or ended. */
    fun position(): Double?

    fun release()
}

object NoClipPreview : ClipPreview {
    override fun play(path: String, fromSeconds: Double): Boolean = false
    override fun pause() = Unit
    override fun position(): Double? = null
    override fun release() = Unit
}

class AndroidClipPreview : ClipPreview {
    private var player: android.media.MediaPlayer? = null

    override fun play(path: String, fromSeconds: Double): Boolean = runCatching {
        release()
        val media = android.media.MediaPlayer()
        media.setAudioAttributes(
            android.media.AudioAttributes.Builder()
                .setUsage(android.media.AudioAttributes.USAGE_MEDIA)
                .setContentType(android.media.AudioAttributes.CONTENT_TYPE_MUSIC)
                .build(),
        )
        media.setDataSource(path)
        media.prepare()
        if (fromSeconds > 0) media.seekTo((fromSeconds * 1000).toInt())
        media.start()
        player = media
        true
    }.getOrElse {
        release()
        false
    }

    override fun pause() {
        runCatching { player?.pause() }
    }

    override fun position(): Double? = runCatching {
        val media = player ?: return null
        if (!media.isPlaying) null else media.currentPosition / 1000.0
    }.getOrNull()

    override fun release() {
        runCatching { player?.release() }
        player = null
    }
}
