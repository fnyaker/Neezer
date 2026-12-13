package fr.neezer.mobile.car

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowManager

/**
 * The door Android 15 left for an AUTOMATIC start of the car mode.
 *
 * A foreground service cannot be started from the background (Android 12+),
 * and of the documented exemptions the car mode had relied on « the app holds
 * SYSTEM_ALERT_WINDOW ». For an app that targets Android 15 (this one: target
 * 35) that exemption now needs the app to « currently have a visible overlay
 * window » (developer.android.com, *Restrictions on starting a foreground
 * service from the background*). The card IS an overlay, but it lives in the
 * service that cannot start — so every automatic path (the car radio, the
 * 15-minute job, the wake-up ladder, the drive detection) was refused unless
 * the person had also lifted the battery optimisation, while the tile, a user
 * action, always worked: exactly the reported « il démarre depuis la tuile,
 * pas tout seul ».
 *
 * So the automatic start first puts up the smallest visible overlay (1 px,
 * transparent, not touchable, 0.8 alpha like every pass-through window of the
 * car), waits for its first frame to be on screen, starts the service, and
 * removes the window as soon as the service is in the foreground (it then
 * draws its own card) or after [HOLD_MS] at most. Nothing is shown to the
 * person that the card itself would not show a moment later.
 *
 * Not needed (and not used) below Android 15, without the overlay grant (the
 * start is refused anyway, and the « Démarrer » notification remains), or when
 * the battery optimisation is already off (another exemption).
 */
internal object CarLaunchWindow {
    private const val HOLD_MS = 5_000L
    /** Without a frame-commit callback (API < 29), the frame is given this long. */
    private const val FRAME_MS = 120L

    private val main = Handler(Looper.getMainLooper())
    private var view: View? = null
    private var manager: WindowManager? = null
    private val timeout = Runnable { removeNow() }

    fun needed(context: Context): Boolean =
        Build.VERSION.SDK_INT >= 35 &&
            CarPermissions.hasOverlay(context) &&
            !CarPermissions.canStartAlone(context)

    /**
     * Run [start] once a visible overlay of this app is on screen (or at once
     * when that is impossible: the start then meets the platform's own answer,
     * which [CarModeService] already handles). [start] runs on the main thread.
     */
    fun startWith(context: Context, start: () -> Unit) {
        val app = context.applicationContext
        main.post {
            if (view != null) {
                // One is already up (two triggers in the same second).
                start()
                return@post
            }
            val ctx = windowContext(app)
            val wm = ctx.getSystemService(WindowManager::class.java)
            if (wm == null) {
                start()
                return@post
            }
            val ghost = View(ctx).apply {
                setBackgroundColor(Color.TRANSPARENT)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            val params = WindowManager.LayoutParams(
                1,
                1,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                alpha = 0.8f
            }
            try {
                wm.addView(ghost, params)
            } catch (_: Exception) {
                start()
                return@post
            }
            view = ghost
            manager = wm
            main.postDelayed(timeout, HOLD_MS)
            var fired = false
            val fire = Runnable {
                if (!fired) {
                    fired = true
                    start()
                }
            }
            if (Build.VERSION.SDK_INT >= 29) {
                ghost.viewTreeObserver.registerFrameCommitCallback { main.post(fire) }
            }
            // The commit callback is the signal; this is the floor for older
            // releases and for a frame that never commits.
            main.postDelayed(fire, if (Build.VERSION.SDK_INT >= 29) FRAME_MS * 3 else FRAME_MS)
        }
    }

    /** The service is in the foreground (or gone): the ghost has done its job. */
    fun release() {
        main.post { removeNow() }
    }

    private fun removeNow() {
        main.removeCallbacks(timeout)
        val ghost = view ?: return
        view = null
        val wm = manager
        manager = null
        try {
            wm?.removeViewImmediate(ghost)
        } catch (_: Exception) {
        }
    }

    /** A context that may own an overlay window (Android 11+ wants a window context). */
    private fun windowContext(app: Context): Context {
        if (Build.VERSION.SDK_INT < 30) return app
        return try {
            val display = app.getSystemService(DisplayManager::class.java)
                ?.getDisplay(Display.DEFAULT_DISPLAY) ?: return app
            app.createDisplayContext(display)
                .createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
        } catch (_: Exception) {
            app
        }
    }
}
