package fr.neezer.mobile.feature.home

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import fr.neezer.mobile.designsystem.Avatar
import fr.neezer.mobile.designsystem.CoverImage
import fr.neezer.mobile.designsystem.EmptyState
import fr.neezer.mobile.designsystem.Icon
import fr.neezer.mobile.designsystem.LoadFailed
import fr.neezer.mobile.designsystem.NzAppear
import fr.neezer.mobile.designsystem.NzButton
import fr.neezer.mobile.designsystem.NzButtonKind
import fr.neezer.mobile.designsystem.NzCard
import fr.neezer.mobile.designsystem.NzChip
import fr.neezer.mobile.designsystem.NzDur
import fr.neezer.mobile.designsystem.NzEase
import fr.neezer.mobile.designsystem.NzGlyph
import fr.neezer.mobile.designsystem.NzIconButton
import fr.neezer.mobile.designsystem.NzMinTouchTarget
import fr.neezer.mobile.designsystem.NzRadius
import fr.neezer.mobile.designsystem.NzSkeletonKind
import fr.neezer.mobile.designsystem.NzSpacing
import fr.neezer.mobile.designsystem.NzSwap
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.designsystem.Skeleton
import fr.neezer.mobile.designsystem.TrackRowView
import fr.neezer.mobile.designsystem.nzCount
import fr.neezer.mobile.designsystem.nzDuration
import fr.neezer.mobile.designsystem.nzGrooveFor
import fr.neezer.mobile.designsystem.nzSideScroll
import fr.neezer.mobile.feature.trackactions.RowAdd
import fr.neezer.mobile.feature.trackactions.RowHeart
import java.util.Locale
import uniffi.nz_ffi.FlowStateData
import uniffi.nz_ffi.HomeData
import uniffi.nz_ffi.RecentAlbumData
import uniffi.nz_ffi.TrackRow

/**
 * Everything the home can do, as one value.
 *
 * The screen is a pure function of [HomeModel.State] and these callbacks, so the
 * screenshot test draws the REAL screen from a fixture with no core, no player
 * and no network.
 */
data class HomeActions(
    /** « Lancer le Flow » (the hero's button and the picker's). */
    val launchFlow: () -> Unit = {},
    /** Opens or closes the hero's discovery panel. */
    val tune: (Boolean) -> Unit = {},
    /** A notch of the hero's row. */
    val notch: (Double?) -> Unit = {},
    /** A stop of the hero's discovery panel. */
    val discovery: (Double) -> Unit = {},
    /** A style chip (« Tout » clears them). */
    val pickStyle: (String) -> Unit = {},
    val clearStyles: () -> Unit = {},
    /** A sleeve of « Nouveautés », by the index of its first title. */
    val playRelease: (Int) -> Unit = {},
    val playAllNew: () -> Unit = {},
    /** A sleeve of « Nouveautés », long-pressed: its album's menu. */
    val releaseMenu: (uniffi.nz_ffi.ReleaseCardData) -> Unit = {},
    /** « Tout afficher » de la carte Nouveautés (`routes/Home.svelte:252` → `#/releases`). */
    val openReleases: () -> Unit = {},
    /** An artist portrait. */
    val openArtist: (String) -> Unit = {},
    /** « Tout afficher » de « Tes artistes » (`#/library/artists`). */
    val openArtists: () -> Unit = {},
    /** A « Pour toi » row: play it, or queue it next (the swipe's gesture). */
    val playReco: (TrackRow) -> Unit = {},
    val queueReco: (TrackRow) -> Unit = {},
    /** The row's ⋯ — MB10's ONE context menu. */
    val more: (TrackRow) -> Unit = {},
    /** « + »: the playlist picker (`TrackRow.svelte`'s `.add`). */
    val addTo: (TrackRow) -> Unit = {},
    val moreSuggestions: () -> Unit = {},
    /** A sleeve of « Écoutés récemment »: its page, or its menu (long press). */
    val openAlbum: (String) -> Unit = {},
    val albumMenu: (RecentAlbumData) -> Unit = {},
    /** A « Mix d'ambiance ». */
    val playMood: (String) -> Unit = {},
    /** The Récap card's door. */
    val openRecap: (Int) -> Unit = {},
    /** « Reprendre » opens the player; the idle card opens Explorer. */
    val openPlayer: () -> Unit = {},
    val openSearch: () -> Unit = {},
    val retry: () -> Unit = {},
    /** The Flow's controls. */
    val flowPanel: (Boolean) -> Unit = {},
    val moreLikeThis: () -> Unit = {},
    val lessLikeThis: () -> Unit = {},
    val nudge: (Int) -> Unit = {},
    val resetFlow: () -> Unit = {},
)

/**
 * Accueil — lot MB5, `routes/Home.svelte` ported to Compose.
 *
 * The order is the SPA's, and so is what each block says: the hero asks ONE
 * question (« Quelle énergie ce matin ? ») with the six notches and « Lancer le
 * Flow », « Reprendre » answers « what was I listening to? », then the styles the
 * Flow rests on, the new titles, the followed artists, « Pour toi », the Récap
 * door and the « Mixes d'ambiance » that close the page. Nothing waits on the
 * network to show something: the cache paints, the answer replaces it.
 *
 * Accessibility: every control is a real target of at least [NzMinTouchTarget],
 * every glyph carries its sentence, the notches are a radio group, and no
 * information is carried by colour alone (`webapp.md` §10).
 */
