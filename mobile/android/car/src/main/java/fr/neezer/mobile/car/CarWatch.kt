package fr.neezer.mobile.car

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.BatteryManager
import android.os.PowerManager
import android.os.SystemClock
import java.util.concurrent.Executors

/**
 * What starts the car mode when nobody is looking, without a service of its own:
 * the Bluetooth and boot broadcasts, the wake-up ladder armed after a drive (or
 * from the app itself) and, while the app plays music in a charging car, one
 * look a minute in the process the player already keeps alive. The periodic job
 * is the only net when no event at all happens. Android has no third-party
 * callback for "an app came to the foreground" (`UsageStatsManager`'s observers
 * are system APIs), so the foreground app is read on those occasions only.
 */
object CarWatch {
    private const val JOB_ID = 4211
    private const val PERIOD_MS = 15 * 60 * 1000L
    private const val SINK_WAIT_MS = 4_000L
    private const val SINK_POLL_MS = 250L

    private val worker = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "car-watch").apply { isDaemon = true }
    }

    /**
     * Look now and arm the ladder. [bluetoothSink]: the broadcast itself said a
     * Bluetooth AUDIO profile (A2DP / headset) just connected. AudioManager
     * lists the new output only once the audio route follows, often a second
     * or two later, and the look then saw no car radio and waited for the next
     * rung — which needs the screen ON, so a phone in a pocket never started.
     * The look now waits up to [SINK_WAIT_MS] for the route to appear (the
     * service's own trigger reads the same AudioManager, so starting before it
     * lists the sink would end the mode at its first state).
     */
    fun watch(
        context: Context,
        bluetoothSink: Boolean = false,
        done: (() -> Unit)? = null,
    ) = look(context, 0, done, bluetoothSink)

    fun evaluate(context: Context, done: (() -> Unit)? = null) = look(context, -1, done)

    fun step(context: Context, ladder: Int, done: (() -> Unit)? = null) {
        val app = context.applicationContext
        val next = CarLifecycle.nextRung(ladder, carMusic(app))
        look(context, next, done)
    }

    fun disarm(context: Context) {
        val app = context.applicationContext
        cancelWake(app)
        cancelJob(app)
        // The drive detection stays: « Arrêter » is the answer for THIS drive,
        // and the next car the phone gets into is a new event of the person's.
    }

    fun rearm(context: Context) {
        val app = context.applicationContext
        if (!CarModeService.autoStartAllowed(app)) {
            cancelWake(app)
            cancelJob(app)
            CarDriving.unregister(app)
            return
        }
        ensureJob(app)
        CarDriving.register(app)
        if (interactive(app)) scheduleWake(app, CarLifecycle.wakeAfter(0) ?: 0L, 0)
    }

    private fun look(
        context: Context,
        ladder: Int,
        done: (() -> Unit)?,
        bluetoothSink: Boolean = false,
    ) {
        val app = context.applicationContext
        worker.execute {
            // The start (when there is one) finishes `done` itself, once it has
            // really been attempted on the main thread.
            var handedOver = false
            try {
                if (!CarModeService.autoStartAllowed(app)) {
                    cancelWake(app)
                    cancelJob(app)
                    CarDriving.unregister(app)
                    return@execute
                }
                ensureJob(app)
                CarDriving.register(app)
                if (CarModeService.isRunning()) {
                    CarModeService.refresh(app)
                    return@execute
                }
                if (activeNow(app, bluetoothSink)) {
                    handedOver = true
                    CarModeService.detected(app, done)
                    return@execute
                }
                if (ladder < 0 || !interactive(app)) return@execute
                val after = CarLifecycle.wakeAfter(ladder) ?: return@execute
                scheduleWake(app, after, ladder)
            } finally {
                if (!handedOver) done?.invoke()
            }
        }
    }

    /**
     * A car with the app's music playing: the screen is on and the phone is
     * charging. That is the one case where the ladder keeps looking past its
     * last rung, because the next thing the person does is open the map.
     */
    private fun carMusic(context: Context): Boolean {
        if (!interactive(context)) return false
        val audio = context.getSystemService(AudioManager::class.java) ?: return false
        val playing = try {
            audio.isMusicActive
        } catch (_: Exception) {
            false
        }
        return playing && plugged(context)
    }

    private fun plugged(context: Context): Boolean {
        val battery = try {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        } catch (_: Exception) {
            null
        } ?: return false
        return battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
    }

    private fun activeNow(context: Context, sinkHint: Boolean = false): Boolean {
        val prefs = CarPrefs(context)
        val usage = prefs.gpsWatching
        val gps = if (usage) gpsPackageInFront(context, prefs.gpsPackages) else null
        val sink = prefs.bluetoothTrigger &&
            (bluetoothSink(context) || (sinkHint && awaitBluetoothSink(context)))
        return CarVisibility.wanted(
            gpsTrigger = prefs.gpsTrigger,
            bluetoothTrigger = prefs.bluetoothTrigger,
            gpsUsable = usage,
            gpsInFront = gps != null,
            bluetoothSink = sink,
        )
    }

    @Suppress("DEPRECATION")
    private fun gpsPackageInFront(context: Context, packages: Set<String>): String? {
        val usage = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
            ?: return null
        val now = System.currentTimeMillis()
        val events = try {
            usage.queryEvents(now - CarTrigger.SEED_MS, now)
        } catch (_: Exception) {
            null
        } ?: return null
        val event = UsageEvents.Event()
        var last: String? = null
        var at = 0L
        while (events.hasNextEvent()) {
            events.getNextEvent(event)
            if (event.eventType != UsageEvents.Event.MOVE_TO_FOREGROUND) continue
            if (event.timeStamp < at) continue
            val name = event.packageName ?: continue
            if (name in CarForegroundScan.OVERLAYS) continue
            at = event.timeStamp
            last = name
        }
        return last?.takeIf { it in packages }
    }

    /** The worker thread waits (bounded) for a just-connected radio's audio route. */
    private fun awaitBluetoothSink(context: Context): Boolean {
        var waited = 0L
        while (waited < SINK_WAIT_MS) {
            try {
                Thread.sleep(SINK_POLL_MS)
            } catch (_: InterruptedException) {
                return false
            }
            waited += SINK_POLL_MS
            if (bluetoothSink(context)) return true
        }
        return false
    }

    private fun bluetoothSink(context: Context): Boolean {
        val audio = context.getSystemService(AudioManager::class.java) ?: return false
        val devices = try {
            audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        } catch (_: Exception) {
            null
        } ?: return false
        return devices.any { CarTrigger.isBluetoothSink(it.type) }
    }

    private fun interactive(context: Context): Boolean =
        (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)?.isInteractive != false

    private fun ensureJob(context: Context) {
        val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
        try {
            if (scheduler.getPendingJob(JOB_ID) != null) return
            val job = JobInfo.Builder(
                JOB_ID,
                ComponentName(context, CarWatchJobService::class.java)
            )
                .setPeriodic(PERIOD_MS)
                .setPersisted(true)
                .build()
            scheduler.schedule(job)
        } catch (_: Exception) {
        }
    }

    private fun cancelJob(context: Context) {
        try {
            context.getSystemService(JobScheduler::class.java)?.cancel(JOB_ID)
        } catch (_: Exception) {
        }
    }

    private fun scheduleWake(context: Context, afterMs: Long, rung: Int) {
        val alarm = context.getSystemService(AlarmManager::class.java) ?: return
        try {
            alarm.set(
                AlarmManager.ELAPSED_REALTIME,
                SystemClock.elapsedRealtime() + afterMs,
                CarWakeReceiver.intent(context, rung),
            )
        } catch (_: Exception) {
        }
    }

    private fun cancelWake(context: Context) {
        val alarm = context.getSystemService(AlarmManager::class.java) ?: return
        try {
            alarm.cancel(CarWakeReceiver.intent(context, 0))
        } catch (_: Exception) {
        }
    }
}
