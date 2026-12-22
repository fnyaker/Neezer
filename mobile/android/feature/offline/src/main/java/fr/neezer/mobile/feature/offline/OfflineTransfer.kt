package fr.neezer.mobile.feature.offline

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Build
import androidx.work.CoroutineWorker
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import fr.neezer.mobile.designsystem.nzCount
import fr.neezer.mobile.designsystem.nzNumber
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

/**
 * Keeps the PROCESS alive while the Rust download worker transfers (lot MB15).
 *
 * Android owns no transfer here: `nz-offline`'s `nz-bulk` thread does the
 * transfers on `Lane::Bulk`, and this class only stops the system from killing
 * the process — `docs/agents/mobile.md` *Background downloads*:
 *
 * - **API ≥ 34: a user-initiated data transfer job** (`setUserInitiated(true)`),
 *   the platform's own path for a download the person asked for (6 h, no
 *   `dataSync` cap), granted because the app is in the foreground when they press
 *   the button;
 * - **below: a WorkManager `dataSync` foreground worker**, kept only while the
 *   queue is non-empty.
 *
 * Both stop as soon as the queue empties, and neither is a source of truth: the
 * queue is SQLite rows, so a kill resumes from the store on the next start
 * (rule 2) — [TransferPolicy] is the two decisions a test holds.
 */
object OfflineTransfer {
    /** The job's id: one, so a second request replaces the first. */
    const val JOB_ID = 8_151

    /** The notification channel the `dataSync` worker uses below API 34. */
    const val CHANNEL_ID = "neezer-downloads"

    /**
     * Schedule the transfer for whatever the queue holds now.
     *
     * The SDK check is written HERE, as a plain `if`, and not only inside
     * [TransferPolicy]: `lint` refuses a `setUserInitiated` call it cannot see
     * guarded by the version that introduced it (API 34), and the guard is also
     * the truth — [TransferPolicy.kind] states the same threshold for a test.
     */
    fun ensure(context: Context) {
        if (Build.VERSION.SDK_INT >= TransferPolicy.USER_INITIATED_API) {
            scheduleJob(context)
        } else {
            scheduleWorker(context)
        }
    }

    /** Ask the platform to stop keeping us alive (the queue emptied, a pause). */
    fun stop(context: Context) {
        runCatching {
            context.getSystemService(JobScheduler::class.java)?.cancel(JOB_ID)
        }
        runCatching { WorkManager.getInstance(context).cancelUniqueWork(TransferPolicy.WORK_NAME) }
    }

    @androidx.annotation.RequiresApi(TransferPolicy.USER_INITIATED_API)
    private fun scheduleJob(context: Context) {
        val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
        // Scheduling the SAME id again stops the running job first (`onStopJob`)
        // and queues a new one: a job already there is left alone, so a second
        // set queued while the first downloads does not cut the keep-alive.
        if (scheduler.getPendingJob(JOB_ID) != null) return
        val component = ComponentName(context, OfflineTransferJobService::class.java)
        val info = JobInfo.Builder(JOB_ID, component)
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            // A14's user-initiated transfer: the person pressed « Télécharger »,
            // so the system grants the long window instead of the dataSync cap.
            .setUserInitiated(true)
            .build()
        runCatching { scheduler.schedule(info) }
    }

    private fun scheduleWorker(context: Context) {
        val request = OneTimeWorkRequestBuilder<OfflineTransferWorker>()
            .setInputData(workDataOf("reason" to "downloads"))
            .build()
        runCatching {
            WorkManager.getInstance(context).enqueueUniqueWork(
                TransferPolicy.WORK_NAME,
                // KEEP, not REPLACE: a worker already watching the queue goes on
                // (REPLACE cancelled it and started over for every new set).
                androidx.work.ExistingWorkPolicy.KEEP,
                request,
            )
        }
    }

    /** The id of the summary a finished worker leaves (below API 34). */
    const val SUMMARY_ID = JOB_ID + 1