@Composable
fun HomeScreen(
    state: HomeModel.State,
    actions: HomeActions,
    modifier: Modifier = Modifier,
    place: ResumePlace = ResumePlace(),
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            // The screen's own marker, for the smoke (`mobile/tools/ci-emulator.sh`)
            // and for TalkBack: present in EVERY state — hero, skeletons, a
            // failed load — and independent of the clock. `HomeHero`'s greeting
            // names the weekday and the person, so it can never be a stable
            // needle; this can (`Home.svelte`'s masthead, "Quelle énergie ce
            // matin ?", is fixed copy but reads like a time of day).
            .semantics { contentDescription = HOME_MARKER }
            .padding(
                start = NzSpacing.pageX,
                end = NzSpacing.pageX,
                top = NzSpacing.pageY,
                bottom = NzSpacing.pageBottom,
            ),
        // `.home`'s gap: 28 px between sections on a phone (34 wider).
        verticalArrangement = Arrangement.spacedBy(HOME_SECTION_GAP),
    ) {
        // The SPA's `TopBar.svelte` above `HomeHero`: the search door and the
        // one button that starts the Flow, in EVERY state — the bar belongs to
        // the frame, not to the answer (`routes/Home.svelte` keeps it while the
        // sections below change phase). It opens Explorer; it never types here.
        // The bar is the shell's (`TopBar.svelte`), 32 dp above the hero; the
        // sections below keep `.home`'s 28.
        Box(Modifier.padding(bottom = 32.dp - HOME_SECTION_GAP)) { HomeTopBar(actions) }

        // The hero is drawn in EVERY state, like `Home.svelte` (HomeHero sits
        // above the sections, never inside them): the day's one decision is the
        // page, and a section that failed is a block below it, not a screen that
        // replaces it.
        HomeHero(state, actions)
        if (state.tuneOpen) TunePanel(state, actions)

        // The SPA's `HomeHero` is never replaced: the day's one decision stays
        // put while the sections below it change phase. The skeleton, the
        // content and the failure replace each other in place (M7: A goes at
        // once, B enters with a 140 ms fade + 4 dp, `sizeTransform = null`).
        NzSwap(targetState = homePhaseKey(state), label = "accueil") { phase ->
            // `AnimatedContent` stacks its children; a Column keeps the page's
            // section rhythm exactly as the outer one did.
            Column(verticalArrangement = Arrangement.spacedBy(HOME_SECTION_GAP)) {
                when (phase) {
                    HOME_PHASE_FAILED -> {
                        val screen = state.screen
                        LoadFailed(
                            cause = (screen as? fr.neezer.mobile.bridge.ScreenState.Failed)?.cause.orEmpty(),
                            onRetry = { actions.retry() },
                            title = "L'accueil n'a pas pu se charger",
                        )
                        StylePicker(state, actions)
                        FlowControls(state, actions)
                    }
                    HOME_PHASE_LOADING -> {
                        // First paint with nothing yet: a shelf and a list, never
                        // an empty page (Skeleton.svelte's rule).
                        Skeleton(
                            modifier = Modifier.testTag(HOME_SKELETON_TAG),
                            kind = NzSkeletonKind.Shelf,
                            count = 6,
                        )
                        Skeleton(kind = NzSkeletonKind.List, count = 6)
                    }
                    else -> {
                        val data = state.data
                        if (data != null) {
                            if (state.stale) StaleNote()
                            ResumePanel(data, actions, place)
                            StylePicker(state, actions)
                            val releases = data.releases
                            if (releases != null && releases.tracks.isNotEmpty()) {
                                ReleasesShelf(releases, actions)
                            }
                            if (data.artists.isNotEmpty()) ArtistsRow(data, actions)
                            if (data.reco.isNotEmpty()) ForYou(data, state, actions)
                            if (data.recent.isNotEmpty()) RecentAlbums(data.recent, actions)
                            data.recap?.let { RecapPanel(it, actions) }
                            if (data.moods.isNotEmpty()) MoodsRow(data, state, actions)
                            FlowControls(state, actions)
                            // The note block appears IN FLOW when the answer
                            // says there is nothing to show (M7, enter only).
                            NzAppear(visible = data.isHomeEmpty()) { EmptyHome(state, actions) }
                        }
                    }
                }
            }
        }
    }
}

/**
 * The home has three phases, and only three, because only those change the
 * PAGE: a failure, nothing yet (the skeletons) and the answer. A re-emit of the
 * same phase animates nothing (M6, `NzSwap`'s `contentKey`).
 */
internal fun homePhaseKey(state: HomeModel.State): String = when {
    state.screen is fr.neezer.mobile.bridge.ScreenState.Failed -> HOME_PHASE_FAILED
    state.data == null -> HOME_PHASE_LOADING
    else -> HOME_PHASE_READY
}

internal const val HOME_PHASE_FAILED = "failed"
internal const val HOME_PHASE_LOADING = "vide"
internal const val HOME_PHASE_READY = "pret"

/** `Home.svelte#empty`/`#allFailed`, read from what the answer carries. */
private fun HomeData.isHomeEmpty(): Boolean =
    releases?.tracks.isNullOrEmpty() && artists.isEmpty() && reco.isEmpty() && recent.isEmpty() && moods.isEmpty()

// -- the bar above the page ---------------------------------------------------

/**
 * `webapp/src/components/TopBar.svelte` at the top of the home, with the two
 * controls a phone keeps: the search door and « Lancer le Flow ».
 *
 * The field is a BUTTON, not an input (`TopBar.svelte`'s own comment): the real
 * box lives on Explorer, where the results are, so a tap opens that screen
 * instead of duplicating typing in a page that has nowhere to show it. The
 * circle is the bar's Flow button, the one place it is reachable before the
 * hero scrolls away.
 *
 * Both targets are at least [NzMinTouchTarget], carry their French sentence and
 * a stable tag for the screenshots and the smoke.
 */
@Composable
private fun HomeTopBar(actions: HomeActions) {
    val colors = Sillon.colors
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val shape = RoundedCornerShape(NzRadius.pill)
        Row(
            modifier = Modifier
                .weight(1f)
                .heightIn(min = 48.dp)
                .clip(shape)
                .background(colors.s1)
                .border(1.dp, colors.ln, shape)
                .clickable(role = Role.Button) { actions.openSearch() }
                .padding(horizontal = NzSpacing.m)
                .semantics { contentDescription = "Rechercher" }
                .testTag(HOME_TOPBAR_SEARCH_TAG),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
        ) {
            Icon(glyph = NzGlyph.Search, size = 16.dp, tint = colors.dim)
            // The web's hint (`TopBar.svelte`): one word, which a 360 dp phone
            // never cuts — the long list of kinds is the search screen's own.
            Text(
                text = "Rechercher",
                style = Sillon.type.body,
                color = colors.dim,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Box(
            modifier = Modifier
                .size(48.dp)
                .clip(CircleShape)
                // The web's `btn-primary` (`--btn`): the accent on Encre, the ink
                // on Papier — never a cream disc the eye reads as disabled.
                .background(colors.btn)
                .clickable(role = Role.Button) { actions.launchFlow() }
                .semantics { contentDescription = "Lancer le Flow" }
                .testTag(HOME_TOPBAR_FLOW_TAG),
            contentAlignment = Alignment.Center,
        ) {
            Icon(glyph = NzGlyph.Play, size = 18.dp, tint = colors.onbtn)
        }
    }
}

// -- the hero -----------------------------------------------------------------

@Composable
private fun HomeHero(state: HomeModel.State, actions: HomeActions) {
    val colors = Sillon.colors
    val hero = state.data?.hero
    val name = hero?.name.orEmpty().trim()
    // Read at each composition (a clock read, no allocation worth caching): the tab
    // lives as long as the activity, and a remembered hour stayed « Bonjour » at night.
    val weekday = HomeGreeting.weekdayNow()
    val hour = HomeGreeting.hourNow()
    val greet = HomeGreeting.hello(hour)
    val hello = if (name.isEmpty()) "$greet · $weekday" else "$greet, $name · $weekday"
    BoxWithConstraints(
        Modifier
            .fillMaxWidth()
            .testTag(HOME_HERO_TAG)
            // `HomeHero.svelte .hero`: 24 px corners, not the card's 20.
            .clip(RoundedCornerShape(24.dp))
            .background(colors.ac),
    ) {
        val wide = maxWidth >= 600.dp
        Canvas(Modifier.matchParentSize()) {
            // `.rings`: a 360 px square at `right: -90px; top: -70px`, five
            // grooves of r 170…50, 2 px, at 22 % of the hero's ink.
            val center = Offset(size.width - 90.dp.toPx(), 110.dp.toPx())
            for (radius in listOf(170, 140, 110, 80, 50)) {
                drawCircle(
                    color = colors.onac.copy(alpha = 0.22f),
                    radius = radius.dp.toPx(),
                    center = center,
                    style = Stroke(width = 2.dp.toPx()),
                )
            }
        }
        Column(
            // 32 px on a wide screen, 24 × 20 on a phone; 20 / 16 between lines.
            Modifier.padding(
                horizontal = if (wide) 32.dp else 20.dp,
                vertical = if (wide) 32.dp else 24.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(if (wide) 20.dp else 16.dp),
        ) {
            Text(
                text = hello.uppercase(Locale.FRENCH),
                // `.hello`: mono 12 px, 500, 0.08em.
                style = Sillon.type.mono.copy(
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                    fontWeight = androidx.compose.ui.text.font.FontWeight.W500,
                    letterSpacing = 0.08.em,
                ),
                color = colors.onac,
            )
            Text(
                text = HomeGreeting.question(hour),
                // `h1`: 44 px, 34 on a phone, line-height 1.
                style = Sillon.type.display.copy(
                    fontSize = if (wide) 44.sp else 34.sp,
                    lineHeight = if (wide) 44.sp else 34.sp,
                ),
                color = colors.onac,
            )
            EnergyNotches(hero?.energySteps.orEmpty(), state.notch, actions.notch, wide)
            // The breadth's word whole beside the button, or its glyph alone:
            // at 130 % the chip was « Équi… », at 200 % an empty outline.
            val breadth = state.flow?.let { flowName(it) }
                ?: state.data?.discovery?.name.orEmpty().ifEmpty { "Découverte" }
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val measurer = rememberTextMeasurer()
                val words = measurer.measure(HERO_FLOW, heroFlowStyle(), softWrap = false).size.width +
                    measurer.measure(breadth, Sillon.type.label, softWrap = false).size.width
                val around = 15.dp + NzSpacing.s + NzSpacing.xl * 2 + NzSpacing.s +
                    13.dp + NzSpacing.xs + NzSpacing.m * 2 + 2.dp
                val whole = with(LocalDensity.current) { words.toDp() } + around <= maxWidth
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    HeroFlowButton(state.starting, actions.launchFlow, Modifier.weight(1f, fill = false))
                    TuneChip(breadth, whole, open = state.tuneOpen, onClick = { actions.tune(!state.tuneOpen) })
                }
            }
        }
    }
}

