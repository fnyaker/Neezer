package fr.neezer.mobile.designsystem

import android.os.Build
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.MutableTransitionState
import androidx.compose.animation.core.rememberTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.offset

/**
 * A blurred copy of what sits BEHIND a pane, where the platform can afford it.
 *
 * Compose has no `backdrop-filter`: it cannot sample the pixels under an
 * element. What it can do, from API 31 on, is blur a composable the caller gives
 * it — the sleeve, exactly what the SPA frosts — with `RenderEffect`. Below API
 * 31 nothing blurs and the pane wears its opaque fill instead (the app.css
 * ladder's own fallback), which is why [NzSheet] takes the picture as an
 * argument instead of pretending.
 */
@Composable
fun NzBlurredBackdrop(
    modifier: Modifier = Modifier,
    radius: Dp = Sillon.colors.glassBlur3,
    backdrop: @Composable () -> Unit,
) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        Box(modifier = modifier.blur(radius)) { backdrop() }
    } else {
        Box(modifier = modifier) { backdrop() }
    }
}

/**
 * A phone bottom sheet: the app's tier-3 surface.
 *
 * The scrim is the 60 % veil of `app.css` (no blur of its own — a blurred scrim
 * under a blurred pane was the SPA's ten copies of the same work), and the pane
 * wears [NzColors.glassBgStrong]: 93 % is the step that keeps an 11 px `--dim`
 * label above 4.8:1 even over a white-ish sleeve.
 *
 * Motion is `sheet` in / `sheetOut` out (280/200 ms), a translation with NO
 * opacity (M8: fading an ancestor of the glass kills its blur). Under eco and
 * reduced motion the pane appears at once: removing the slide would leave
 * nothing to play. The entrance plays from the FIRST composition too (a sheet
 * composed with `visible = true` slides in), and a sheet hosted by
 * [NzSheetHost] plays its exit before it leaves the tree.
 *
 * @param backdrop the picture the pane frosts (a sleeve): drawn blurred under
 *   the fill on API ≥ 31 and left out below it. Without one, the pane sits on
 *   the page ground: nothing of the page shows through it.
 * @param scrolls the pane scrolls what its 640 dp cannot hold. For a menu of rows
 *   (« Supprimer la playlist », its last one, was cut off on a phone); a content
 *   with a list of its own keeps `false`, one scroll inside another cannot measure.
 */