    /** The channel, created once (LOW: no sound over the music). */
    internal fun channel(context: Context): NotificationManager? {
        val manager = context.getSystemService(NotificationManager::class.java)
        if (manager?.getNotificationChannel(CHANNEL_ID) == null) {
            manager?.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    "Téléchargements",
                    // LOW: the person sees it in the shade when they look, and it
                    // makes no sound over the music (rule 1: nothing on the
                    // speakers the person did not ask for).
                    NotificationManager.IMPORTANCE_LOW,
                ),
            )
        }
        return manager
    }

    /** The ongoing notification while the queue works: what, how far. */
    fun progressNotification(context: Context, state: DownloadsModel.State): Notification {
        channel(context)
        val (done, total) = TransferNotes.counts(state)
        // `Notification.Builder` and not `NotificationCompat`: this module does
        // not depend on `androidx.core` (the version catalog is MB0's, one lot
        // owns it) and minSdk 26 has the channel constructor anyway. The glyph
        // is the platform's: the app's own `ic_stat_neezer` lives in `:app` (LG1),
        // and a library module cannot read `:app`'s resources (MB0's lesson).
        return Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(TransferNotes.progressTitle(state))
            .setContentText(TransferNotes.progressText(state))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setProgress(total.coerceAtLeast(0), done.coerceAtLeast(0), total <= 0)
            .build()
    }

    /**
     * What the queue DID, left in the shade once it settled (rule 2): the
     * count, and one line per failure with its cause.
     */
    fun summaryNotification(context: Context, state: DownloadsModel.State, seen: Set<String>): Notification? {
        val text = TransferNotes.summary(state, seen) ?: return null
        channel(context)
        return Notification.Builder(context, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle(text.title)
            .setContentText(text.lines.firstOrNull() ?: "")
            .setStyle(Notification.BigTextStyle().bigText(text.lines.joinToString("\n")))
            .setOngoing(false)
            .setAutoCancel(true)
            .build()
    }

    /** The notification a `dataSync` worker must show while it runs. */
    fun foregroundInfo(context: Context, state: DownloadsModel.State): ForegroundInfo =
        ForegroundInfo(JOB_ID, progressNotification(context, state))
}

/**
 * The words the transfer's notifications print, from the model's state: pure,
 * so a JVM test holds them without a device.
 */
object TransferNotes {
    /** What a settled queue says: a title and one line per failure. */
    data class Summary(val title: String, val lines: List<String>)

    /** Titles done and wanted across the sets still working. */
    fun counts(state: DownloadsModel.State): Pair<Int, Int> {
        val working = state.sets.filter { it.running }
        return working.sumOf { it.done.toInt() } to working.sumOf { it.total.toInt() }
    }

    fun progressTitle(state: DownloadsModel.State): String =
        state.running?.title?.takeIf { it.isNotBlank() } ?: "Téléchargements hors ligne"

    /** Remembers the contexts working in [state] (the summary's scope). */
    fun note(seen: MutableSet<String>, state: DownloadsModel.State) {
        state.sets.filter { it.running }.forEach { seen += it.context }
    }

    fun progressText(state: DownloadsModel.State): String {
        val (done, total) = counts(state)
        val count = if (total > 0) "$done / $total" else "En file"
        val bytes = state.running?.takeIf { it.bytes > 0uL }?.let(::bytesText)
        return when {
            state.paused -> "En pause — $count"
            bytes != null -> "$count — $bytes"
            // The worker's own sentence when it is waiting (the server
            // preparing titles, no link): never a silent « 3 / 10 ».
            state.note != null && state.running == null -> "$count — ${state.note}"
            else -> count
        }
    }

    /**
     * What the sets [seen] working during this window did — never the whole
     * history of the device's sets. `null` when none worked.
     */
    fun summary(state: DownloadsModel.State, seen: Set<String>): Summary? {
        val sets = state.sets.filter { it.context in seen }
        if (sets.isEmpty()) return null
        val done = sets.sumOf { it.done.toInt() }
        val total = sets.sumOf { it.total.toInt() }
        val failures = sets.flatMap { it.failures }
        val title = if (failures.isEmpty()) {
            nzCount(done, "titre téléchargé", "titres téléchargés")
        } else {
            "${nzNumber(done)}/${nzCount(total, "téléchargé")}, ${nzCount(failures.size, "échec")}"
        }
        return Summary(title, failures.take(MAX_LINES) + listOfNotNull(
            (failures.size - MAX_LINES).takeIf { it > 0 }?.let { "et ${nzCount(it, "autre échec", "autres échecs")}" },
        ))
    }

