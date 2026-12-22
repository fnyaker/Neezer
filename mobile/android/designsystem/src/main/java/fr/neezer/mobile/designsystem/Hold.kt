package fr.neezer.mobile.designsystem

import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics

/**
 * A page's sleeve and title held down open what its « … » opens
 * (`CollectionActions.svelte#bandMenu`), and nothing on a plain tap: they stay
 * still under a finger that only scrolls. `null`: a page with no menu, a plain
 * picture. [label] is for a menu no button opens: TalkBack then offers it here;
 * where « … » stands, that button is its door and a second one is noise.
 */
@Composable
fun nzHold(onHold: (() -> Unit)?, label: String? = null): Modifier {
    val hold by rememberUpdatedState(onHold)
    val haptics = LocalHapticFeedback.current
    if (onHold == null) return Modifier
    val press = Modifier.pointerInput(Unit) {
        detectTapGestures(
            onLongPress = {
                haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                hold?.invoke()
            },
        )
    }
    if (label == null) return press
    return press.semantics {
        onLongClick(label = label) {
            hold?.invoke()
            hold != null
        }
    }
}