/** The six notches, on the accent: an outline, and the chosen one filled. */
@Composable
private fun EnergyNotches(
    steps: List<uniffi.nz_ffi.EnergyStepData>,
    selected: Double?,
    onPick: (Double?) -> Unit,
    wide: Boolean,
) {
    if (steps.isEmpty()) return
    // Large text: two words a line, whole, before three cut ones.
    val columns = when {
        LocalDensity.current.fontScale > 1.15f -> if (wide) 3 else 2
        wide -> steps.size
        else -> 3
    }
    Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.xs)) {
        steps.chunked(columns).forEach { line ->
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(NzSpacing.xs),
            ) {
                for (step in line) {
                    Notch(
                        label = step.name,
                        hint = step.hint,
                        chosen = selected == step.value,
                        onClick = { onPick(step.value) },
                        modifier = Modifier.weight(1f),
                    )
                }
                // A short last line keeps its cells the same width as the rest.
                repeat(columns - line.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

@Composable
private fun Notch(
    label: String,
    hint: String,
    chosen: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = Sillon.colors
    val shape = RoundedCornerShape(NzRadius.chip)
    Row(
        modifier = modifier
            .heightIn(min = NzMinTouchTarget)
            .clip(shape)
            .then(
                if (chosen) Modifier.background(colors.onac) else Modifier.border(1.5.dp, colors.onac, shape),
            )
            .clickable(role = Role.RadioButton, onClick = onClick)
            .semantics {
                selected = chosen
                role = Role.RadioButton
                contentDescription = "Énergie $label : $hint"
            }
            .padding(horizontal = NzSpacing.s),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.xs, Alignment.CenterHorizontally),
    ) {
        if (chosen) Icon(glyph = NzGlyph.Check, size = 13.dp, tint = colors.ac)
        Text(
            text = label,
            // « Énergique » and its tick fill half the hero at 160 %: past that the
            // word broke on its last letter.
            style = Sillon.type.label.let { it.copy(fontSize = it.fontSize * (NOTCH_SCALE / LocalDensity.current.fontScale).coerceAtMost(1f)) },
            color = if (chosen) colors.ac else colors.onac,
            textAlign = TextAlign.Center,
        )
    }
}

private const val NOTCH_SCALE = 1.6f
private const val HERO_FLOW = "Lancer le Flow"

/** `.flow`: 15 px, 700, in a 48 px pill. */
@Composable
private fun heroFlowStyle() = Sillon.type.label.copy(
    fontSize = 15.sp,
    fontWeight = androidx.compose.ui.text.font.FontWeight.W700,
)

/** « Lancer le Flow », on the accent: an ink pill with the accent as its word. */
@Composable
private fun HeroFlowButton(starting: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val colors = Sillon.colors
    Row(
        modifier
            .clip(RoundedCornerShape(NzRadius.pill))
            .background(colors.onac)
            .clickable(enabled = !starting, role = Role.Button, onClick = onClick)
            .heightIn(min = 48.dp)
            .padding(horizontal = NzSpacing.xl)
            .semantics { contentDescription = if (starting) "Le Flow démarre" else "Lancer le Flow" },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
    ) {
        Icon(
            glyph = if (starting) NzGlyph.Refresh else NzGlyph.Play,
            size = 15.dp,
            tint = colors.ac,
        )
        Text(
            text = if (starting) "Démarrage…" else HERO_FLOW,
            style = heroFlowStyle(),
            color = colors.ac,
        )
    }
}

/** The discovery chip: it names the breadth before being opened. */
@Composable
private fun TuneChip(name: String, whole: Boolean, open: Boolean, onClick: () -> Unit) {
    val colors = Sillon.colors
    Row(
        Modifier
            .sizeIn(minWidth = 48.dp, minHeight = 48.dp)
            .clip(RoundedCornerShape(NzRadius.chip))
            .border(1.dp, colors.onac, RoundedCornerShape(NzRadius.chip))
            .clickable(role = Role.Button, onClick = onClick)
            .semantics {
                contentDescription = "Découverte : $name"
                stateDescription = if (open) "Ouvert" else "Fermé"
            }
            .padding(horizontal = if (whole) NzSpacing.m else 0.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.xs, Alignment.CenterHorizontally),
    ) {
        Icon(glyph = NzGlyph.Sliders, size = if (whole) 13.dp else 18.dp, tint = colors.onac)
        if (whole) {
            Text(
                text = name,
                style = Sillon.type.label,
                color = colors.onac,
                maxLines = 1,
                modifier = Modifier.clearAndSetSemantics {},
            )
        }
    }
}

/** The four discovery stops, under the hero — the slider's own value set. */
@Composable
private fun TunePanel(state: HomeModel.State, actions: HomeActions) {
    val colors = Sillon.colors
    NzCard(Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
            Text("Découverte", style = Sillon.type.titleSmall, color = colors.tx)

            Row(horizontalArrangement = Arrangement.spacedBy(NzSpacing.xs)) {
                // The same rule as the line under the chips (`discovery_step`): the last
                // step at or under the level, so one chip is lit and it is the one the
                // sentence describes.
                val lit = state.litDiscoveryStep
                for ((index, step) in state.discoverySteps.withIndex()) {
                    NzChip(
                        text = step.name,
                        selected = step == lit,
                        onClick = { actions.discovery(HomeModel.tuneLevel(index, step.value)) },
                        modifier = Modifier.weight(1f),
                    )
                }
            }
            // The step the LIVE level sits on (`discovery_step`: the last one at
            // or under it), not the hint the home was read with: the chips move
            // with a tap and with Réglages, and the line under them follows.
            val hint = state.litDiscoveryStep?.hint
                ?: state.data?.discovery?.hint.orEmpty()
            if (hint.isNotEmpty()) {
                Text(hint, style = Sillon.type.bodySmall, color = colors.dim)
            }
        }
    }
}

// -- « Reprendre » ------------------------------------------------------------

/**
 * Where « Reprendre » reads its playhead (`ResumeCard.svelte` reads
 * `$player.currentTime`): [read] is asked while [live] and the title plays, and
 * once at each [turn] of the player (another title, a pause).
 */
data class ResumePlace(
    val live: Boolean = false,
    val turn: Any? = null,
    val read: () -> uniffi.nz_ffi.PositionInfo? = { null },
)

/**
 * The playhead of [resume], in seconds: the card's own until the player answers,
 * then its second. One in-memory read a second, and none while the page is
 * hidden, the card scrolled away, the app in the background or the title paused.
 */
@Composable
private fun resumeSeconds(resume: uniffi.nz_ffi.ResumeCardData?, place: ResumePlace, seen: Boolean): State<Int> {
    val seconds = remember(resume?.key, resume?.positionS) { mutableIntStateOf(resume?.positionS?.toInt() ?: 0) }
    LaunchedEffect(seconds, place.live, place.turn, seen) {
        if (resume == null || !place.live || !seen) return@LaunchedEffect
        while (true) {
            val now = place.read() ?: break
            seconds.intValue = now.positionS.toInt()
            if (!now.playing) break
            fr.neezer.mobile.bridge.pollBeat(1_000)
        }
    }
    return seconds
}

@Composable
private fun ResumePanel(data: HomeData, actions: HomeActions, place: ResumePlace) {
    val colors = Sillon.colors
    var seen by remember { mutableStateOf(true) }
    val seconds = resumeSeconds(data.resume, place, seen)
    NzCard(
        Modifier
            .fillMaxWidth()
            .testTag(HOME_RESUME_TAG)
            .onGloballyPositioned { seen = it.boundsInWindow().height > 0f },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
            Text("REPRENDRE", style = Sillon.type.labelMono, color = colors.dim)
            val resume = data.resume
            if (resume == null) {
                Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
                    Text("Rien en cours de lecture.", style = Sillon.type.titleSmall, color = colors.tx)
                    NzButton(
                        text = "Explorer",
                        onClick = { actions.openSearch() },
                        kind = NzButtonKind.Ghost,
                        glyph = NzGlyph.Search,
                    )
                }
            } else {
                Row(
                    Modifier.fillMaxWidth().clickable(role = Role.Button) { actions.openPlayer() },
                    horizontalArrangement = Arrangement.spacedBy(NzSpacing.m),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CoverImage(url = resume.cover, sizeDp = 76.dp, seed = resume.key)
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(NzSpacing.xxs)) {
                        Text(
                            resume.title,
                            style = Sillon.type.titleSmall,
                            color = colors.tx,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            resume.artists,
                            style = Sillon.type.bodySmall,
                            color = colors.dim,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (resume.durationS > 0u) ResumeClock(seconds, resume.durationS.toInt())
                    }
                    Icon(
                        glyph = NzGlyph.Maximize,
                        size = 16.dp,
                        tint = colors.dim,
                        contentDescription = "Ouvrir le lecteur",
                    )
                }
                if (resume.durationS > 0u) {
                    val total = resume.durationS.toFloat()
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(3.dp)
                            .clip(RoundedCornerShape(NzRadius.chip))
                            .background(colors.ln)
                            // The second is read where it is drawn: no recomposition.
                            .drawBehind {
                                val share = (seconds.value / total).coerceIn(0f, 1f)
                                drawRect(colors.ac, size = size.copy(width = size.width * share))
                            },
                    )
                }
            }
        }
    }
}

