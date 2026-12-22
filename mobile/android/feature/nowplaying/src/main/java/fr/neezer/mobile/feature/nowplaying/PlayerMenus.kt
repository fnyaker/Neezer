package fr.neezer.mobile.feature.nowplaying

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.ui.graphics.TransformOrigin
import fr.neezer.mobile.designsystem.NzDur
import fr.neezer.mobile.designsystem.NzEase
import fr.neezer.mobile.designsystem.NzMotionLevel
import androidx.compose.ui.window.PopupProperties
import fr.neezer.mobile.designsystem.Icon
import fr.neezer.mobile.designsystem.NzGlyph
import fr.neezer.mobile.designsystem.NzIconButton
import fr.neezer.mobile.designsystem.NzMinTouchTarget
import fr.neezer.mobile.designsystem.NzRadius
import fr.neezer.mobile.designsystem.NzSpacing
import fr.neezer.mobile.designsystem.Sillon
import uniffi.nz_ffi.Quality
import uniffi.nz_ffi.SleepState
import uniffi.nz_ffi.SleepTimer

/**
 * The player's three small menus — `SleepButton.svelte`, `QualityMenu.svelte` and
 * `SpeedButton.svelte`, ported.
 *
 * Each is the same shape: a chip in the header, and a list that hangs from it over
 * a glass surface. What differs is where the VALUE lives, and that is the whole
 * point of this file:
 *
 * - **the quality is a setting** (the player's `AudioSettings.quality`) and takes
 *   effect at the next title, which the toast says;
 * - **the sleep timer is the player's deadline** (`PlayerApi.set_sleep`), and the
 *   badge reads the countdown the ENGINE keeps — a local tick would drift off the
 *   fade within a minute;
 * - **a podcast's rate is per SHOW**, remembered in the device's store
 *   (`lib/speed.js`) and applied through the player; it is absent for music,
 *   because nobody wants an album at 1,5×.
 */

/** `SLEEP_CHOICES`: the seven the SPA offers, in minutes. */
internal val SLEEP_CHOICES = listOf(5, 10, 15, 30, 45, 60, 90)

/**
 * A popup list over a Sillon surface: a card at the top-end of its chip, dismissed
 * by a tap anywhere else (the SPA's `svelte:window` click) or by Back.
 *
 * It POPS (`motion.js#pop`, O-rows of `transitions.md`): 200 ms in on the enter
 * curve from 0.96 at its top-end corner (where its chip is), 140 ms out on the
 * exit curve — the popup stays in the window until its exit has played. Reduced
 * motion keeps the fade only, eco shows and hides it at once (M13, M14).
 */
@Composable
internal fun NzPopupList(
    expanded: Boolean,
    onDismiss: () -> Unit,
    width: Int = 260,
    content: @Composable () -> Unit,
) {
    val presence = remember { MutableTransitionState(false) }
    presence.targetState = expanded
    if (!presence.currentState && !presence.targetState) return
    val colors = Sillon.colors
    val motion = Sillon.motion
    val origin = TransformOrigin(1f, 0f)
    val enter: EnterTransition = if (motion.level == NzMotionLevel.Off) {
        EnterTransition.None
    } else {
        fadeIn(motion.tween(NzDur.Base, NzEase.Enter)) +
            scaleIn(motion.tween(NzDur.Base, NzEase.Enter), initialScale = motion.scalePop, transformOrigin = origin)
    }
    val exit: ExitTransition = if (motion.level == NzMotionLevel.Off) {
        ExitTransition.None
    } else {
        fadeOut(motion.tween(NzDur.Fast, NzEase.Exit)) +
            scaleOut(motion.tween(NzDur.Fast, NzEase.Exit), targetScale = motion.scalePop, transformOrigin = origin)
    }
    Popup(
        alignment = Alignment.TopEnd,
        onDismissRequest = onDismiss,
        properties = PopupProperties(focusable = true),
    ) {
        AnimatedVisibility(visibleState = presence, enter = enter, exit = exit) {
            Column(
                Modifier
                    .widthIn(min = width.dp, max = width.dp)
                    .clip(RoundedCornerShape(NzRadius.card))
                    .background(colors.s2)
                    .padding(vertical = NzSpacing.s)
                    .verticalScroll(rememberScrollState()),
            ) {
                content()
            }
        }
    }
}