@Composable
fun NzSheet(
    visible: Boolean,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    backdrop: (@Composable () -> Unit)? = null,
    shape: Shape = RoundedCornerShape(topStart = NzRadius.card, topEnd = NzRadius.card),
    scrolls: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = Sillon.colors
    val motion = Sillon.motion
    val enter: EnterTransition = if (motion.moves) {
        slideInVertically(motion.tween(NzDur.Sheet, NzEase.Enter)) { height -> height }
    } else {
        EnterTransition.None
    }
    val exit: ExitTransition = if (motion.moves) {
        slideOutVertically(motion.tween(NzDur.SheetOut, NzEase.Exit)) { height -> height }
    } else {
        ExitTransition.None
    }
    // The entrance plays on the frame the sheet joins the tree: a
    // `MutableTransitionState` that starts at `false` (an `AnimatedVisibility(true)`
    // shows its content at once on first composition — every pane composed with
    // `visible = true` used to pop up in one frame). Under an [NzSheetHost] the
    // host owns the state, so the exit plays before the pane leaves the tree.
    val presence = LocalNzSheetPresence.current
    val own = remember { MutableTransitionState(false) }
    if (presence == null) own.targetState = visible
    val transition = rememberTransition(presence?.state ?: own, label = "nz-sheet")
    // Shown is the target: a sheet already leaving lets the back through.
    val pull = rememberSheetBack(shown = presence?.state?.targetState ?: visible, onDismiss = onDismiss)
    Box(modifier = modifier.fillMaxSize()) {
        transition.AnimatedVisibility(
            visible = { it },
            enter = fadeIn(motion.tween(NzDur.Fast)),
            exit = fadeOut(motion.tween(NzDur.Fast)),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(colors.scrim)
                    // The veil takes the tap; it carries no semantics of its own.
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = onDismiss,
                    )
                    .clearAndSetSemantics {},
            )
        }
        transition.AnimatedVisibility(
            visible = { it },
            enter = enter,
            exit = exit,
            modifier = Modifier.align(Alignment.BottomCenter),
        ) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 120.dp, max = 640.dp)
                    .layout { measurable, constraints ->
                        val pane = measurable.measure(constraints)
                        layout(pane.width, pane.height) { pane.place(0, pull.offset(pane.height)) }
                    }
                    .clip(shape),
            ) {
                // What the glass frosts. The web's sheet is tier 3: 78 % over a
                // 22 px `backdrop-filter` of the page — which leaves the shell's
                // blurred sleeve under the veil and no readable text. Compose
                // cannot sample behind a node, so the shell hands its ground
                // over (`LocalNzSheetGround`) and it is painted here, aligned
                // to the window, under the veil: the web's look, no ghost rows.
                // The player's panes sit on the sleeve itself (`.on-photo`):
                // the thick 93 % step, no veil. With no ground (a test, a
                // preview, eco) the page's flat ground under 93 %, as before:
                // 93 % alone let the rows under the veil show through as ghost
                // text (« Choisir ce qui est importé » over « Mes comptes »).
                val ground = if (backdrop != null) {
                    NzBlurredBackdrop(modifier = Modifier.matchParentSize()) { backdrop() }
                    null
                } else {
                    NzSheetGround(veil = colors.scrim).also { painted ->
                        if (painted == null) Box(Modifier.matchParentSize().background(colors.bg))
                    }
                }
                val tier = if (ground != null && !ground.onPhoto) NzGlassTier.Float else NzGlassTier.Sheet
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        // Tier 3's light: the beam along its top edge, the rim,
                        // the hairline (its shadow would fall off the screen).
                        .nzGlass(shape, tier, shadow = false)
                        .navigationBarsPadding()
                        .padding(NzSpacing.l),
                    verticalArrangement = Arrangement.spacedBy(NzSpacing.m),
                ) {
                    // A sheet opened from INSIDE this one drives itself.
                    CompositionLocalProvider(LocalNzSheetPresence provides null) {
                        if (scrolls) {
                            Column(
                                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                                verticalArrangement = Arrangement.spacedBy(NzSpacing.m),
                                content = content,
                            )
                        } else {
                            content()
                        }
                    }
                }
            }
        }
    }
}

/**
 * An [NzSheet] in a window of its own, over the whole screen.
 *
 * [NzSheet] draws where it is composed: from a screen's root `Box` that is over
 * the page, but from INSIDE a scrolled column or a list row it was drawn in
 * that column — the veil over one block, the page growing under it (the Flow's
 * picker on the home, « Qui peut… » in Réglages, Explorer's sheets in
 * Recherche). A sheet opened from such a place goes through this.
 *
 * The window stays open while the sheet's exit plays (`visible = false` slides
 * it down in `sheetOut`) and closes once that exit has ENDED — an event
 * ([NzSheetPresence.gone]), never a timer. Closing the window on the frame
 * `visible` turned false cut the sheet in one frame (reported 2026-12-04: « rien
 * ne doit pop »). At eco the exit is `None`: the window closes on the next frame.
 */
@Composable
fun NzSheetWindow(
    visible: Boolean,
    onDismiss: () -> Unit,
    scrolls: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    val presence = remember { NzSheetPresence() }
    presence.state.targetState = visible
    if (presence.gone) return
    androidx.compose.ui.window.Dialog(
        // The window outlives the sheet by its exit: a back then is not a second close.
        onDismissRequest = { if (visible) onDismiss() },
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(Modifier.fillMaxSize()) {
            CompositionLocalProvider(LocalNzSheetPresence provides presence) {
                NzSheet(visible = visible, onDismiss = onDismiss, scrolls = scrolls, content = content)
            }
        }
    }
}