/** « 1:12 · 3:40 », on its own so the second moves this line and nothing else. */
@Composable
private fun ResumeClock(seconds: State<Int>, total: Int) {
    Text(
        "${nzDuration(seconds.value.coerceAtMost(total))} · ${nzDuration(total)}",
        style = Sillon.type.mono.copy(fontFeatureSettings = "tnum"),
        color = Sillon.colors.dim,
    )
}

// -- « Par style » ------------------------------------------------------------

@Composable
private fun StylePicker(state: HomeModel.State, actions: HomeActions) {
    val colors = Sillon.colors
    // The SPA's `visibleFamilies` (`StylePicker.svelte`): the answer's families,
    // or the eleven fallback names when the tree holds no measured genre. The
    // block is ALWAYS drawn — an empty `/flow/styles` (the bench, a young
    // library) is what the fallback exists for, never a reason to hide it.
    val names = remember(state.styles) { styleChoices(state.styles) }
    Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
        Text("Par style", style = Sillon.type.title, color = colors.tx)
        Row(
            Modifier.nzSideScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(NzSpacing.xs),
        ) {
            NzChip(
                text = "Tout",
                selected = state.chosen.isEmpty(),
                glyph = if (state.chosen.isEmpty()) NzGlyph.Check else null,
                onClick = { actions.clearStyles() },
            )
            for (name in names) {
                val on = state.chosen.contains(name)
                NzChip(
                    text = name,
                    selected = on,
                    glyph = if (on) NzGlyph.Check else null,
                    onClick = { actions.pickStyle(name) },
                )
            }
        }
        // « Flow autour de » comes and goes with the first style picked and the last
        // one removed: a fade with the row opening (closing) under it, never a
        // jump. While it closes it keeps drawing the last styles it had.
        val motion = Sillon.motion
        val lastChosen = remember { mutableListOf<String>() }
        if (state.chosen.isNotEmpty() && lastChosen != state.chosen) {
            lastChosen.clear()
            lastChosen.addAll(state.chosen)
        }
        val grow = motion.tween<IntSize>(if (motion.moves) NzDur.Base else 0)
        AnimatedVisibility(
            visible = state.chosen.isNotEmpty(),
            enter = fadeIn(motion.fast()) + expandVertically(grow, expandFrom = Alignment.Top),
            exit = fadeOut(motion.tween(NzDur.Fast, NzEase.Exit)) + shrinkVertically(grow, shrinkTowards = Alignment.Top),
        ) {
            Row(
                Modifier.nzSideScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(NzSpacing.xxs),
            ) {
                Text(
                    "Flow autour de",
                    style = Sillon.type.bodySmall,
                    color = colors.dim,
                    modifier = Modifier.padding(end = NzSpacing.xxs),
                )
                for (name in state.chosen.ifEmpty { lastChosen }) {
                    // The pill keeps its 36 dp look; its TARGET is the app's minimum
                    // (a 36 dp hit area missed on a phone held in one hand).
                    Box(
                        modifier = Modifier
                            .sizeIn(minHeight = NzMinTouchTarget, minWidth = NzMinTouchTarget)
                            .clip(RoundedCornerShape(NzRadius.chip))
                            .clickable(role = Role.Button) { actions.pickStyle(name) },
                        contentAlignment = Alignment.Center,
                    ) {
                        Row(
                            Modifier
                                .padding(horizontal = NzSpacing.xxs)
                                .sizeIn(minHeight = 36.dp)
                                .clip(RoundedCornerShape(NzRadius.chip))
                                .background(colors.s2)
                                .padding(horizontal = NzSpacing.s),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(NzSpacing.xxs),
                        ) {
                            Text(name, style = Sillon.type.labelSmall, color = colors.tx)
                            Icon(
                                glyph = NzGlyph.Close,
                                size = 11.dp,
                                tint = colors.dim,
                                contentDescription = "Retirer $name",
                            )
                        }
                    }
                }
            }
        }
    }
}

