package fr.neezer.mobile.car

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import com.google.android.gms.location.ActivityRecognition
import com.google.android.gms.location.ActivityTransition
import com.google.android.gms.location.ActivityTransitionRequest
import com.google.android.gms.location.ActivityTransitionResult
import com.google.android.gms.location.DetectedActivity

/**
 * « The phone is now in a car »: Google Play services' activity-recognition
 * transition for IN_VEHICLE.
 *
 * Opening a navigation app emits nothing a third-party app can hear, so before
 * this the GPS trigger noticed Maps only at the 15-minute job, a ladder rung
 * (screen on only) or the music's one-a-minute look — and, on Android 15, could
 * not start the service from any of those. An activity-recognition transition
 * is both the missing EVENT and one of the documented exemptions from the
 * background foreground-service start restriction (developer.android.com,
 * *Restrictions on starting a foreground service from the background*:
 * « Your app receives an event that's related to geofencing or activity
 * recognition transition »). Entering a vehicle looks at once and arms the
 * wake-up ladder (the map is often opened a minute later); leaving it looks
 * once, and the mode ends through the usual rule.
 *
 * Needs ACTIVITY_RECOGNITION (a runtime grant from Android 10; the settings
 * screen asks for it while the GPS trigger is on). Without it, or without Play
 * services, nothing is registered and the other triggers stay as they were.
 */
internal object CarDriving {
    const val ACTION_DRIVE = "fr.neezer.mobile.car.action.CAR_DRIVE"
    private const val REQUEST = 4213

    /** Per process: a reboot or a new process registers again (the platform forgets). */
    @Volatile
    private var registered = false

    val permission: String
        get() = if (Build.VERSION.SDK_INT >= 29) {
            Manifest.permission.ACTIVITY_RECOGNITION
        } else {
            "com.google.android.gms.permission.ACTIVITY_RECOGNITION"
        }

    fun permitted(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    // The grant is checked by [permitted] just above the call; lint cannot see
    // through the version-dependent permission name.
    @SuppressLint("MissingPermission")
    fun register(context: Context) {
        if (registered) return
        val app = context.applicationContext
        if (!permitted(app)) return
        try {
            val request = ActivityTransitionRequest(
                listOf(
                    ActivityTransition.Builder()
                        .setActivityType(DetectedActivity.IN_VEHICLE)
                        .setActivityTransition(ActivityTransition.ACTIVITY_TRANSITION_ENTER)
                        .build(),
                    ActivityTransition.Builder()
                        .setActivityType(DetectedActivity.IN_VEHICLE)
                        .setActivityTransition(ActivityTransition.ACTIVITY_TRANSITION_EXIT)
                        .build(),
                ),
            )
            registered = true
            ActivityRecognition.getClient(app)
                .requestActivityTransitionUpdates(request, pendingIntent(app))
                .addOnFailureListener { registered = false }
        } catch (_: Exception) {
            // SecurityException (grant revoked between the check and here), no
            // Play services: the other triggers remain.
            registered = false
        }
    }

    @SuppressLint("MissingPermission")
    fun unregister(context: Context) {
        val app = context.applicationContext
        // A registration made by an earlier process survives it (Play services
        // keeps it until a reboot): without a grant there is none to remove.
        if (!registered && !permitted(app)) return
        registered = false
        try {
            ActivityRecognition.getClient(app).removeActivityTransitionUpdates(pendingIntent(app))
        } catch (_: Exception) {
        }
    }

    /**
     * What a batch of transitions means for the car: true = entered a vehicle,
     * false = left it, null = nothing about vehicles. The LAST vehicle event
     * wins (a batch can carry an enter and its exit after a short stop).
     * Pure: `CarGesturesTest` holds it.
     */
    fun verdict(events: List<Pair<Int, Int>>): Boolean? {
        val last = events.lastOrNull { it.first == DetectedActivity.IN_VEHICLE } ?: return null
        return last.second == ActivityTransition.ACTIVITY_TRANSITION_ENTER
    }

    private fun pendingIntent(app: Context): PendingIntent {
        // Play services writes the result into the intent's extras: MUTABLE is
        // required on Android 12+, and the intent is explicit to our receiver.
        val mutable = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        return PendingIntent.getBroadcast(
            app,
            REQUEST,
            Intent(app, CarDriveReceiver::class.java).setAction(ACTION_DRIVE),
            PendingIntent.FLAG_UPDATE_CURRENT or mutable,
        )
    }
}

/** The IN_VEHICLE transitions of [CarDriving]. */
class CarDriveReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != CarDriving.ACTION_DRIVE) return
        if (!ActivityTransitionResult.hasResult(intent)) return
        val result = ActivityTransitionResult.extractResult(intent) ?: return
        val entered = CarDriving.verdict(
            result.transitionEvents.map { it.activityType to it.transitionType },
        ) ?: return
        val app = context.applicationContext
        val pending = goAsync()
        if (entered) {
            CarWatch.watch(app) { pending.finish() }
        } else {
            CarWatch.evaluate(app) { pending.finish() }
        }
    }
}
