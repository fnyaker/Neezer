package fr.neezer.mobile.car

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger

/**
 * A stand-in for the navigation app: one full-screen view that counts every
 * finger that lands on it. The car card sits over it; a tap beside the card
 * must reach it.
 */
class TouchProbeActivity : Activity() {
    val downs = AtomicInteger(0)

    /** Where each finger landed, in screen pixels. */
    val landed: MutableList<Pair<Int, Int>> = Collections.synchronizedList(mutableListOf())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(
            object : View(this) {
                override fun onTouchEvent(event: MotionEvent): Boolean {
                    if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                        downs.incrementAndGet()
                        landed += event.rawX.toInt() to event.rawY.toInt()
                    }
                    return true
                }
            }.apply { setBackgroundColor(Color.rgb(40, 60, 90)) },
        )
    }
}
