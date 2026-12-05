package fr.neezer.mobile.feature.remote

import android.app.Application
import android.net.ConnectivityManager
import android.net.Network
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import fr.neezer.mobile.bridge.NzBridge
import uniffi.nz_ffi.RemoteListener
import uniffi.nz_ffi.RemoteStatus

/**
 * The lent player's PROCESS half: it answers a controller without any screen.
 *
 * Before it, the only call that resumed hosting was the shell's
 * `RemoteHostNotice` (a composable). A process Android killed and restarted
 * behind the navigation app (the car overlay's `START_STICKY`, a Bluetooth
 * start, Media3's resumption) came back with the music and the overlay but
 * answered NO controller until the person opened the app: the friend holding
 * the remote read « Lecteur hors ligne » (mobile.md, MB19 *Resuming at LAUNCH*,
 * the gap that lot left open).
 *
 * What it does, and what it costs:
 * - **at process start**, after the session restore, one `resumeHost()` — which
 *   asks the server NOTHING on a device that was never lent (the core's own rule,
 *   0 requests), and one `GET /api/remote/links` on a device that was;
 * - **when a network comes back** while this device was lent and its loops are
 *   not answering: the same single question, at most once per [RETRY_MS]. A
 *   start on a dead mobile link was a dead end before (`RemoteHost::resume`
 *   asks once and gives up offline); the poll loop itself never gives up once
 *   it runs, so a running host is never asked again;
 * - [lent]: whether this device's player is answering a controller right now,
 *   for the shell's battery-exemption offer (a lent player is one the system
 *   must not put to sleep).
 *
 * It never starts hosting by itself: a link must exist on the server, created by
 * the person on this device.
 */
class RemoteHostKeeper(
    private val service: RemoteService,
    private val scope: CoroutineScope,
    /**
     * `remote.hosted` from the local `kv`, read from disk WITHOUT binding the
     * service: binding (`remoteAttach`) would also start a controller's loan, and
     * a phone that only ever drove somebody else's player must not start polling
     * from a background start.
     */
    private val lentBefore: () -> Boolean = ::hostedOnDisk,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val _lent = MutableStateFlow(false)

    /** This device's player answers a controller (`RemoteStatus.hostActive`). */
    val lent: StateFlow<Boolean> = _lent.asStateFlow()

    @Volatile
    private var lastAsk = Long.MIN_VALUE

    private var subscription: RemoteSubscription? = null

    /** How many times the server was asked, for the tests' request budget. */
    @Volatile
    var asked = 0
        private set

    /**
     * The process started: on a device lent before, bind (which asks the server
     * once, `remote_attach` → `resume_host`) and listen. Nothing at all on any
     * other device. Blocking JNI on the caller's dispatcher (the application's
     * IO scope).
     */
    suspend fun start() {
        if (!lentBefore()) return
        lastAsk = clock()
        asked++
        runCatching { service.ready() }
        listen()
        _lent.value = runCatching { service.status().hostActive }.getOrDefault(false)
    }

    /** A network became the default one: answer again if this device is lent. */
    fun networkAvailable() {
        scope.launch { ask() }
    }

    private suspend fun ask() {
        if (!lentBefore()) return
        // Already answering: its poll loop retries on its own, forever.
        if (_lent.value) return
        val now = clock()
        if (lastAsk != Long.MIN_VALUE && now - lastAsk < RETRY_MS) return
        lastAsk = now
        asked++
        try {
            // `resumeHost` binds first when the start could not (offline JNI
            // failure), then asks the server once.
            service.resumeHost()
            if (subscription == null) listen()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Offline or a 5xx: the next network event asks again.
        }
    }

    private fun listen() {
        if (subscription != null) return
        subscription = runCatching {
            service.subscribe(object : RemoteListener {
                override fun onStatus(status: RemoteStatus) {
                    _lent.value = status.hostActive
                }

                override fun onEnded(restored: String?) = Unit
            })
        }.getOrNull()
    }

    companion object {
        /** The floor between two questions on network events (a flapping link). */
        const val RETRY_MS = 30_000L

        @Volatile
        private var installed: RemoteHostKeeper? = null

        /** The process's keeper, once [install] ran. */
        val current: RemoteHostKeeper? get() = installed

        /**
         * `Application.onCreate`, after the session restore was launched. Idempotent.
         * The network callback is the platform's default-network one, the same
         * signal `:bridge`'s `NetworkWatcher` reads.
         */
        fun install(app: Application, scope: CoroutineScope): RemoteHostKeeper {
            installed?.let { return it }
            val keeper = RemoteHostKeeper(NzRemoteService, scope)
            installed = keeper
            val manager = app.getSystemService(ConnectivityManager::class.java)
            scope.launch {
                keeper.start()
                // AFTER the start's own question: the platform calls `onAvailable`
                // at once for the current network, which must not ask twice.
                runCatching {
                    manager?.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                        override fun onAvailable(network: Network) = keeper.networkAvailable()
                    })
                }
            }
            return keeper
        }
    }
}

/** `remote.hosted` (`nz_remote::host::HOSTED_KEY`), disk only: one indexed SELECT. */
private fun hostedOnDisk(): Boolean =
    runCatching { NzBridge.core?.settings()?.get("remote.hosted") == "true" }.getOrDefault(false)