    private const val MAX_LINES = 6
}

/**
 * Starts the downloads' worker at launch and keeps the process alive while it
 * works (audit 2026-12-04, defect 2).
 *
 * The worker was attached only by the first screen that drew a download button,
 * and nothing ever called [OfflineTransfer.ensure]: a queue left by a killed
 * process waited for the person to open an album, and a download in progress
 * died with the process as soon as the screen went off. Now the shell calls
 * [launch] once, after its first frame; it binds the worker (which resumes the
 * SQLite queue by itself) and asks for the keep-alive each time the queue
 * starts working.
 */
object OfflineStartup {
    private val started = java.util.concurrent.atomic.AtomicBoolean(false)

    /** The process's: the watch outlives any activity (Android kills it). */
    private val processScope by lazy {
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate + DownloadGuard.handler)
    }

    /** Once per process; the second call is a no-op. Call it on the main thread. */
    fun launch(context: Context, scope: CoroutineScope = processScope) {
        if (!started.compareAndSet(false, true)) return
        val app = context.applicationContext
        val model = OfflineHost.model()
        model.start()
        scope.launch {
            model.state
                .map(::keepAlive)
                .distinctUntilChanged()
                .collect { working -> if (working) OfflineTransfer.ensure(app) }
        }
    }

    /** The queue holds work the person asked for and is not paused. */
    fun keepAlive(state: DownloadsModel.State): Boolean =
        !state.loading && !state.paused && state.sets.any { it.running }

    /**
     * The transfer's end: the queue emptied OR was paused (a paused set stays
     * `running` on the Rust side — `pending > 0` — so « nothing running » alone
     * kept the foreground work held for up to 6 h behind a pause).
     */
    fun settled(state: DownloadsModel.State): Boolean = !state.loading && !keepAlive(state)
}

/** Which platform path keeps the process alive (`docs/agents/mobile.md`). */
enum class TransferKind {
    /** API ≥ 34: `JobService` + `setUserInitiated(true)`. */
    UserInitiated,

    /** Below: WorkManager with a `dataSync` foreground notification. */
    ForegroundWorker,
}

/** The two decisions, in one place a JVM test holds without an emulator. */
object TransferPolicy {
    /** The one work name: a second `ensure` replaces the first. */
    const val WORK_NAME = "neezer-downloads"

    /** API 34 introduced user-initiated data transfer jobs. */
    const val USER_INITIATED_API = 34

    fun kind(sdkInt: Int): TransferKind =
        if (sdkInt >= USER_INITIATED_API) TransferKind.UserInitiated else TransferKind.ForegroundWorker

    /**
     * Whether the process must be kept alive: ONLY while the queue holds
     * something to fetch. An empty queue with a permanent notification is the
     * bug rule 2 warns about.
     */
    fun keepAlive(pending: Int, active: Int): Boolean = pending + active > 0
}

/**
 * The API-34 job: start the worker, then watch the queue and finish when it
 * empties. `onStopJob` pauses the Rust worker (the files already published stay,
 * a half file stays `active` for the next start) and does not reschedule by
 * itself: the next launch or the next tap schedules it again.
 */
// `SpecifyJobSchedulerIdRange`: the range IS declared — this module's manifest
// carries `androidx.work.jobSchedulerIdStartInclusive/EndInclusive` (810000..810100)
// and this service's id is outside it, so nothing collides at runtime. Lint's
// check only reads the manifest of the module it is analysing, and the range is
// a fact of the APP once the manifests merge; suppressing it here is saying so,
// not hiding an unfixed report (the merger is what the next build proves).
@SuppressLint("SpecifyJobSchedulerIdRange")
class OfflineTransferJobService : JobService() {
    private var scope: CoroutineScope? = null
    private var watcher: Job? = null

