package fr.neezer.mobile.feature.nowplaying

import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import fr.neezer.mobile.designsystem.NzRadius
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.designsystem.nzDuration

/**
 * Whether the rail's right end says how much is LEFT instead of how long the
 * title is (`TimeEnd.svelte`, `ui.timeLeft`). A trace of the interface, not a
 * setting: one key of this device, read once (`LibraryPrefs`' pattern).
 */
internal object TimeLeft {
    var on by mutableStateOf(false)
        private set
    private var read = false

    private fun prefs(context: Context) = context.getSharedPreferences("player", Context.MODE_PRIVATE)

    fun load(context: Context) {
        if (read) return
        read = true
        on = prefs(context).getBoolean(KEY, false)
    }

    fun toggle(context: Context) {
        on = !on
        prefs(context).edit().putBoolean(KEY, on).apply()
    }

    /** A test's own fresh process: the next [load] reads the device again. */
    internal fun forget() {
        read = false
        on = false
    }

    private const val KEY = "time.left"
}

/** What the rail's right end says. */
internal fun timeEnd(playedS: Double, durationS: Double, left: Boolean): String =
    if (left && durationS > 0.0) {
        "-${nzDuration((durationS.toInt() - playedS.toInt()).coerceAtLeast(0))}"
    } else {
        nzDuration(durationS.toInt())
    }

internal const val TIME_LEFT_LABEL = "Afficher le temps restant"
internal const val TIME_TOTAL_LABEL = "Afficher la durée du titre"

/** The rail's right end: a tap swaps the title's length for what is left of it. */
@Composable
internal fun TimeEnd(second: State<Int>, durationS: Double) {
    val context = LocalContext.current
    val end = remember(context) { TimeLeft.apply { load(context) } }
    val style = Sillon.type.mono
    Box(
        Modifier
            .fillMaxHeight()
            .clip(RoundedCornerShape(NzRadius.field))
            .clickable(
                role = Role.Button,
                onClickLabel = if (end.on) TIME_TOTAL_LABEL else TIME_LEFT_LABEL,
            ) { end.toggle(context) },
        contentAlignment = Alignment.CenterEnd,
    ) {
        if (end.on) {
            // The widest it will be: the rail beside it never changes length
            // while the minutes run down.
            Text(
                text = timeEnd(0.0, durationS, left = true),
                style = style,
                maxLines = 1,
                modifier = Modifier.alpha(0f).clearAndSetSemantics {},
            )
        }
        Text(timeEnd(second.value.toDouble(), durationS, end.on), style = style, color = Sillon.colors.dim, maxLines = 1)
    }
}