/** One row of a popup list: a label, an optional hint, an end note, a check when chosen. */
@Composable
internal fun MenuRow(
    label: String,
    hint: String? = null,
    selected: Boolean = false,
    /** What stands at the row's end, in the mono face: the hour a timer stops at. */
    end: String? = null,
    onClick: () -> Unit,
) {
    val colors = Sillon.colors
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = NzMinTouchTarget)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = NzSpacing.m, vertical = NzSpacing.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = label,
                style = Sillon.type.body,
                color = if (selected) colors.acText else colors.tx,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (hint != null) {
                Text(text = hint, style = Sillon.type.mono, color = colors.dim, maxLines = 1)
            }
        }
        if (end != null) Text(text = end, style = Sillon.type.mono, color = colors.dim, maxLines = 1)
        if (selected) Icon(glyph = NzGlyph.Check, size = 16.dp, tint = colors.acText, contentDescription = null)
    }
}

/** The hour a sleep timer of [minutes] set at [nowMillis] stops at: « 23:45 ». */
internal fun stopsAt(
    minutes: Int,
    nowMillis: Long,
    zone: java.time.ZoneId = java.time.ZoneId.systemDefault(),
): String = java.time.Instant.ofEpochMilli(nowMillis + minutes * 60_000L).atZone(zone)
    .format(java.time.format.DateTimeFormatter.ofPattern("HH:mm", java.util.Locale.FRANCE))

/** The moon: its menu sets a deadline, ends with the track, or cancels one. */
@Composable
internal fun SleepButton(sleep: SleepState?, model: NowPlayingModel) {
    var open by remember { mutableStateOf(false) }
    val colors = Sillon.colors
    val label = sleepLabel(sleep)
    Box {
        Box(
            Modifier
                .heightIn(min = NzMinTouchTarget)
                .widthIn(min = NzMinTouchTarget)
                .clip(RoundedCornerShape(NzRadius.field))
                .clickable(role = Role.Button) { open = !open }
                .padding(horizontal = NzSpacing.xs),
            contentAlignment = Alignment.Center,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(NzSpacing.xxs),
            ) {
                Icon(
                    glyph = NzGlyph.Moon,
                    size = 20.dp,
                    tint = if (sleep != null) colors.acText else colors.tx,
                    contentDescription = if (sleep != null) {
                        "Minuteur de sommeil : $label"
                    } else {
                        "Minuteur de sommeil"
                    },
                )
                if (sleep != null) {
                    Text(label, style = Sillon.type.mono, color = colors.acText, maxLines = 1)
                }
            }
        }
        NzPopupList(expanded = open, onDismiss = { open = false }) {
            Text(
                text = "Minuteur de sommeil",
                style = Sillon.type.labelMono,
                color = colors.dim,
                modifier = Modifier.padding(horizontal = NzSpacing.m, vertical = NzSpacing.xs),
            )
            if (sleep != null) {
                MenuRow(label = "Désactiver", hint = label) {
                    model.setSleep(null)
                    open = false
                }
            }
            // Read when the menu opens, as `SleepButton.svelte` does.
            val openedAt = remember(open) { System.currentTimeMillis() }
            for (minutes in SLEEP_CHOICES) {
                // `sleep.minutes` is the time LEFT, not the choice: no minute row can be
                // told from it, so none is ticked (only « À la fin du titre » is).
                MenuRow(
                    label = minutesName(minutes.toUInt()),
                    end = stopsAt(minutes, openedAt),
                ) {
                    model.setSleep(SleepTimer.Minutes(minutes.toUInt()))
                    open = false
                }
            }
            MenuRow(label = "À la fin du titre", selected = sleep?.atEndOfTrack == true) {
                model.setSleep(SleepTimer.EndOfTrack)
                open = false
            }
        }
    }
}

