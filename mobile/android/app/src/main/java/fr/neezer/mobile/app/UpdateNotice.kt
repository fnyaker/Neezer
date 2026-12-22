package fr.neezer.mobile.app

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import fr.neezer.mobile.designsystem.Icon
import fr.neezer.mobile.designsystem.NzDur
import fr.neezer.mobile.designsystem.NzEase
import fr.neezer.mobile.designsystem.NzGlassTier
import fr.neezer.mobile.designsystem.NzGlyph
import fr.neezer.mobile.designsystem.NzIconButton
import fr.neezer.mobile.designsystem.NzMinTouchTarget
import fr.neezer.mobile.designsystem.NzRadius
import fr.neezer.mobile.designsystem.NzSpacing
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.designsystem.nzGlass
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException

/**
 * « Une nouvelle version … est disponible » (`appversion.js#checkAndroidUpdate`):
 * asked once per launch, said once per version (the core remembers which). An
 * object, like `NzToasts`: a rotation must not lose a notice nobody has read.
 */
object UpdateNotice {
    private val asked = AtomicBoolean(false)

    var message by mutableStateOf<String?>(null)
        private set

    /**
     * [ask] the core, after the first screen is on the glass: the request it makes
     * then waits behind that screen's own (`Lane::Bulk`). A failure says nothing,
     * as on the web: nobody asked.
     */
    suspend fun check(ask: suspend () -> String?) {
        if (!asked.compareAndSet(false, true)) return
        try {
            // The first frame is being composed now; the second starts once it is drawn.
            repeat(2) { withFrameNanos { } }
            message = ask()
        } catch (stopped: CancellationException) {
            asked.set(false)
            throw stopped
        } catch (_: Exception) {
            // The next launch asks again.
        }
    }

    fun dismiss() {
        message = null
    }

    internal fun reset() {
        asked.set(false)
        message = null
    }
}

/**
 * The notice itself (`Notices.svelte`): one card floating under the status bar,
 * over the page and never in its flow, there until it is opened or closed.
 */
@Composable
fun UpdateNoticeHost(onOpen: () -> Unit, modifier: Modifier = Modifier) {
    val motion = Sillon.motion
    val colors = Sillon.colors
    val message = UpdateNotice.message
    // The words outlive the dismissal, for the exit to draw.
    val last = remember { arrayOfNulls<String>(1) }
    if (message != null) last[0] = message
    val rise = with(LocalDensity.current) { motion.moveM.roundToPx() }
    AnimatedVisibility(
        visible = message != null,
        modifier = modifier.padding(horizontal = NzSpacing.m, vertical = NzSpacing.xs),
        enter = fadeIn(motion.base()) +
            slideInVertically(motion.displaceOffset(NzDur.Base, NzEase.Enter)) { -rise },
        exit = fadeOut(motion.fast()) +
            slideOutVertically(motion.displaceOffset(NzDur.Fast, NzEase.Exit)) { -rise },
    ) {
        val card = RoundedCornerShape(NzRadius.card)
        Column(
            modifier = Modifier
                .widthIn(max = 560.dp)
                .fillMaxWidth()
                // Opaque under its glass: nothing is blurred here, and the page's
                // own words read through the sentence.
                .background(colors.bg, card)
                .nzGlass(card, NzGlassTier.Float)
                .padding(start = 14.dp, bottom = NzSpacing.xxs)
                .semantics { liveRegion = LiveRegionMode.Polite },
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
                Icon(NzGlyph.Info, size = 18.dp, tint = colors.dim, modifier = Modifier.padding(top = 14.dp))
                Text(
                    text = last[0].orEmpty(),
                    style = Sillon.type.bodySmall,
                    color = colors.tx,
                    modifier = Modifier.weight(1f).padding(top = 14.dp),
                )
                NzIconButton(
                    glyph = NzGlyph.Close,
                    contentDescription = "Masquer",
                    onClick = UpdateNotice::dismiss,
                    tint = colors.dim,
                )
            }
            // The pill is 32 dp in a 48 dp target: a whole button shouted.
            Box(
                modifier = Modifier
                    .padding(start = 18.dp + NzSpacing.s)
                    .heightIn(min = NzMinTouchTarget)
                    .clickable(
                        interactionSource = null,
                        indication = null,
                        role = Role.Button,
                    ) {
                        UpdateNotice.dismiss()
                        onOpen()
                    },
                contentAlignment = Alignment.CenterStart,
            ) {
                Text(
                    text = "Installer",
                    style = Sillon.type.label,
                    color = colors.onac,
                    modifier = Modifier
                        .background(colors.ac, RoundedCornerShape(NzRadius.pill))
                        .padding(horizontal = 14.dp, vertical = 7.dp),
                )
            }
        }
    }
}
