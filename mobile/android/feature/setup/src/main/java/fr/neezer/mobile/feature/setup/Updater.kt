package fr.neezer.mobile.feature.setup

import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import androidx.core.net.toUri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import fr.neezer.mobile.bridge.NzBridge
import fr.neezer.mobile.bridge.NzForeground
import fr.neezer.mobile.designsystem.NzToasts
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.nz_ffi.UpdateListener

/**
 * The app's own update, fetched from the configured server and installed in
 * place (lot MB4; ported from `android/app/.../Updater.kt`, `docs/agents/android.md`
 * *Updating itself from the server*).
 *
 * What changed from the old app, and why:
 *
 * - **The download is Rust's** (`Screens.fetchUpdate`, the `Bulk` lane): the old
 *   Kotlin `HttpURLConnection` carried the session cookie, followed no redirect
 *   by hand and re-implemented `Retry-After`; `nz-api` owns all three now, and
 *   nothing else in this app may open its own socket.
 * - **The checks stayed here**, because they are Android's own facts: the zip's
 *   binary manifest (`ApkArchive`), the package, the `versionCode` and the
 *   signing lineage (`UpdateDecisionRule`) — both held by JVM tests.
 * - **The `202` is no longer mistaken for a file**: Rust refuses a body that is
 *   not an application and answers `NotReady`, which this class reports as
 *   `preparing` — the cause the old page printed.
 *
 * This is the flow alone, over [UpdateHost]: it belongs to the process
 * ([AppUpdate]), so leaving Réglages neither stops it nor loses its file. The
 * installer opens only while the app is on screen (Android drops an activity
 * started from the background); until then the verified file waits.
 */
class Updater(
    private val scope: CoroutineScope,
    private val host: UpdateHost,
    private val visible: StateFlow<Boolean>,
    private val io: CoroutineDispatcher = Dispatchers.IO,
) {
    private val _event = MutableStateFlow<UpdateEvent?>(null)
    val event: StateFlow<UpdateEvent?> = _event.asStateFlow()

    private var running: Job? = null

    /** A verified APK the installer has not been given yet. */
    private var waiting: File? = null

    /** Android's « applications inconnues » screen was opened for it. */
    private var permissionAsked = false

    init {
        scope.launch { visible.collect { if (it) resume() } }
    }

    /** One tap = one attempt; nothing retries by itself (rule 3). */
    fun start() {
        if (running?.isActive == true) return
        // Downloaded and verified already: never ~10 MB twice.
        waiting?.let { return install(it) }
        running = scope.launch {
            _event.value = UpdateEvent.Download(0.0)
            val apk = try {
                withContext(io) { host.fetch { percent -> _event.value = UpdateEvent.Download(percent / 100.0) } }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _event.value = UpdateEvent.Error(causeOf(e))
                return@launch
            }
            _event.value = UpdateEvent.Download(1.0)
            when (val decision = withContext(io) { host.verify(apk) }) {
                UpdateDecision.Install -> install(apk)
                UpdateDecision.UpToDate -> _event.value = UpdateEvent.UpToDate
                else -> {
                    apk.delete()
                    _event.value = UpdateEvent.Error(decision.reason() ?: "invalid")
                }
            }
        }
    }

    /** What is over has been read: the card opens clean next time. */
    fun forgetEnded() {
        if (running?.isActive != true && waiting == null) _event.value = null
    }

    /** Back on screen: the file that waits goes to the installer. */
    private fun resume() {
        val apk = waiting ?: return
        if (permissionAsked && !host.canInstall()) {
            permissionAsked = false
            _event.value = UpdateEvent.Error("permission")
        } else {
            install(apk)
        }
    }

    private fun install(apk: File) {
        waiting = apk
        if (!visible.value) return
        try {
            if (host.canInstall()) {
                waiting = null
                permissionAsked = false
                _event.value = UpdateEvent.Install
                host.openInstaller(apk)
            } else {
                permissionAsked = true
                _event.value = UpdateEvent.Permission
                host.openPermission()
            }
        } catch (_: Exception) {
            _event.value = UpdateEvent.Error(if (permissionAsked) "permission" else "invalid")
            permissionAsked = false
        }
    }

    /**
     * The Rust side's cause, in the old page's vocabulary. The sentences are
     * `nz_error_text`'s ("le serveur prépare la mise à jour", "téléchargement
     * incomplet", "hors ligne"): this only maps them to the reason the screen
     * already knows how to show.
     */
    private fun causeOf(error: Throwable): String {
        val text = error.message.orEmpty()
        return when {
            // The server has no native channel (it predates this release): a
            // cause of its own, never the WebView APK and never a bare 404.
            text.contains("indisponible", ignoreCase = true) -> "unavailable"
            text.contains("prépar", ignoreCase = true) -> "preparing"
            text.contains("incomplet", ignoreCase = true) -> "truncated"
            text.contains("application valide", ignoreCase = true) -> "archive"
            text.contains("Hors ligne", ignoreCase = true) -> "network"
            text.contains("session", ignoreCase = true) -> "network"
            else -> "network"
        }
    }
}