// -- « Nouveautés » -----------------------------------------------------------

@Composable
private fun ReleasesShelf(releases: uniffi.nz_ffi.ReleasesCardData, actions: HomeActions) {
    val colors = Sillon.colors
    Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
        // `Home.svelte`'s `.section-head`, on ONE line: the title, what is new,
        // then the total where it fits whole; then the actions — the outlined ▶
        // (`.btn-ghost`, label hidden under 640 px) and « Tout afficher » in `--dim`,
        // « Tout » where large text would leave no room for what is new.
        val narrow = LocalConfiguration.current.screenWidthDp / LocalDensity.current.fontScale < SHORT_SEE_ALL_DP
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            FlowRow(
                Modifier.weight(1f),
                horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
                itemVerticalAlignment = Alignment.CenterVertically,
                maxLines = 1,
            ) {
                Text(
                    "Nouveautés",
                    style = Sillon.type.title,
                    color = colors.tx,
                    modifier = Modifier.semantics { heading() },
                )
                if (releases.unseen > 0u) {
                    // `.fresh`: 20 px high, as wide as its number asks.
                    Box(
                        Modifier
                            .height(20.dp)
                            .widthIn(min = 20.dp)
                            .clip(CircleShape)
                            .background(colors.ac)
                            .padding(horizontal = 6.dp)
                            .semantics {
                                contentDescription =
                                    nzCount(releases.unseen, "nouvelle sortie", "nouvelles sorties")
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            releases.unseen.toString(),
                            style = Sillon.type.labelSmall,
                            color = colors.onac,
                        )
                    }
                }
                Text(
                    nzCount(releases.count, "titre"),
                    style = Sillon.type.mono.copy(fontSize = 12.sp),
                    color = colors.dim,
                    maxLines = 1,
                    softWrap = false,
                )
            }
            NzIconButton(
                glyph = NzGlyph.Play,
                contentDescription = "Tout lire",
                onClick = { actions.playAllNew() },
                size = 16.dp,
                outlined = true,
            )
            SeeAll(tag = HOME_RELEASES_ALL_TAG, short = narrow) { actions.openReleases() }
        }
        BoxWithConstraints {
            val columns = when {
                maxWidth < 440.dp -> 2
                maxWidth < 640.dp -> 3
                else -> 4
            }
            val tile = (maxWidth - NzSpacing.m * (columns - 1)) / columns
            Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.m)) {
                releases.releases.chunked(columns).forEach { line ->
                    Row(horizontalArrangement = Arrangement.spacedBy(NzSpacing.m)) {
                        for (card in line) {
                            ReleaseTile(
                                card = card,
                                size = tile,
                                onClick = { actions.playRelease(card.trackIndex.toInt()) },
                                onMenu = { actions.releaseMenu(card) },
                                modifier = Modifier.weight(1f),
                            )
                        }
                        repeat(columns - line.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }
        }
    }
}

