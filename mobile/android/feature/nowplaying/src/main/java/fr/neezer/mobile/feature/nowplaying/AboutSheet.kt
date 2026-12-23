package fr.neezer.mobile.feature.nowplaying

import androidx.compose.animation.animateColorAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import fr.neezer.mobile.bridge.NzNavigator
import fr.neezer.mobile.designsystem.CoverImage
import fr.neezer.mobile.designsystem.Icon
import fr.neezer.mobile.designsystem.NzButton
import fr.neezer.mobile.designsystem.NzButtonKind
import fr.neezer.mobile.designsystem.NzGlyph
import fr.neezer.mobile.designsystem.NzIconButton
import fr.neezer.mobile.designsystem.NzMinTouchTarget
import fr.neezer.mobile.designsystem.NzRadius
import fr.neezer.mobile.designsystem.NzSheet
import fr.neezer.mobile.designsystem.NzDur
import fr.neezer.mobile.designsystem.NzEase
import fr.neezer.mobile.designsystem.NzSpacing
import fr.neezer.mobile.designsystem.NzSwap
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.designsystem.nzPaneEnter
import fr.neezer.mobile.designsystem.rememberPaneEnter
import fr.neezer.mobile.designsystem.nzItems
import uniffi.nz_ffi.AppLink
import uniffi.nz_ffi.NowPlaying

/**
 * « À propos » — what lives under the full-screen player
 * (`NowPlayingMore.svelte`), for music.
 *
 * The sections are [AboutModel]'s: the credits of the title, the titles that
 * sound like it, and the two doors the SPA puts beside them (the listen party and
 * the remote control — those two are MB20's and MB19's components, called here
 * through their stubs).
 *
 * **The panel has ONE height, from its first frame** (the web's `.under`, inset 0,
 * its body scrolling inside). It used to wrap its content: the sheet opened at
 * ~200 dp on the header and the « TITRES SIMILAIRES » title, then grew to its
 * 460 dp cap in one frame when up to 39 rows landed — the jump the person saw.
 * Now the list takes the room ([ABOUT_PANEL_MAX], like [LyricsSheet]) and the
 * answers fade in INSIDE it, one fade per section (P17, never per row: M4).
 *
 * A section that cannot load is simply absent; the similar titles are the one
 * that says so — a reserved status line while they are asked for, the cause and
 * « Réessayer » when they fail.
 */