/** What the platform does for an update: the file, the checks, the two system screens. */
interface UpdateHost {
    /** The served APK on this device, told in whole percent on the way. */
    suspend fun fetch(progress: (Int) -> Unit): File

    suspend fun verify(apk: File): UpdateDecision

    fun canInstall(): Boolean

    fun openInstaller(apk: File)

    fun openPermission()
}

/** Android's side, on the application's own context: no screen has to stay. */
internal class AndroidUpdateHost(private val context: Context) : UpdateHost {
    override suspend fun fetch(progress: (Int) -> Unit): File {
        val directory = File(context.cacheDir, "update").apply { mkdirs() }
        val tell = progress
        val listener = object : UpdateListener {
            override fun progress(percent: UInt) = tell(percent.toInt())
        }
        val file = NzBridge.core?.screens()?.fetchUpdate(directory.absolutePath, listener)
            ?: error("Le noyau de l'application n'est pas disponible")
        return File(file.path)
    }

    /** `Install` when [apk] may be handed to Android, else why not. */
    override suspend fun verify(apk: File): UpdateDecision {
        if (apk.length() < ApkArchive.MIN_BYTES) return UpdateDecision.Invalid
        if (!ApkArchive.looksLikeApk(apk)) return UpdateDecision.Invalid
        val manager = context.packageManager
        val flags = if (Build.VERSION.SDK_INT >= 28) {
            PackageManager.GET_SIGNING_CERTIFICATES
        } else {
            @Suppress("DEPRECATION")
            PackageManager.GET_SIGNATURES
        }
        val archive = try {
            manager.getPackageArchiveInfo(apk.path, flags)
        } catch (_: Exception) {
            null
        } ?: return UpdateDecision.Invalid
        val installed = try {
            manager.getPackageInfo(context.packageName, flags)
        } catch (_: Exception) {
            return UpdateDecision.Invalid
        }
        val theirs = signingFacts(archive)
        val ours = signingFacts(installed)
        return UpdateDecisionRule.decide(
            archivePackage = archive.packageName,
            archiveVersionCode = archive.versionCode(),
            installedPackage = context.packageName,
            installedVersionCode = installed.versionCode(),
            archiveSigners = theirs?.signers,
            archiveLineage = theirs?.lineage,
            installedSigners = ours?.signers ?: emptySet(),
            archiveMultipleSigners = theirs?.multiple ?: false,
            installedMultipleSigners = ours?.multiple ?: false,
        )
    }

    /** What a package's signatures say, read on the one API level that has them. */
    private class SigningFacts(
        val signers: Set<String>,
        val lineage: Set<String>,
        val multiple: Boolean,
    )

    /**
     * `SigningInfo` exists from API 28; below it an archive's signers are simply
     * unreadable, which the rule reads as "the installer is the judge" (the old
     * app's `sameSigner` said the same).
     */
    private fun signingFacts(info: PackageInfo): SigningFacts? =
        if (Build.VERSION.SDK_INT >= 28) signingFacts28(info) else null