@Composable
private fun ReleaseTile(
    card: uniffi.nz_ffi.ReleaseCardData,
    size: Dp,
    onClick: () -> Unit,
    onMenu: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = Sillon.colors
    Column(
        modifier
            .clip(RoundedCornerShape(NzRadius.card))
            .combinedClickable(
                role = Role.Button,
                onClick = onClick,
                onLongClick = onMenu,
                onLongClickLabel = "Plus d'actions pour ${card.title}",
            )
            .semantics { contentDescription = "Lire ${card.title}, ${card.artist}" },
        verticalArrangement = Arrangement.spacedBy(NzSpacing.xs),
    ) {
        CoverImage(
            url = card.cover,
            sizeDp = size,
            seed = card.key,
            modifier = Modifier.width(size),
        )
        Text(
            card.title,
            style = Sillon.type.label,
            color = colors.tx,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            card.artist,
            style = Sillon.type.bodySmall,
            color = colors.dim,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

// -- « Tes artistes » ---------------------------------------------------------

@Composable
private fun ArtistsRow(data: HomeData, actions: HomeActions) {
    val colors = Sillon.colors
    Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
        HomeSectionHead(title = "Tes artistes", onSeeAll = actions.openArtists)
        // `Home.svelte` on a phone: a 3-up grid, not a rail — nine at a glance
        // on the page margin, and no sideways scroller against the tab swipe.
        // The avatar fills its cell (`aspect-ratio: 1`), the name on one line.
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val gap = NzSpacing.s
            val cell = (maxWidth - gap * 2) / 3
            // A long press is the artist's menu (`Home.svelte#artistMenu`:
            // « Lire », « Ouvrir », « Suivre »), through the shell's door.
            val artistMenu = fr.neezer.mobile.designsystem.LocalNzTrackDoors.current?.artistMenu
            Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.xs)) {
                data.artists.take(ARTISTS_SHOWN).chunked(3).forEach { line ->
                    Row(horizontalArrangement = Arrangement.spacedBy(gap)) {
                        for (artist in line) {
                            Column(
                                Modifier
                                    .width(cell)
                                    .clip(RoundedCornerShape(NzRadius.card))
                                    .combinedClickable(
                                        role = Role.Button,
                                        onClick = { actions.openArtist(artist.id) },
                                        onLongClick = artistMenu?.let { menu ->
                                            { menu(uniffi.nz_ffi.MenuPerson(id = artist.id, name = artist.name)) }
                                        },
                                        onLongClickLabel = "Plus d'actions pour ${artist.name}",
                                    )
                                    .padding(start = 2.dp, end = 2.dp, top = NzSpacing.xs, bottom = NzSpacing.s),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(NzSpacing.s),
                            ) {
                                Avatar(name = artist.name, sizeDp = cell - 4.dp, url = artist.picture)
                                Text(
                                    artist.name,
                                    style = Sillon.type.label.copy(fontSize = 13.sp),
                                    color = colors.tx,
                                    textAlign = TextAlign.Center,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/** « Tout afficher » of the « Nouveautés » shelf (the page has two). */
const val HOME_RELEASES_ALL_TAG = "home-releases-all"

/** Under this width at the reader's own text size, « Tout afficher » is « Tout ». */
private const val SHORT_SEE_ALL_DP = 300

/** `Home.svelte .home { gap }` under 640 px. */
private val HOME_SECTION_GAP = 28.dp

/** `Home.svelte`'s `ARTISTS_SHOWN`: four rows of three. */
private const val ARTISTS_SHOWN = 12

/**
 * `app.css .section-head`: the section's title, then « Tout afficher » in
 * `--dim` (`.see-all`, 600) on the right, its target 48 dp tall.
 */
@Composable
private fun HomeSectionHead(title: String, onSeeAll: () -> Unit) {
    val colors = Sillon.colors
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            title,
            style = Sillon.type.title,
            color = colors.tx,
            modifier = Modifier.weight(1f).semantics { heading() },
        )
        SeeAll(onClick = onSeeAll)
    }
}

@Composable
private fun SeeAll(tag: String? = null, short: Boolean = false, onClick: () -> Unit) {
    Box(
        Modifier
            .then(if (tag != null) Modifier.testTag(tag) else Modifier)
            .sizeIn(minHeight = NzMinTouchTarget)
            .clip(RoundedCornerShape(NzRadius.chip))
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = NzSpacing.xs),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            if (short) "Tout" else "Tout afficher",
            style = Sillon.type.label,
            color = Sillon.colors.dim,
            modifier = if (short) Modifier.semantics { contentDescription = "Tout afficher" } else Modifier,
        )
    }
}

// -- « Pour toi » -------------------------------------------------------------

@Composable
private fun ForYou(data: HomeData, state: HomeModel.State, actions: HomeActions) {
    val colors = Sillon.colors
    Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Pour toi", style = Sillon.type.title, color = colors.tx, modifier = Modifier.weight(1f))
            NzButton(
                text = "Autres suggestions",
                onClick = { actions.moreSuggestions() },
                kind = NzButtonKind.Ghost,
                glyph = NzGlyph.Refresh,
                enabled = !state.recoBusy,
            )
        }
        Column(Modifier.fillMaxWidth()) {
            for (row in data.reco.take(RECO_ROWS)) {
                TrackRowView(
                    row = row,
                    onClick = { actions.playReco(row) },
                    onMore = { actions.more(row) },
                    onSwipeQueue = { actions.queueReco(row) },
                ) {
                    // The phone's cell (`TrackRow.svelte`'s `.acts`, `row-reverse`
                    // under 640 px): the heart, then « + »; the menu on a long press.
                    RowHeart(row)
                    RowAdd(row) { actions.addTo(row) }
                }
            }
        }
    }
}

// -- « Écoutés récemment » ----------------------------------------------------

/**
 * `Home.svelte`'s `.shortcuts`: the albums the last titles came from, as flat
 * shortcuts — sleeve, title, artist — on the theme's own surface with its line
 * (`--s1`, `--ln`, 12 px corners). One column up to 380 px of screen, two up
 * to 640 px (with the phone's tighter 40 px sleeve), then as many 240 px columns as fit (the SPA's
 * `minmax(240px, 1fr)`). A tap opens the album, a long press its menu
 * (`albumMenu`); the history is the device's own (`home/recent.rs`), so the row
 * costs no request.
 */
@Composable
private fun RecentAlbums(albums: List<RecentAlbumData>, actions: HomeActions) {
    val colors = Sillon.colors
    val screen = LocalConfiguration.current.screenWidthDp
    Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
        Text("Écoutés récemment", style = Sillon.type.title, color = colors.tx)
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val columns = when {
                screen <= RECENT_ONE_COLUMN -> 1
                screen <= RECENT_PHONE -> 2
                else -> maxOf(1, ((maxWidth + RECENT_GAP) / (RECENT_MIN + RECENT_GAP)).toInt())
            }
            Column(verticalArrangement = Arrangement.spacedBy(RECENT_GAP)) {
                for (line in albums.chunked(columns)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(RECENT_GAP)) {
                        for (album in line) {
                            RecentShortcut(
                                album = album,
                                compact = screen <= RECENT_PHONE,
                                onClick = { actions.openAlbum(album.id) },
                                onMenu = { actions.albumMenu(album) },
                                modifier = Modifier.weight(1f),
                            )
                        }
                        repeat(columns - line.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }
        }
    }
}

@Composable
private fun RecentShortcut(
    album: RecentAlbumData,
    compact: Boolean,
    onClick: () -> Unit,
    onMenu: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = Sillon.colors
    val shape = RoundedCornerShape(NzRadius.cover)
    // `.shortcut` 6/12/6/6 and a 48 px sleeve; the phone's 6/8/6/6 and 40 px.
    val sleeve = if (compact) 40.dp else 48.dp
    Row(
        modifier
            .clip(shape)
            .background(colors.s1, shape)
            .border(1.dp, colors.ln, shape)
            .combinedClickable(
                role = Role.Button,
                onLongClick = onMenu,
                onLongClickLabel = "Actions",
                onClick = onClick,
            )
            .padding(start = 6.dp, top = 6.dp, bottom = 6.dp, end = if (compact) 8.dp else 12.dp)
            .semantics(mergeDescendants = true) {},
        horizontalArrangement = Arrangement.spacedBy(if (compact) 8.dp else 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CoverImage(url = album.cover, sizeDp = sleeve, seed = album.id, modifier = Modifier.size(sleeve))
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                album.title,
                style = Sillon.type.titleSmall.copy(fontSize = 14.sp, lineHeight = 18.sp, letterSpacing = (-0.005).em),
                color = colors.tx,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (album.artist.isNotEmpty()) {
                Text(
                    album.artist,
                    style = Sillon.type.rowSub.copy(fontSize = 12.5.sp),
                    color = colors.dim,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** `Home.svelte`'s breakpoints for `.shortcuts`, in dp of screen. */
private const val RECENT_ONE_COLUMN = 380
private const val RECENT_PHONE = 640
private val RECENT_GAP = 8.dp
private val RECENT_MIN = 240.dp

// -- the Récap door -----------------------------------------------------------

@Composable
private fun RecapPanel(card: uniffi.nz_ffi.RecapCardData, actions: HomeActions) {
    val colors = Sillon.colors
    NzCard(Modifier.fillMaxWidth(), onClick = { actions.openRecap(card.year) }) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(NzSpacing.m),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier
                    .size(62.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(colors.s2)
                    .padding(3.dp),
            ) {
                Column(Modifier.fillMaxSize()) {
                    Row(Modifier.fillMaxWidth().weight(1f), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                        for (n in 0..1) GrooveTile("recap-${card.year}-$n", Modifier.weight(1f).fillMaxHeight())
                    }
                    Spacer(Modifier.height(3.dp))
                    Row(Modifier.fillMaxWidth().weight(1f), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                        for (n in 2..3) GrooveTile("recap-${card.year}-$n", Modifier.weight(1f).fillMaxHeight())
                    }
                }
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(NzSpacing.xxs)) {
                Text("RÉCAP", style = Sillon.type.labelMono, color = colors.dim)
                Text(
                    "Ton année ${card.year}${if (card.partial) ", en cours" else ""}",
                    style = Sillon.type.titleSmall,
                    color = colors.tx,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    "${nzCount(card.listens, "écoute")} · ${nzCount(card.minutes, "minute")}",
                    style = Sillon.type.bodySmall,
                    color = colors.dim,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Icon(
                glyph = NzGlyph.ChevronRight,
                size = 16.dp,
                tint = colors.dim,
                contentDescription = "Voir mon récap ${card.year}",
            )
        }
    }
}

@Composable
private fun GrooveTile(seed: String, modifier: Modifier = Modifier) {
    // `sillon.js#grooveBackground`: the pair as a gradient, so four small tiles
    // read as a sleeve mosaic instead of four flat squares.
    val (a, b) = nzGrooveFor(seed)
    Box(
        modifier
            .clip(RoundedCornerShape(4.dp))
            .background(
                androidx.compose.ui.graphics.Brush.linearGradient(listOf(a, b)),
            ),
    )
}

// -- « Mixes d'ambiance » -----------------------------------------------------

@Composable
private fun MoodsRow(data: HomeData, state: HomeModel.State, actions: HomeActions) {
    val colors = Sillon.colors
    Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
            Text("Mixes d'ambiance", style = Sillon.type.title, color = colors.tx)
            Text(
                if (data.moods.size > 1) "${data.moods.size} ambiances" else "${data.moods.size} ambiance",
                style = Sillon.type.mono,
                color = colors.dim,
            )
        }
        BoxWithConstraints {
            val columns = if (maxWidth < 440.dp) 2 else 3
            val tile = (maxWidth - NzSpacing.m * (columns - 1)) / columns
            Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.m)) {
                data.moods.chunked(columns).forEach { line ->
                    Row(horizontalArrangement = Arrangement.spacedBy(NzSpacing.m)) {
                        for (mood in line) {
                            MoodTile(
                                mood = mood,
                                size = tile,
                                busy = state.moodBusy == mood.id,
                                onClick = { actions.playMood(mood.id) },
                                modifier = Modifier.weight(1f),
                            )
                        }
                        repeat(columns - line.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }
        }
    }
}

@Composable
private fun MoodTile(
    mood: uniffi.nz_ffi.MoodCardData,
    size: Dp,
    busy: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = Sillon.colors
    val label = if (busy) {
        "Préparation du mix ${mood.name}"
    } else {
        "Lancer le mix ${mood.name} : ${mood.subtitle}, ${nzCount(mood.tracks, "titre")}"
    }
    Column(
        modifier
            .clip(RoundedCornerShape(NzRadius.card))
            .clickable(role = Role.Button, onClick = { if (!busy) onClick() })
            .semantics {
                contentDescription = label
                if (busy) stateDescription = "En préparation"
            },
        verticalArrangement = Arrangement.spacedBy(NzSpacing.xs),
    ) {
        CoverImage(
            url = mood.cover,
            sizeDp = size,
            seed = mood.id,
            modifier = Modifier.width(size),
        )
        Text(
            mood.name,
            style = Sillon.type.label,
            color = colors.tx,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            mood.subtitle,
            style = Sillon.type.bodySmall,
            color = colors.dim,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                nzCount(mood.tracks, "titre"),
                style = Sillon.type.mono,
                color = colors.dim,
                modifier = Modifier.weight(1f),
            )
            Box(
                Modifier
                    .size(28.dp)
                    .clip(CircleShape)
                    .background(if (busy) colors.s2 else colors.btn),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    glyph = if (busy) NzGlyph.Refresh else NzGlyph.Play,
                    size = 15.dp,
                    tint = if (busy) colors.dim else colors.onbtn,
                    contentDescription = null,
                )
            }
        }
    }
}

// -- the Flow's controls ------------------------------------------------------

@Composable
internal fun FlowControls(state: HomeModel.State, actions: HomeActions) {
    val flow = state.flow ?: return
    val colors = Sillon.colors
    Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
        if (flow.live) {
            // The row answers to its OWN width (`FlowControls.svelte`'s container
            // query): a phone puts the two feedback buttons and the energy on a
            // second line rather than letting the steppers fall off the edge.
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val narrow = maxWidth < 400.dp
                if (narrow) {
                    Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.xs)) {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(NzSpacing.xs),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            FlowAimDoor(flow, actions, Modifier.weight(1f))
                            NzIconButton(
                                glyph = NzGlyph.Minus,
                                contentDescription = "Moins comme ça",
                                onClick = actions.lessLikeThis,
                            )
                            NzIconButton(
                                glyph = NzGlyph.Plus,
                                contentDescription = "Plus comme ça",
                                onClick = actions.moreLikeThis,
                            )
                        }
                        EnergyStepper(flow, actions, Modifier.fillMaxWidth())
                    }
                } else {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(NzSpacing.xs),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        FlowAimDoor(flow, actions, Modifier.weight(1f))
                        NzChip(text = "Moins", glyph = NzGlyph.Minus, onClick = actions.lessLikeThis)
                        NzChip(text = "Plus", glyph = NzGlyph.Plus, onClick = actions.moreLikeThis)
                        EnergyStepper(flow, actions)
                    }
                }
            }
        }
        if (flow.waiting) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(NzRadius.cover))
                    .background(colors.s2)
                    .padding(NzSpacing.m),
                horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
            ) {
                Icon(glyph = NzGlyph.Sparkles, size = 16.dp, tint = colors.acText)
                Text(
                    "Choix du titre suivant…",
                    style = Sillon.type.bodySmall,
                    color = colors.dim,
                )
            }
        }
    }
    // The picker: the same body in a sheet (the SPA's FlowPicker in a dialog),
    // in a window of its own — composed here it was drawn inside the page.
    fr.neezer.mobile.designsystem.NzSheetWindow(visible = state.flowPanel, onDismiss = { actions.flowPanel(false) }) {
        FlowPickerBody(state, actions)
    }
}