    override fun onStartJob(params: JobParameters?): Boolean {
        val model = OfflineHost.model()
        // A user-initiated job MUST post its notification at once (the system
        // stops the job and reports an ANR otherwise): it was never posted.
        notify(params, OfflineTransfer.progressNotification(this, model.state.value), detach = false)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + DownloadGuard.handler)
        this.scope = scope
        val seen = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        watcher = scope.launch {
            model.start()
            // The notification follows the queue (what, how far)…
            val progress = launch {
                model.state
                    .map {
                        TransferNotes.note(seen, it)
                        TransferNotes.progressTitle(it) to TransferNotes.progressText(it)
                    }
                    .distinctUntilChanged()
                    .collect {
                        notify(params, OfflineTransfer.progressNotification(this@OfflineTransferJobService, model.state.value), detach = false)
                    }
            }
            // …and the queue's own state is the end: nothing here is a clock.
            val settled = runCatching {
                withTimeout(6 * 60 * 60 * 1000L) {
                    model.state.first { state -> OfflineStartup.settled(state) }
                }
            }
            progress.cancel()
            // What it did stays in the shade, failures and causes included
            // (rule 2); the ongoing notification is replaced by it.
            OfflineTransfer.summaryNotification(this@OfflineTransferJobService, model.state.value, seen)
                ?.let { notify(params, it, detach = true) }
            // A timeout with work left asks the system for another window.
            jobFinished(params, settled.isFailure && model.state.value.sets.any { it.running })
        }
        return true
    }

    private fun notify(params: JobParameters?, notification: Notification, detach: Boolean) {
        if (params == null || Build.VERSION.SDK_INT < TransferPolicy.USER_INITIATED_API) return
        runCatching {
            setNotification(
                params,
                OfflineTransfer.JOB_ID,
                notification,
                if (detach) JOB_END_NOTIFICATION_POLICY_DETACH else JOB_END_NOTIFICATION_POLICY_REMOVE,
            )
        }
    }

    /**
     * The system took the window back (a quota, the person's « Arrêter » in the
     * task manager). The Rust worker is NOT paused here any more: it was, and
     * nothing ever resumed it, so a stopped job left every later download
     * paused for good (audit 2026-12-04, defect 2). The worker simply goes on
     * while the process lives; a kill resumes from SQLite at the next launch.
     * Asked again unless the PERSON stopped it.
     */
    override fun onStopJob(params: JobParameters?): Boolean {
        scope?.cancel()
        scope = null
        watcher = null
        val byPerson = Build.VERSION.SDK_INT >= 31 &&
            params?.stopReason == JobParameters.STOP_REASON_USER
        return !byPerson && OfflineStartup.keepAlive(OfflineHost.model().state.value)
    }
}

/** Below API 34: the same watch, in a `dataSync` foreground worker. */
class OfflineTransferWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val model = OfflineHost.model()
        runCatching {
            setForeground(OfflineTransfer.foregroundInfo(applicationContext, model.state.value))
        }
        model.start()
        val seen = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val settled = kotlinx.coroutines.coroutineScope {
            // The notification follows the queue (what, how far)…
            val progress = launch {
                model.state
                    .map {
                        TransferNotes.note(seen, it)
                        TransferNotes.progressTitle(it) to TransferNotes.progressText(it)
                    }
                    .distinctUntilChanged()
                    .collect {
                        runCatching {
                            setForeground(OfflineTransfer.foregroundInfo(applicationContext, model.state.value))
                        }
                    }
            }
            // …and the state's own changes are the end; a settled queue ends the work.
            val settled = runCatching {
                withTimeout(6 * 60 * 60 * 1000L) {
                    model.state.first { state -> OfflineStartup.settled(state) }
                }
            }
            progress.cancel()
            settled
        }
        if (settled.isFailure) return Result.retry()
        // What it did stays in the shade once the foreground one goes (rule 2).
        OfflineTransfer.summaryNotification(applicationContext, model.state.value, seen)?.let { note ->
            runCatching {
                OfflineTransfer.channel(applicationContext)?.notify(OfflineTransfer.SUMMARY_ID, note)
            }
        }
        return Result.success()
    }
}