/**
 * The sticky top bar: the ONE surface a row scrolls under, so it takes the thick
 * glass step (93 %, no blur — a static surface never blurs its own backdrop) and
 * a hairline of `--glass-border` under it.
 */
@Composable
fun NzTopBar(
    title: String,
    modifier: Modifier = Modifier,
    onBack: (() -> Unit)? = null,
    actions: @Composable RowScope.() -> Unit = {},
) {
    val colors = Sillon.colors
    Column(modifier = modifier.fillMaxWidth().background(colors.glassBgStrong)) {
        Row(
            modifier = Modifier
                .statusBarsPadding()
                .height(56.dp)
                .fillMaxWidth()
                .padding(horizontal = NzSpacing.s),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(NzSpacing.xs),
        ) {
            if (onBack != null) {
                NzIconButton(glyph = NzGlyph.ChevronLeft, contentDescription = "Retour", onClick = onBack)
            }
            Text(
                text = title,
                style = Sillon.type.titleSmall,
                color = colors.tx,
                modifier = Modifier.padding(start = if (onBack == null) NzSpacing.m else 0.dp),
            )
            androidx.compose.foundation.layout.Spacer(Modifier.weight(1f))
            actions()
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(colors.glassBorder))
    }
}

/**
 * A card: the tier-1 glass surface (`--glass-bg`, 64 %, NO blur — it is static),
 * a 20 dp corner and a hairline. This is the block Réglages, Podcasts and every
 * grid are built from.
 */
@Composable
fun NzCard(
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
    /** The card's own menu, on a long press; only with an [onClick]. */
    onLongClick: (() -> Unit)? = null,
    onLongClickLabel: String? = null,
    content: @Composable () -> Unit,
) {
    val colors = Sillon.colors
    val shape = RoundedCornerShape(NzRadius.card)
    Box(
        modifier = modifier
            // The finish first: the clip below would cut its shadow off.
            .nzGlass(shape, NzGlassTier.Card)
            .clip(shape)
            .then(
                if (onClick != null) {
                    Modifier.combinedClickable(
                        role = androidx.compose.ui.semantics.Role.Button,
                        onClick = onClick,
                        onLongClick = onLongClick,
                        onLongClickLabel = onLongClickLabel,
                    )
                } else {
                    Modifier
                },
            )
            .padding(NzSpacing.m),
    ) {
        content()
    }
}

/**
 * The ground a PAGE paints under itself. Inside the app's shell it is
 * transparent: the shell paints the playing sleeve, blurred, behind every
 * screen (`GlobalBackdrop.svelte`, the app's `ShellBackdrop`), and a page that
 * covered it with the flat theme colour turned its glass cards into grey slabs.
 * Anywhere else — a golden test, a screen hosted on its own — it is the theme's
 * flat ground, as before, so the composite a contrast check measures is the same.
 */
val LocalNzPageGround = androidx.compose.runtime.staticCompositionLocalOf<androidx.compose.ui.graphics.Color?> { null }

/** [LocalNzPageGround], or the theme's flat ground outside the shell. */
@Composable
fun nzPageGround(): androidx.compose.ui.graphics.Color = LocalNzPageGround.current ?: Sillon.colors.bg

/**
 * Widens a row by [x] on each side of its slot without moving its neighbours: the
 * content keeps the section's own margin while the press and its ground reach
 * past it (`TrackList.svelte`'s `.flush`, `margin-inline: -8px`).
 */
fun Modifier.nzBleed(x: Dp): Modifier = layout { measurable, constraints ->
    val extra = x.roundToPx()
    val placeable = measurable.measure(constraints.offset(horizontal = extra * 2))
    layout((placeable.width - extra * 2).coerceAtLeast(0), placeable.height) { placeable.place(-extra, 0) }
}