/** The door onto the picker: it says what the Flow aims at before being opened. */
@Composable
private fun FlowAimDoor(flow: FlowStateData, actions: HomeActions, modifier: Modifier = Modifier) {
    val colors = Sillon.colors
    Row(
        modifier
            .clip(RoundedCornerShape(NzRadius.pill))
            .background(colors.s2)
            .clickable(role = Role.Button) { actions.flowPanel(true) }
            .padding(horizontal = NzSpacing.m, vertical = NzSpacing.s)
            .semantics { contentDescription = "Genres et diversité du Flow — ${flow.aim}" },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.xs),
    ) {
        Icon(glyph = NzGlyph.Sliders, size = 15.dp, tint = colors.tx)
        Column(Modifier.weight(1f, fill = false)) {
            Text("Genres & diversité", style = Sillon.type.label, color = colors.tx, maxLines = 1)
            Text(
                flow.aimShort,
                style = Sillon.type.bodySmall,
                color = colors.dim,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (flow.styles.isNotEmpty()) {
            Box(
                Modifier.size(18.dp).clip(CircleShape).background(colors.ac),
                contentAlignment = Alignment.Center,
            ) {
                Text(flow.styles.size.toString(), style = Sillon.type.labelSmall, color = colors.onac)
            }
        }
    }
}

/** One notch down or up, and the notch's name between them. */
@Composable
private fun EnergyStepper(flow: FlowStateData, actions: HomeActions, modifier: Modifier = Modifier) {
    val colors = Sillon.colors
    Row(
        modifier,
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.xs, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        NzIconButton(
            glyph = NzGlyph.ChevronDown,
            contentDescription = "Plus calme",
            onClick = { actions.nudge(-1) },
            enabled = (flow.energy ?: 0.5) > 0.1,
        )
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text("ÉNERGIE", style = Sillon.type.labelSmall, color = colors.dim)
            Text(flow.energyName, style = Sillon.type.label, color = colors.tx, maxLines = 1)
        }
        NzIconButton(
            glyph = NzGlyph.ChevronUp,
            contentDescription = "Plus énergique",
            onClick = { actions.nudge(1) },
            enabled = (flow.energy ?: 0.5) < 0.9,
        )
    }
}