    @androidx.annotation.RequiresApi(28)
    private fun signingFacts28(info: PackageInfo): SigningFacts? {
        val signing = info.signingInfo ?: return null
        return SigningFacts(
            signers = digests(signing.apkContentsSigners),
            lineage = digests(signing.signingCertificateHistory),
            multiple = signing.hasMultipleSigners(),
        )
    }

    @Suppress("DEPRECATION")
    private fun PackageInfo.versionCode(): Long =
        if (Build.VERSION.SDK_INT >= 28) longVersionCode else versionCode.toLong()

    private fun digests(sigs: Array<android.content.pm.Signature>?): Set<String> {
        val md = MessageDigest.getInstance("SHA-256")
        return (sigs ?: emptyArray()).map { sig ->
            md.digest(sig.toByteArray()).joinToString("") { byte -> "%02x".format(byte) }
        }.toSet()
    }

    /** `REQUEST_INSTALL_PACKAGES` is a grant since API 26, which is this app's floor. */
    override fun canInstall(): Boolean = context.packageManager.canRequestPackageInstalls()

    override fun openPermission() {
        context.startActivity(
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, "package:${context.packageName}".toUri())
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }

    override fun openInstaller(apk: File) {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", apk)
        context.startActivity(
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            },
        )
    }
}

/** The process's one update: every card that draws it draws the same one. */
object AppUpdate {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var updater: Updater? = null

    /** Cards on screen: without one, the end is said by a toast. */
    private var watched = 0

    fun get(context: Context): Updater = updater
        ?: Updater(scope, AndroidUpdateHost(context.applicationContext), NzForeground.visible).also { built ->
            updater = built
            scope.launch {
                built.event.collect { event ->
                    if (watched > 0) return@collect
                    when (event) {
                        is UpdateEvent.Error -> NzToasts.show(updateCauseText(event.reason))
                        is UpdateEvent.UpToDate -> NzToasts.show(UP_TO_DATE)
                        else -> Unit
                    }
                }
            }
        }

    fun watch() {
        watched++
    }

    fun unwatch() {
        watched--
        updater?.forgetEnded()
    }
}

internal const val UP_TO_DATE = "Vous avez déjà la dernière version."

/** What the screen draws while (and after) an update. */
sealed interface UpdateEvent {
    data class Download(val progress: Double) : UpdateEvent

    /** The system's install dialog is up. */
    data object Install : UpdateEvent

    /** "Installer des applications inconnues" must be allowed for this app. */
    data object Permission : UpdateEvent

    data object UpToDate : UpdateEvent

    /**
     * A cause the person reads: `network`, `preparing`, `truncated`, `archive`,
     * `invalid`, `package`, `signature`, `permission`.
     */
    data class Error(val reason: String) : UpdateEvent
}

/** The French cause an [UpdateEvent.Error] prints, never a code. */
fun updateCauseText(reason: String): String = when (reason) {
    "unavailable" ->
        "Mise à jour indisponible : ce serveur ne publie pas l'application Android native. " +
            "Mettez le serveur à jour, ou installez l'APK natif publié avec la version du serveur."
    "network" -> "Le serveur n'a pas pu envoyer la mise à jour"
    "preparing" -> "Le serveur prépare la mise à jour"
    "truncated" -> "Le fichier reçu est incomplet"
    "archive" -> "Le fichier reçu n'est pas une application valide"
    "invalid" -> "Le fichier reçu n'est pas une application valide"
    "package" -> "Cette mise à jour n'est pas Neezer"
    "signature" -> "Signature différente : installe l'APK publié par le serveur"
    "permission" -> "Autorise les applications inconnues pour installer la mise à jour"
    else -> "La mise à jour a échoué"
}

/** Whether that cause keeps a "Réessayer" (everything but the signature). */
fun updateCauseRetryable(reason: String): Boolean = reason != "signature"
