package fr.neezer.mobile.designsystem

import androidx.activity.BackEventCompat
import androidx.activity.compose.BackHandler
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

/**
 * Whether the page composed here is the one on screen. The tab roots stay
 * composed while hidden (`KeepComposed`): what one of them left open must not
 * take the back of the page over it.
 */
val LocalNzOnScreen = compositionLocalOf { true }

/**
 * The system's back while something of this page is open (an edit mode, a
 * selection, a filter): it closes that, and only that.
 *
 * Composed only WHILE it is on: the dispatcher asks the last one added, so what
 * was opened last closes first. A handler composed all along with `enabled`
 * toggled keeps the place of its page, under or over the wrong thing.
 */
@Composable
fun NzBackHandler(enabled: Boolean, onBack: () -> Unit) {
    if (enabled && LocalNzOnScreen.current) BackHandler(onBack = onBack)
}

/** How far a back gesture pulls the sheet down before it commits: a hint of the exit. */
private const val BACK_PULL = 0.12f

/** The sheet's own back: the gesture pulls it (`0..1`), its end dismisses it. */
@Stable
internal class NzSheetPull {
    val fraction = Animatable(0f)

    fun offset(height: Int): Int = (fraction.value * BACK_PULL * height).toInt()
}

@Composable
internal fun rememberSheetBack(shown: Boolean, onDismiss: () -> Unit): NzSheetPull {
    val motion = Sillon.motion
    val pull = remember { NzSheetPull() }
    val scope = rememberCoroutineScope()
    val dismiss by rememberUpdatedState(onDismiss)
    LaunchedEffect(shown) { if (shown) pull.fraction.snapTo(0f) }
    if (shown && LocalNzOnScreen.current) {
        PredictiveBackHandler { progress: Flow<BackEventCompat> ->
            val settle = suspend { pull.fraction.animateTo(0f, motion.tween(NzDur.Fast)); Unit }
            try {
                progress.collect { if (motion.moves) pull.fraction.snapTo(it.progress) }
            } catch (e: CancellationException) {
                scope.launch { settle() }
                throw e
            }
            dismiss()
            // A sheet that closes leaves from where the finger had it (this
            // handler is gone on the next frame); one that asks first comes back.
            settle()
        }
    }
    return pull
}
