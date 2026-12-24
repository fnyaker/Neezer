package fr.neezer.mobile.app

import android.app.Application
import android.content.ComponentCallbacks2
import fr.neezer.mobile.bridge.NzBridge
import fr.neezer.mobile.designsystem.NzListRows
import fr.neezer.mobile.feature.remote.RemoteHostKeeper
import fr.neezer.mobile.feature.trackactions.HeartToasts
import fr.neezer.mobile.feature.trackactions.ResumedToast
import fr.neezer.mobile.playback.NzMediaService
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * The app's process, and the ONE place the Rust core is built
 * (docs/agents/mobile.md: ":bridge at `Application.onCreate` (cheap: opens
 * SQLite, starts the runtime; no network)").
 *
 * Android kills the process whenever it likes, so nothing correct may depend on
 * a clean shutdown: state lives in SQLite (WAL) after every change, and
 * `NzCore::shutdown` is for the tests only. MB2 fills what [NzBridge.install]
 * does; the network callback and the foreground lifecycle land there.
 */
class NzApplication : Application() {
    /**
     * The process' scope for the core calls that outlive every screen — today the
     * one session restore below. A `SupervisorJob`, so one failed call never
     * cancels the others, and it lives as long as the process (Android kills it;
     * nothing correct may depend on a clean stop).
     */
    private val processScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        // Avant le noyau : si c'est lui qui tombe, la trace existe déjà.
        CrashLog.install(this)
        NzBridge.install(this)
        HeartToasts.install()
        ResumedToast.install()
        NzListRows.follow(CoroutineScope(SupervisorJob() + Dispatchers.Main))
        // A launch with a cookie — the person is already signed in — restores the
        // session INTO THE CORE (`restore()` is `/api/me`). Without it `Core::me()`
        // stays `None` for the whole process, and every screen that reads
        // `/api/me`'s flags must guess: MB17's administrator gate had no other way
        // to know it, and its two pages were unreachable on a phone (measured on
        // the emulator).
        //
        // Off a network it fails, and that is not a crash: the app keeps working
        // from the device (hors ligne), the cause is logged without a cookie or a
        // token, and the next Réglages visit asks again — which is what makes the
        // administrator categories reappear once the link is back.
        processScope.launch { restoreSession() }
        // Why the previous process ended, when Android ended it (a kill, a native
        // crash, an ANR): written to « Dernier incident ». Off the main thread.
        processScope.launch { ExitReasons.record(this@NzApplication) }
        // A process Android killed while the player played or was lent leaves a
        // flag behind; it is read here, ONCE per process, before anything below
        // writes it again (the battery-exemption offer, MainActivity).
        if (NzMediaService.processStarted(this)) {
            Log.i(TAG, "le processus précédent a été arrêté par le système")
        }
        // A lent player answers its controller with no screen at all: a process
        // restarted behind the navigation app (the car overlay, a Bluetooth
        // start) used to wait for the app to be opened (2026-12-05).
        val keeper = RemoteHostKeeper.install(this, processScope)
        processScope.launch {
            keeper.lent.collect { lent -> NzMediaService.noteLent(this@NzApplication, lent) }
        }
    }

    /**
     * The system is short of memory: the player lets go of the next title it
     * keeps in RAM (`PlayerApi.trimMemory`, up to 16 MiB; the skip then reads
     * the disk copy). NOT at `UI_HIDDEN`: the screen off while music plays is
     * exactly when that title must stay in memory. A process that plays holds
     * a foreground service and is never sent `BACKGROUND`, so that level only
     * reaches an app that is idle in the cached list; `RUNNING_LOW` and
     * `RUNNING_CRITICAL` are what Android 13 and older send to a playing app
     * under pressure. The call only queues a job on the player's worker.
     */
    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        val pressed = level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND ||
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW ||
            level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL
        if (pressed) trimPlayerMemory()
    }

    override fun onLowMemory() {
        super.onLowMemory()
        trimPlayerMemory()
    }

    private fun trimPlayerMemory() {
        processScope.launch {
            runCatching { NzBridge.core?.player()?.trimMemory() }
                .onFailure { cause -> Log.w(TAG, "trim memory: ${cause::class.java.simpleName}") }
        }
    }

    private suspend fun restoreSession() {
        val core = NzBridge.core ?: return
        runCatching { core.restore() }
            .onFailure { cause ->
                Log.w(TAG, "session restore: ${cause::class.java.simpleName} ${cause.message ?: ""}")
            }
    }

    private companion object {
        const val TAG = "NeezerCore"
    }
}