@Composable
fun AboutSheet(
    about: AboutModel?,
    player: PlayerPort,
    nav: NzNavigator,
    track: NowPlaying?,
    onClose: () -> Unit,
) {
    val colors = Sillon.colors
    val key = track?.key

    if (about != null && key != null) {
        LaunchedEffect(key) { about.load(key, key) }
    }
    val state = about?.state?.collectAsState()?.value ?: AboutModel.State(loading = false)

    NzSheet(visible = true, onDismiss = onClose) {
        Row(
            Modifier.fillMaxWidth().heightIn(min = NzMinTouchTarget),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text("À PROPOS", style = Sillon.type.labelMono, color = colors.dim)
                // The names follow the track (P7): the old ones go, the new ones fade in.
                NzSwap(targetState = key ?: "", label = "about-title") {
                    Text(
                        text = track?.title ?: "",
                        style = Sillon.type.titleSmall,
                        color = colors.tx,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = track?.album ?: track?.artists ?: "",
                        style = Sillon.type.bodySmall,
                        color = colors.dim,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            // What it is, then pass it on (`MobileNowPlaying.svelte`'s `.share`):
            // the share sheet at once, over this one.
            if (track != null) {
                NzIconButton(
                    glyph = NzGlyph.Share,
                    contentDescription = ABOUT_SHARE_LABEL,
                    onClick = {
                        fr.neezer.mobile.feature.trackactions.TrackActions.openShare(
                            row = nowPlayingRow(track),
                            nav = nav,
                            context = fr.neezer.mobile.feature.trackactions.TrackActionsContext(surface = "player"),
                        )
                    },
                )
            }
            NzIconButton(
                glyph = NzGlyph.Close,
                contentDescription = "Fermer",
                onClick = onClose,
            )
        }

        Column(Modifier.fillMaxWidth().heightIn(max = ABOUT_PANEL_MAX).testTag(ABOUT_PANEL_TAG)) {
            AboutBody(
                state = state,
                about = about,
                player = player,
                nav = nav,
                track = track,
                onLeave = onClose,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

/** The « À propos » header's share button (`MobileNowPlaying.svelte`'s aria-label). */
internal const val ABOUT_SHARE_LABEL = "Partager ce titre"

/** The panel's height: the same room as the words' sheet, whatever has arrived. */
internal val ABOUT_PANEL_MAX = 460.dp

/** The panel's list, for the height a test holds between loading and loaded. */
internal const val ABOUT_PANEL_TAG = "about-panel"

/** What the similar section is showing — its pane changes on this, never per row. */
internal enum class SimilarPhase { Loading, Failed, Empty, Rows }

internal fun similarPhase(state: AboutModel.State): SimilarPhase = when {
    state.similar.isNotEmpty() -> SimilarPhase.Rows
    state.similarFailed -> SimilarPhase.Failed
    state.loading -> SimilarPhase.Loading
    else -> SimilarPhase.Empty
}

/** The web's status line while the radio is asked for (`NowPlayingMore.svelte`). */
internal const val SIMILAR_LOADING = "Recherche de titres qui vont bien avec celui-ci…"

/**
 * The sections, in a list that fills [modifier]'s room: the phone's sheet and the
 * wide layout's « À propos » tab draw the same thing.
 *
 * Each section is ONE pane ([rememberPaneEnter]): when its answer lands (the
 * credits, the similar titles, a failure), the whole section fades in with 4 dp
 * of rise in 140 ms — `NowPlayingMore.svelte`'s `in:fadeIn` per `<section>`. A row
 * never animates on its own (M4), and nothing here animates a height (M10).
 */
@Composable
internal fun AboutBody(
    state: AboutModel.State,
    about: AboutModel?,
    player: PlayerPort,
    nav: NzNavigator,
    track: NowPlaying?,
    onLeave: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = Sillon.colors
    val key = track?.key
    val credits = state.credits?.takeIf { state.hasCredits }
    val creditsPane = rememberPaneEnter("${state.key}:${credits != null}")
    val creditsEnter = Modifier.nzPaneEnter(creditsPane)
    val phase = similarPhase(state)
    val similarPane = rememberPaneEnter("${state.key}:$phase")
    val similarEnter = Modifier.nzPaneEnter(similarPane)

    LazyColumn(modifier.fillMaxWidth()) {
        if (credits != null) {
            item(key = "credits") { Box(creditsEnter) { SectionTitle("Crédits") } }
            for ((at, group) in credits.credits.withIndex()) {
                item(key = "role:$at") {
                    Column(creditsEnter.fillMaxWidth().padding(vertical = NzSpacing.xxs)) {
                        Text(group.label, style = Sillon.type.labelMono, color = colors.dim)
                        for (person in group.people) {
                            val opens = person.artistId != null || (person.credited ?: 0u) >= 2u
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 36.dp)
                                    .clickable(role = Role.Button, enabled = opens) {
                                        val artist = person.artistId
                                        if (artist != null) {
                                            onLeave()
                                            nav.go(AppLink.Artist(artist))
                                        } else if ((person.credited ?: 0u) >= 2u) {
                                            onLeave()
                                            nav.go(AppLink.Credits(person.name))
                                        }
                                    }
                                    .padding(vertical = NzSpacing.xxs),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = person.name,
                                    style = Sillon.type.body,
                                    color = if (opens) colors.tx else colors.dim,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f),
                                )
                                if (opens) {
                                    Icon(
                                        glyph = NzGlyph.ChevronRight,
                                        size = 16.dp,
                                        tint = colors.dim,
                                        contentDescription = null,
                                    )
                                }
                            }
                        }
                    }
                }
            }
            val info = credits.info
            val facts = listOfNotNull(
                info.released?.let { "Sortie · $it" },
                info.label?.let { "Label · $it" },
                info.isrc?.let { "ISRC · $it" },
                info.copyright,
            )
            if (facts.isNotEmpty()) {
                item(key = "facts") {
                    Column(creditsEnter.padding(top = NzSpacing.s)) {
                        for (fact in facts) {
                            Text(fact, style = Sillon.type.bodySmall, color = colors.dim)
                        }
                    }
                }
            }
        }

        // The artist is the title's own: known from the first frame, no pane.
        val artist = track?.artistId
        if (artist != null) {
            item(key = "artist") {
                Column {
                    SectionTitle("L'artiste")
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = NzMinTouchTarget)
                            .clickable(role = Role.Button) {
                                onLeave()
                                nav.go(AppLink.Artist(artist))
                            }
                            .padding(vertical = NzSpacing.xs),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
                    ) {
                        Text(
                            text = track.artists,
                            style = Sillon.type.body,
                            color = colors.tx,
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Icon(glyph = NzGlyph.ChevronRight, size = 18.dp, tint = colors.dim, contentDescription = null)
                    }
                }
            }
        }

        // The heading stays put; what is under it is the section's pane.
        item(key = "similar") { SectionTitle("Titres similaires") }
        when (phase) {
            SimilarPhase.Loading -> item(key = "similar-status") {
                Text(
                    text = SIMILAR_LOADING,
                    style = Sillon.type.bodySmall,
                    color = colors.dim,
                    modifier = similarEnter.padding(vertical = NzSpacing.s),
                )
            }
            SimilarPhase.Failed -> item(key = "similar-failed") {
                Row(
                    similarEnter.fillMaxWidth().padding(vertical = NzSpacing.xxs),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
                ) {
                    Text(
                        text = state.similarCause.ifBlank { "Titres similaires indisponibles pour le moment." },
                        style = Sillon.type.bodySmall,
                        color = colors.dim,
                        modifier = Modifier.weight(1f),
                    )
                    NzButton(
                        text = "Réessayer",
                        onClick = { key?.let { about?.retry(it, it) } },
                        glyph = NzGlyph.Refresh,
                        kind = NzButtonKind.Ghost,
                    )
                }
            }
            SimilarPhase.Empty -> item(key = "similar-empty") {
                Text(
                    text = "Aucun titre similaire trouvé.",
                    style = Sillon.type.bodySmall,
                    color = colors.dim,
                    modifier = similarEnter.padding(vertical = NzSpacing.s),
                )
            }
            SimilarPhase.Rows -> {
                nzItems(state.similar, key = { row -> "similar:${row.key}" }) { row ->
                    Row(
                        similarEnter
                            .fillMaxWidth()
                            .heightIn(min = 56.dp)
                            .clip(RoundedCornerShape(NzRadius.field))
                            // `NowPlayingMore.svelte` lists them in a `TrackList`: a
                            // tap plays from there, a long press is the title's menu.
                            .combinedClickable(
                                role = Role.Button,
                                onClick = { key?.let { about?.playFrom(player, row, it) } },
                                onLongClick = {
                                    fr.neezer.mobile.feature.trackactions.TrackActions.open(row, nav)
                                },
                                onLongClickLabel = "Plus d'actions pour ${row.title}",
                            )
                            .padding(horizontal = NzSpacing.xs, vertical = NzSpacing.xxs),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
                    ) {
                        CoverImage(url = row.cover, sizeDp = 40.dp, seed = row.id)
                        Column(Modifier.weight(1f)) {
                            Text(
                                row.title,
                                style = Sillon.type.body,
                                color = colors.tx,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            fr.neezer.mobile.designsystem.NzArtistLine(
                                row = row,
                                style = Sillon.type.bodySmall,
                                color = colors.dim,
                            )
                        }
                    }
                }
                item(key = "similar-actions") {
                    Row(
                        similarEnter.fillMaxWidth().padding(top = NzSpacing.s),
                        horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
                    ) {
                        NzButton(
                            text = "Tout lire",
                            onClick = { key?.let { about?.playAll(player, it) } },
                            kind = NzButtonKind.Secondary,
                        )
                        NzButton(
                            text = "Ajouter à la file",
                            onClick = { about?.queueNext(player) },
                            kind = NzButtonKind.Ghost,
                        )
                    }
                }
            }
        }
    }
}

/** A section's heading, in the player's own small capitals. */
@Composable
private fun SectionTitle(text: String) {
    Text(
        text = text.uppercase(),
        style = Sillon.type.labelMono,
        color = Sillon.colors.dim,
        modifier = Modifier.padding(top = NzSpacing.m, bottom = NzSpacing.xs),
    )
}

/**
 * The wide layout's right-hand column: the queue and « À propos » as two tabs, the
 * way `DesktopNowPlaying.svelte` puts them beside the sleeve.
 *
 * The tab's panel is swapped in place (P11: the old panel goes, the new one fades
 * in, 140 ms), and « À propos » is the SAME body as the phone's sheet — it used to
 * be a single line counting the credits' roles.
 */
@Composable
internal fun SideColumn(
    state: NowPlayingModel.State,
    model: NowPlayingModel,
    nav: NzNavigator,
    about: AboutModel?,
    modifier: Modifier = Modifier,
) {
    var queueTab by remember { mutableStateOf(true) }
    val player = remember { NowPlayingCore.player()?.let(::NzPlayerPort) ?: NoPlayerPort }
    Column(modifier.fillMaxWidth().padding(NzSpacing.l)) {
        Row(horizontalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
            TabChip("File d'attente", selected = queueTab) { queueTab = true }
            TabChip("À propos", selected = !queueTab) { queueTab = false }
        }
        NzSwap(
            targetState = queueTab,
            modifier = Modifier.weight(1f).padding(top = NzSpacing.s),
            label = "side-column-tab",
        ) { tab ->
            if (tab == true) {
                QueueEditor(state = state, model = model, nav = nav, modifier = Modifier.fillMaxSize())
            } else {
                val key = state.current?.key
                if (about != null && key != null) {
                    LaunchedEffect(key) { about.load(key, key) }
                }
                val panel = about?.state?.collectAsState()?.value ?: AboutModel.State()
                AboutBody(
                    state = panel,
                    about = about,
                    player = player,
                    nav = nav,
                    track = state.current,
                    onLeave = { NowPlayingState.hide() },
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }
    }
}

@Composable
private fun TabChip(label: String, selected: Boolean, onClick: () -> Unit) {
    val colors = Sillon.colors
    // The selection's colour walks in `instant` (90 ms), as the web's chips do (I3).
    val ground by animateColorAsState(
        targetValue = if (selected) colors.ac else colors.s1,
        animationSpec = Sillon.motion.tween(NzDur.Instant, NzEase.Standard),
        label = "side-tab-ground",
    )
    val ink by animateColorAsState(
        targetValue = if (selected) colors.onac else colors.dim,
        animationSpec = Sillon.motion.tween(NzDur.Instant, NzEase.Standard),
        label = "side-tab-ink",
    )
    Box(
        Modifier
            .heightIn(min = NzMinTouchTarget)
            .clip(RoundedCornerShape(NzRadius.chip))
            .background(ground)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = NzSpacing.m),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = Sillon.type.label,
            color = ink,
        )
    }
}