@Composable
private fun FlowPickerBody(state: HomeModel.State, actions: HomeActions) {
    val colors = Sillon.colors
    // Same rule as the home's chips (`FlowPicker.svelte` builds its own list from
    // the same `styleFamilies`, with the same fallback).
    val names = remember(state.styles) { styleChoices(state.styles) }
    Column(
        Modifier.fillMaxWidth().padding(NzSpacing.l),
        verticalArrangement = Arrangement.spacedBy(NzSpacing.m),
    ) {
        Text("Orienter le Flow", style = Sillon.type.title, color = colors.tx)
        // Two sections, each a head (`FlowPicker.svelte`'s `.head`: the name,
        // then what it is set to) over its choices.
        FlowPickerHead(
            title = "Genres",
            value = if (state.chosen.isEmpty()) "Tous les styles" else "${state.chosen.size} sur ${HomeModel.STYLES_MAX}",
        )
        Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.xs)) {
            names.chunked(2).forEach { line ->
                Row(horizontalArrangement = Arrangement.spacedBy(NzSpacing.xs)) {
                    for (name in line) {
                        val on = state.chosen.contains(name)
                        NzChip(
                            text = name,
                            selected = on,
                            glyph = if (on) NzGlyph.Check else null,
                            onClick = { actions.pickStyle(name) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                    if (line.size == 1) Spacer(Modifier.weight(1f))
                }
            }
        }
        val steps = state.flowSteps
        val lit = state.diversityIndex
        FlowPickerHead(title = "Diversité", value = steps.getOrNull(lit)?.name.orEmpty())
        Column(
            Modifier.testTag(FLOW_DIVERSITY_TAG).semantics { contentDescription = "Diversité du Flow" },
            verticalArrangement = Arrangement.spacedBy(NzSpacing.xs),
        ) {
            steps.withIndex().chunked(3).forEach { line ->
                Row(horizontalArrangement = Arrangement.spacedBy(NzSpacing.xs)) {
                    for ((index, step) in line) {
                        NzChip(
                            text = step.name,
                            selected = index == lit,
                            glyph = if (index == lit) NzGlyph.Check else null,
                            onClick = { actions.discovery(step.value) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                    repeat(3 - line.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            NzButton(
                text = "Réinitialiser",
                onClick = { actions.resetFlow() },
                kind = NzButtonKind.Ghost,
                enabled = state.chosen.isNotEmpty() || kotlin.math.abs(state.level - HomeModel.DEFAULT_LEVEL) > 0.01,
            )
            Spacer(Modifier.weight(1f))
            NzButton(
                text = if (state.launching) "Démarrage…" else "Lancer le Flow",
                onClick = { actions.launchFlow() },
                glyph = if (state.launching) NzGlyph.Refresh else NzGlyph.Play,
                enabled = !state.launching,
            )
        }
    }
}

/** The tag of the picker's « Diversité » stops (a test finds them in the player's panel). */
const val FLOW_DIVERSITY_TAG = "flow-diversity"

/** A section head of the picker: its name, and what it is set to. */
@Composable
private fun FlowPickerHead(title: String, value: String) {
    val colors = Sillon.colors
    Row(
        Modifier.fillMaxWidth().semantics(mergeDescendants = true) { heading() },
        verticalAlignment = Alignment.Bottom,
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
    ) {
        Text(title, style = Sillon.type.titleSmall, color = colors.tx)
        Spacer(Modifier.weight(1f))
        Text(value, style = Sillon.type.labelMono, color = colors.dim, maxLines = 1)
    }
}

// -- the two ends of the page -------------------------------------------------

/** « Hors ligne · version mémorisée » (the screen standard's second row). */
@Composable
private fun StaleNote() {
    val colors = Sillon.colors
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(NzRadius.cover))
            .background(colors.s2)
            .padding(horizontal = NzSpacing.m, vertical = NzSpacing.s)
            .semantics { liveRegion = LiveRegionMode.Polite },
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(glyph = NzGlyph.CloudOff, size = 15.dp, tint = colors.dim)
        Text(
            "Hors ligne · version mémorisée",
            style = Sillon.type.bodySmall,
            color = colors.dim,
        )
    }
}

@Composable
private fun EmptyHome(state: HomeModel.State, actions: HomeActions) {
    val failures = state.data?.failures ?: 0u
    if (failures >= 3u) {
        EmptyState(
            title = "L'accueil n'a pas pu se charger",
            actionLabel = "Réessayer",
            onAction = { actions.retry() },
            glyph = NzGlyph.Server,
        )
    } else {
        EmptyState(
            title = "Ta bibliothèque est vide pour l'instant",
            actionLabel = "Explorer",
            onAction = { actions.openSearch() },
            glyph = NzGlyph.Compass,
        )
    }
}

// -- small helpers ------------------------------------------------------------

/**
 * What the home is called, for the headless smoke and for a screen reader: one
 * fixed string, never a greeting. It is a CONTRACT with
 * `mobile/tools/ci-emulator.sh`, which taps the Accueil tab and then waits for
 * this node, and with every later lot that changes what the home draws: keep it
 * on the root.
 */
const val HOME_MARKER = "Accueil Neezer"

/**
 * The hero's box and the first section under it, for S2's page-geometry test:
 * the page's top margin is measured on the hero, the 32 dp section rhythm
 * between the two. A test tag is invisible to TalkBack.
 */
internal const val HOME_HERO_TAG = "home-hero"
internal const val HOME_RESUME_TAG = "home-resume"

/** The bar above the page: its search door and its Flow button (JH2). */
internal const val HOME_TOPBAR_SEARCH_TAG = "home-topbar-search"
internal const val HOME_TOPBAR_FLOW_TAG = "home-topbar-flow"

/** The first skeleton, for the phase test: it exists only in the "vide" phase. */
internal const val HOME_SKELETON_TAG = "home-skeleton"

/** `Home.svelte#RECO_ROWS`: six rows, whatever the answer holds. */
private const val RECO_ROWS = 6


/** The breadth's name from the Flow's own short aim ("2 genres · Voisin"). */
private fun flowName(flow: FlowStateData): String = flow.aimShort.substringAfter("· ", flow.aimShort)