/** The badge and its five rungs — the ones the player can LOAD (desktop's rule). */
@Composable
internal fun QualityButton(quality: Quality, model: NowPlayingModel) {
    var open by remember { mutableStateOf(false) }
    val colors = Sillon.colors
    Box {
        Box(
            Modifier
                .heightIn(min = NzMinTouchTarget)
                .widthIn(min = NzMinTouchTarget)
                .clickable(role = Role.Button) { open = !open },
            contentAlignment = Alignment.Center,
        ) {
            // The web's header badge (`QualityMenu.svelte`'s trigger): 26 dp,
            // a 1 dp ring of `--ac-text`, the mono word in ink and a chevron —
            // the one control of the header that says how the music streams.
            Row(
                Modifier
                    .height(26.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .border(1.dp, colors.acText, RoundedCornerShape(6.dp))
                    .padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(qualityShort(quality).uppercase(), style = Sillon.type.mono, color = colors.tx, maxLines = 1)
                Icon(NzGlyph.ChevronDown, size = 12.dp, tint = colors.tx)
            }
        }
        NzPopupList(expanded = open, onDismiss = { open = false }) {
            Text(
                text = "Qualité de streaming",
                style = Sillon.type.labelMono,
                color = colors.dim,
                modifier = Modifier.padding(horizontal = NzSpacing.m, vertical = NzSpacing.xs),
            )
            for (rung in PLAYER_QUALITIES) {
                MenuRow(
                    label = qualityLabel(rung),
                    hint = qualityHint(rung),
                    selected = rung == quality,
                ) {
                    model.setQuality(rung)
                    open = false
                }
            }
        }
    }
}

/**
 * The five rungs the player has: `Auto`, FLAC, 320, 128, 64.
 *
 * **Not the SPA's six.** `QualityMenu.svelte` lists OPUS_256 and OPUS_192 too,
 * and the player cannot load them (`nz_audio::Quality` has no 256/192; the desktop
 * made the same call, `desktop.md` *D14a*: "a menu that offered them would save a
 * value the player cannot load"). The server accepts the two, so the day the
 * engine gains them this list grows — in one place.
 */
internal val PLAYER_QUALITIES = listOf(
    Quality.AUTO,
    Quality.FLAC,
    Quality.OPUS320,
    Quality.OPUS128,
    Quality.OPUS64,
)

/** The episode's rate chip; absent for music (the menu only exists for a show). */
@Composable
internal fun SpeedChip(rate: Float, model: NowPlayingModel) {
    var open by remember { mutableStateOf(false) }
    val colors = Sillon.colors
    val choices = remember { NowPlayingCore.service()?.speedChoices().orEmpty() }
    Box {
        // `SpeedButton.svelte`'s `.trigger`: a 34 dp pill on `--s2` with a hairline,
        // the accent's ink when the rate is not 1; the TARGET stays 48 dp.
        val on = rate != 1f
        Box(
            Modifier
                .heightIn(min = NzMinTouchTarget)
                .widthIn(min = NzMinTouchTarget)
                .clickable(role = Role.Button, onClickLabel = "Vitesse de lecture") { open = !open },
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier
                    .height(34.dp)
                    .widthIn(min = 46.dp)
                    .clip(RoundedCornerShape(NzRadius.chip))
                    .background(colors.s2)
                    .border(1.dp, if (on) colors.acText else colors.ln, RoundedCornerShape(NzRadius.chip))
                    .padding(horizontal = 10.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    speedLabel(rate),
                    style = Sillon.type.label.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.ExtraBold),
                    color = if (on) colors.acText else colors.tx,
                )
            }
        }
        NzPopupList(expanded = open, onDismiss = { open = false }) {
            Text(
                text = "Vitesse de lecture",
                style = Sillon.type.labelMono,
                color = colors.dim,
                modifier = Modifier.padding(horizontal = NzSpacing.m, vertical = NzSpacing.xs),
            )
            for (choice in choices) {
                MenuRow(
                    label = if (choice == 1f) "Normale" else speedLabel(choice),
                    selected = choice == rate,
                ) {
                    model.chooseSpeed(choice)
                    open = false
                }
            }
        }
    }
}
