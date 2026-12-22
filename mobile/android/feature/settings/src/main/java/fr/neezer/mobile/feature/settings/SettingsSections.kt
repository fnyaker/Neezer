package fr.neezer.mobile.feature.settings

import android.content.Intent
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import fr.neezer.mobile.designsystem.Avatar
import fr.neezer.mobile.designsystem.NzCard
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import fr.neezer.mobile.designsystem.CoverImage
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import fr.neezer.mobile.bridge.DevicePrompts
import fr.neezer.mobile.designsystem.EmptyState
import fr.neezer.mobile.designsystem.Icon
import fr.neezer.mobile.designsystem.LoadFailed
import fr.neezer.mobile.designsystem.NzButton
import fr.neezer.mobile.designsystem.NzRowSource
import fr.neezer.mobile.designsystem.asRowSource
import fr.neezer.mobile.designsystem.NzButtonKind
import fr.neezer.mobile.designsystem.NzChip
import fr.neezer.mobile.designsystem.NzGlyph
import fr.neezer.mobile.designsystem.NzMinTouchTarget
import fr.neezer.mobile.designsystem.NzRadius
import fr.neezer.mobile.designsystem.NzSegmented
import fr.neezer.mobile.designsystem.NzSpacing
import fr.neezer.mobile.designsystem.NzSwap
import fr.neezer.mobile.designsystem.NzSwitch
import fr.neezer.mobile.designsystem.NzThemeKind
import fr.neezer.mobile.designsystem.NzToasts
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.designsystem.nzAccent
import fr.neezer.mobile.feature.audiofx.AudioFxSections
import kotlinx.coroutines.launch

/**
 * The sections only this device's settings feed: Lecture & son (MB12's own
 * composable, hosted here), Apparence, Animations, Téléchargements, Découverte
 * and Assistance.
 *
 * The copy and the controls are `routes/Settings.svelte`'s, ported: the same
 * names, the same order, the same sentences, and a switch where the SPA has one.
 * Nothing here asks the server: every tap writes at once through
 * [SettingsModel]'s optimistic local write, and the shell repaints.
 */

/** « Lecture & son »: MB12 draws the effects; the quality is Réglages' own. */
@Composable
internal fun PlaybackSection(model: SettingsModel, state: SettingsModel.State) {
    val settings = state.settings ?: return
    SettingsCard(
        title = "Qualité demandée au serveur",
    ) {
        ChoicePills(
            choices = QUALITY_CHOICES.map { it.second },
            selected = QUALITY_CHOICES.indexOfFirst { it.first == settings.quality }.coerceAtLeast(0),
            onSelect = { index -> model.setPlaybackQuality(QUALITY_CHOICES[index].first) },
        )
    }
    // MB12's own module, its own ten faders and its meter: hosted, never copied.
    AudioFxSections()

}

/**
 * « Mode voiture », under « Apparence » as `Settings.svelte` places it (it sat
 * at the end of « Lecture & son », eight swipes under the equaliser).
 */
@Composable
internal fun CarModeCard() {
    // Le mode voiture n'avait AUCUNE porte depuis Réglages sur le téléphone : il
    // fallait la tuile des réglages rapides ou le panneau lui-même (audit §9).
    // `CarModeService.openSettings` est la seule porte — elle masque le panneau
    // avant d'ouvrir l'écran — et c'est le moment de demander les notifications,
    // puisque c'est là que le mode se règle (M13).
    val ctx = LocalContext.current
    val notifLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission(),
    ) { granted ->
        DevicePrompts.noteNotificationsAnswered(ctx)
        if (!granted) NzToasts.show(DevicePrompts.NOTIFICATIONS_LOST)
    }
    SettingsCard(
        title = "Mode voiture",
    ) {
        NzButton(
            // The card already says « Mode voiture »: the full web label was cut at 130 % (360 dp).
            text = "Ouvrir les réglages",
            onClick = {
                if (DevicePrompts.shouldAskNotifications(ctx)) {
                    notifLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                }
                fr.neezer.mobile.car.CarModeService.openSettings(ctx)
            },
            glyph = NzGlyph.Monitor,
            kind = NzButtonKind.Secondary,
        )
    }
}

/**
 * « Apparence » : the three themes and the person's colour, in ONE card as
 * `AppearanceSettings.svelte` draws them: the theme cards (stacked on a phone,
 * the card being under 463 dp), a rule, then « Couleur personnalisée ». No help
 * line under either: what a theme does is shown by its own preview (rule 5).
 */
@Composable
internal fun AppearanceSection(model: SettingsModel, state: SettingsModel.State) {
    val settings = state.settings ?: return
    NzCard(Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            THEME_CHOICES.forEach { (id, label) ->
                ThemeCard(
                    id = id,
                    label = label,
                    selected = settings.theme == id,
                    onClick = { model.setTheme(id) },
                )
            }
            Box(Modifier.fillMaxWidth().height(1.dp).background(Sillon.colors.ln))
            AccentPicker(model, settings)
        }
    }
    CarModeCard()
}

/**
 * One theme, drawn as itself (`.tcard`): its ground with a sheet of two lines and
 * its accent dot, 112 dp high on a phone, the name under it and the « Choisi »
 * chip in the theme's button pair. The border is `--btn`, never the accent: on
 * Papier a lemon ring on a near-white card would vanish.
 */
@Composable
private fun ThemeCard(id: String, label: String, selected: Boolean, onClick: () -> Unit) {
    val colors = Sillon.colors
    val preview = Sillon.theme(themeKindOf(id))
    val shape = RoundedCornerShape(18.dp)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(colors.s2)
            .border(2.dp, if (selected) colors.btn else colors.ln, shape)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(12.dp)
            .semantics(mergeDescendants = true) {
                contentDescription = label
                this.selected = selected
            },
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(112.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(preview.bg)
                .padding(12.dp),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .clip(RoundedCornerShape(8.dp))
                    .background(preview.s1)
                    .padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(7.dp, Alignment.CenterVertically),
            ) {
                Box(
                    Modifier
                        .fillMaxWidth(0.62f)
                        .height(8.dp)
                        .background(preview.tx.copy(alpha = 0.72f), RoundedCornerShape(4.dp)),
                )
                Box(
                    Modifier
                        .fillMaxWidth(0.42f)
                        .height(6.dp)
                        .background(preview.tx.copy(alpha = 0.36f), RoundedCornerShape(4.dp)),
                )
            }
            Box(
                Modifier
                    .align(Alignment.BottomEnd)
                    .padding(10.dp)
                    .size(20.dp)
                    .background(preview.ac, CircleShape),
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth().heightIn(min = 24.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(label, style = Sillon.type.titleSmall.copy(fontWeight = FontWeight.W700), color = colors.tx)
            if (selected) {
                Row(
                    modifier = Modifier
                        .height(22.dp)
                        .background(colors.btn, RoundedCornerShape(NzRadius.pill))
                        .padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(NzGlyph.Check, size = 12.dp, tint = colors.onbtn)
                    Text("CHOISI", style = Sillon.type.labelMono, color = colors.onbtn)
                }
            }
        }
    }
}

/**
 * `AppearanceSettings.svelte`'s `.custom`: the title and its badge (Thème /
 * Active / Mémorisée), the swatch, the hex field (the theme's own accent until a
 * colour is chosen), « Réinitialiser », the error only when the code is wrong,
 * then the pair as it will be painted.
 */
@Composable
private fun AccentPicker(model: SettingsModel, settings: uniffi.nz_ffi.SettingsData) {
    val colors = Sillon.colors
    val theme = themeKindOf(settings.theme)
    val stored = settings.accent
    // On Pochette the colour is dormant, so the preview shows the theme it WILL
    // apply to rather than pretending it is on (the SPA does the same).
    val previewKind = if (theme == NzThemeKind.Pochette) NzThemeKind.Encre else theme
    val seed = stored ?: themeAccentOf(previewKind)
    val pair = nzAccent(colourOf(seed) ?: colors.ac, previewKind)
    var hex by remember(stored, theme) { mutableStateOf(seed.removePrefix("#").uppercase()) }
    var bad by remember(stored, theme) { mutableStateOf(false) }
    val active = stored != null && theme != NzThemeKind.Pochette

    fun commit() {
        val cleaned = hex.removePrefix("#").trim().uppercase()
        if (cleaned.isEmpty()) {
            hex = seed.removePrefix("#").uppercase()
            bad = false
        } else if (HEX6.matches(cleaned)) {
            hex = cleaned
            bad = false
            model.setAccent("#$cleaned")
        } else {
            bad = true
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                "Couleur personnalisée",
                style = Sillon.type.body.copy(fontWeight = FontWeight.W600),
                color = colors.tx,
                modifier = Modifier.semantics { heading() },
            )
            val badge = if (stored == null) "THÈME" else if (active) "ACTIVE" else "MÉMORISÉE"
            Text(
                text = badge,
                style = Sillon.type.labelMono,
                color = if (active) pair.on else colors.dim,
                modifier = Modifier
                    .background(if (active) pair.surface else colors.s2, RoundedCornerShape(NzRadius.pill))
                    .border(1.dp, if (active) Color.Transparent else colors.ln, RoundedCornerShape(NzRadius.pill))
                    .padding(horizontal = 9.dp, vertical = 4.dp),
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            // The swatch: the colour in force, drawn as the web's colour well.
            Box(
                modifier = Modifier
                    .size(46.dp)
                    .border(1.dp, colors.ln, RoundedCornerShape(14.dp))
                    .background(colors.s2, RoundedCornerShape(14.dp))
                    .padding(4.dp)
                    .background(pair.surface, RoundedCornerShape(10.dp))
                    .clearAndSetSemantics {},
            )
            Row(
                modifier = Modifier
                    .weight(1f)
                    .height(46.dp)
                    .background(colors.s1, RoundedCornerShape(NzRadius.pill))
                    .border(
                        if (bad) 2.dp else 1.dp,
                        if (bad) colors.tx else colors.ln,
                        RoundedCornerShape(NzRadius.pill),
                    )
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("#", style = Sillon.type.mono.copy(fontSize = 15.sp), color = colors.dim)
                BasicTextField(
                    value = hex,
                    onValueChange = { typed ->
                        val cleaned = typed.removePrefix("#").uppercase().take(7)
                        hex = cleaned
                        bad = false
                        // Only a COMPLETE colour applies; anything shorter is not a
                        // colour yet, not an error to shout about while typing.
                        if (HEX6.matches(cleaned)) model.setAccent("#$cleaned")
                    },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { commit() }),
                    textStyle = Sillon.type.mono.copy(fontSize = 15.sp, color = colors.tx, letterSpacing = 0.05.em),
                    cursorBrush = SolidColor(colors.acText),
                    modifier = Modifier
                        .weight(1f)
                        .onFocusChanged { if (!it.isFocused && hex != seed.removePrefix("#").uppercase()) commit() }
                        .semantics { contentDescription = "Code hexadécimal de la couleur, sans le dièse" },
                )
            }
        }
        NzButton(
            text = "Réinitialiser",
            onClick = {
                hex = themeAccentOf(previewKind).removePrefix("#")
                bad = false
                model.setAccent(null)
            },
            kind = NzButtonKind.Secondary,
            glyph = NzGlyph.Refresh,
            enabled = stored != null,
            modifier = Modifier.fillMaxWidth(),
        )
        if (bad) {
            Row(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                Icon(NzGlyph.Alert, size = 15.dp, tint = colors.tx)
                Text(
                    "Couleur invalide : six chiffres hexadécimaux, par exemple D2FF3C.",
                    style = Sillon.type.bodySmall.copy(fontWeight = FontWeight.W600),
                    color = colors.tx,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
            }
        }
        if (theme == NzThemeKind.Pochette) {
            Text("APERÇU SUR ENCRE", style = Sillon.type.labelMono, color = colors.dim)
        }
        // The pair as it will be painted (`.preview`): the button, the heart in
        // the ink variant, the dot, the code. Decorative: the field says it.
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(colors.s2, RoundedCornerShape(16.dp))
                .border(1.dp, colors.ln, RoundedCornerShape(16.dp))
                .padding(horizontal = 14.dp, vertical = 12.dp)
                .clearAndSetSemantics {},
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Box(
                modifier = Modifier
                    .height(38.dp)
                    .background(pair.surface, RoundedCornerShape(NzRadius.pill))
                    .border(1.dp, colors.ln, RoundedCornerShape(NzRadius.pill))
                    .padding(horizontal = 18.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text("Lire", style = Sillon.type.label.copy(fontWeight = FontWeight.W700), color = pair.on)
            }
            Icon(NzGlyph.HeartFilled, size = 19.dp, tint = pair.ink)
            Box(
                Modifier
                    .size(22.dp)
                    .border(1.dp, colors.ln, CircleShape)
                    .background(pair.surface, CircleShape),
            )
            Spacer(Modifier.weight(1f))
            Text(text = "#${colourHex(pair.surface)}", style = Sillon.type.mono, color = colors.dim)
        }
    }
}

/** A complete colour code, six hexadecimal digits (`normalizeAccent`). */
private val HEX6 = Regex("^[0-9A-Fa-f]{6}$")

/** `lib/theme.js#themeAccentOf`: the accent a theme paints before a choice. */
private fun themeAccentOf(kind: NzThemeKind): String = when (kind) {
    NzThemeKind.Encre -> "#D2FF3C"
    NzThemeKind.Papier -> "#14130F"
    NzThemeKind.Pochette -> "#FF6B4A"
}

/** `#RRGGBB` of a colour, for the preview's own label. */
private fun colourHex(color: Color): String {
    val value = (color.value shr 32).toInt() and 0xFFFFFF
    return String.format("%06X", value)
}

/** `viz.mode`'s three ids, `modes.js#MODES`' order (MB21 draws two of its scenes). */
internal val VIZ_MODE_IDS = listOf("off", "bars", "scope")

/** What the person reads for each of [VIZ_MODE_IDS]. */
internal val VIZ_MODE_LABELS = listOf("Aucune", "Barres", "Oscilloscope")

/** The segment of a stored `viz.mode`; a value this build does not draw shows the bars. */
internal fun vizModeIndex(mode: String): Int = VIZ_MODE_IDS.indexOf(mode).let { if (it < 0) 1 else it }

/**
 * « Animations » : the eco switch, the knobs of the visualiser, and MB21's door to
 * the full-screen scene.
 *
 * The door is the SPA's own (`VisualizerSettings.svelte#openScreen` →
 * `openProjector()`): the settings choose what the scene draws, and one button
 * opens it. `onOpen` is null in a screenshot test, which then shows the card
 * without a control that could do nothing.
 */
@Composable
internal fun VizSection(
    model: SettingsModel,
    state: SettingsModel.State,
    onOpen: (() -> Unit)? = null,
    isAdmin: Boolean = false,
    onGenres: (() -> Unit)? = null,
) {
    val settings = state.settings ?: return
    if (onOpen != null) {
        SettingsCard(
            title = "Écran d'animation",
        ) {
            NzButton(
                text = "Ouvrir le visualiseur",
                onClick = onOpen,
                glyph = NzGlyph.Maximize,
                kind = NzButtonKind.Secondary,
            )
        }
    }
    SettingsCard(title = "Interface") {
        NzSwitch(
            checked = !settings.motionOff && !settings.eco,
            onCheckedChange = model::setAnimations,
            label = "Animations de l'interface",
            enabled = !settings.eco,
        )
    }
    SettingsCard(
        title = "Mode éco",
    ) {
        NzSwitch(checked = settings.eco, onCheckedChange = model::setEco, label = "Mode éco")
    }
    SettingsCard(title = "Visualiseur") {
        Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.m)) {
            Text("Forme", style = Sillon.type.label, color = Sillon.colors.tx)
            // `modes.js#MODES`' order and words: « Aucune » turns off the
            // playback animation ONLY (the player's bars, the visualiser's scene);
            // eco and « Animations de l'interface » are their own switches above.
            NzSegmented(
                options = VIZ_MODE_LABELS,
                selectedIndex = vizModeIndex(settings.vizMode),
                onSelect = { model.setVizMode(VIZ_MODE_IDS[it]) },
            )
            Text("Palette", style = Sillon.type.label, color = Sillon.colors.tx)
            ChoicePills(
                choices = listOf("Pochette", "Duo", "Monochrome"),
                selected = when (settings.vizPalette) {
                    "duo" -> 1
                    "mono" -> 2
                    else -> 0
                },
                onSelect = { model.setVizPalette(listOf("cover", "duo", "mono")[it]) },
            )
            Text("Intensité", style = Sillon.type.label, color = Sillon.colors.tx)
            NzLevelSlider(
                value = settings.vizIntensity.toFloat(),
                onValueChange = { model.setVizIntensity(it.toDouble()) },
                label = "Intensité du visualiseur",
            )
            Text("Images par seconde", style = Sillon.type.label, color = Sillon.colors.tx)
            NzSegmented(
                options = listOf("30", "60"),
                selectedIndex = if (settings.vizFps <= 30u) 0 else 1,
                onSelect = { model.setVizFps(if (it == 0) 30 else 60) },
            )
            NzSwitch(checked = settings.vizBeat, onCheckedChange = model::setVizBeat, label = "Détection du tempo")
            if (settings.vizMode == "scope") {
                Text("Orientation", style = Sillon.type.label, color = Sillon.colors.tx)
                NzSegmented(
                    options = listOf("Horizontal", "Vertical"),
                    selectedIndex = if (settings.vizScopeOrientation == "vertical") 1 else 0,
                    onSelect = { model.setScopeOrientation(if (it == 1) "vertical" else "horizontal") },
                )
                Text("Couleur", style = Sillon.type.label, color = Sillon.colors.tx)
                ChoicePills(
                    choices = listOf("Duo", "Monochrome"),
                    selected = if (settings.vizScopeColour == "mono") 1 else 0,
                    onSelect = { model.setScopeColour(if (it == 1) "mono" else "duo") },
                )
            }
        }
    }
    // La porte du studio de genres (`VisualizerSettings.svelte:558-566`'s
    // `{#if $isAdmin && CAN_ADMIN}`): l'échappatoire d'un vocabulaire figé, et
    // RIEN pour un membre. La carte n'appelle rien : `GenresEntry` fait ses
    // propres lectures (MB18).
    if (isAdmin && onGenres != null) {
        SettingsCard(
            title = "Studio de genres",
        ) {
            NzButton(
                text = "Ouvrir",
                onClick = onGenres,
                glyph = NzGlyph.Sliders,
                kind = NzButtonKind.Secondary,
            )
        }
    }
}

/**
 * « Téléchargements »: **MB15's own section, hosted**.
 *
 * `OfflineSettingsSection` owns every pixel and every call inside it (the quality
 * a new download takes, what the device holds, the offline-only switch, the play
 * cache's gauge and caps, and the per-title list on its own page) — MB15's note
 * says so, and this lot composes it exactly as it composes `AudioFxSections()`.
 * Nothing is copied here: a second version of the same cards would drift.
 */
@Composable
internal fun DownloadsSection(@Suppress("UNUSED_PARAMETER") model: SettingsModel, @Suppress("UNUSED_PARAMETER") state: SettingsModel.State) {
    // LN14's « Sur vos appareils » is the offline page's second tab: the tab
    // strip and its content live in MB15's module, the content is LN14's own
    // section (one writer per screen, and no copy of the peers' list here).
    fr.neezer.mobile.feature.offline.OfflineSettingsSection(
        peerSets = { fr.neezer.mobile.feature.lan.PeerSetsSection() },
    )
}

/** « Découverte » : the level, and the titles the person does not like. */
@Composable
internal fun DiscoverySection(model: SettingsModel, state: SettingsModel.State) {
    val colors = Sillon.colors
    val step = discoveryStepOf(state.discoveryLevel)
    SettingsCard(
        title = "Niveau de découverte",
    ) {
        Text(step.name, style = Sillon.type.titleSmall, color = colors.tx)
        Row(horizontalArrangement = Arrangement.spacedBy(NzSpacing.xs)) {
            DISCOVERY_STEPS.forEach { choice ->
                NzChip(
                    text = choice.name,
                    onClick = { model.setDiscoveryLevel(if (choice.from == 0.0) 0.0 else choice.from + 0.125) },
                    selected = step.name == choice.name,
                )
            }
        }
    }
    DislikesCard(model, state)
    if (state.admin) state.releases?.let { ReleasesCards(model, it, state.releasesSaving, state.releasesLag) }
}

/**
 * `DislikedTracks.svelte`: the artists, then the titles, each with « Retirer »
 * (optimistic).
 *
 * A person with thousands of them reads 30 rows, then 30 more on demand
 * ([DislikesList]).
 */
@Composable
private fun DislikesCard(model: SettingsModel, state: SettingsModel.State) {
    val colors = Sillon.colors
    val section = state.dislikes
    SettingsCard(
        title = "Je n'aime pas",
    ) {
        // The card's phase replaces in place (M7): the cause, the loading line,
        // the empty note or the window.
        NzSwap(targetState = settingsPhase(section), label = "titres-aines") { phase ->
            when (phase) {
                SETTINGS_PHASE_FAILED -> LoadFailed(
                    cause = section.failure.orEmpty(),
                    onRetry = { model.retry("discovery") },
                )
                SETTINGS_PHASE_LOADING -> Text("Chargement…", style = Sillon.type.bodySmall, color = colors.dim)
                else -> {
                    if (section.stale) StaleNote()
                    val data = section.data ?: return@NzSwap
                    val tracks = remember(data) { data.tracks.asRowSource() }
                    Column {
                        DislikedArtists(data.artists, model.hiddenArtists, onRemove = { model.restoreArtist(it.id) })
                        if (data.artists.isEmpty() || tracks.len() > 0) {
                            if (tracks.len() > 0) DislikesLabel("TITRES")
                            DislikesList(source = tracks, hidden = model.hiddenDislikes, onRemove = model::undislike)
                        }
                    }
                }
            }
        }
    }
}

/**
 * `DislikedTracks.svelte`: 30 rows, then « Afficher N de plus » — rows in the
 * page, not a list scrolling inside a 380 dp box inside a page that scrolls.
 *
 * Every row shown is composed (a `Column`, not a lazy list), so the rows read
 * are exactly the rows shown: one `window()` of 30 at open and one per « de
 * plus » (rule 4; `DislikesListTest` counts them). Not a `ListWindow`: its
 * eviction follows a lazy viewport, and here past four pages it would drop rows
 * still on the page and leave skeletons nobody asks to reload.
 */
@Composable
internal fun DislikesList(source: NzRowSource, hidden: Collection<String>, onRemove: (uniffi.nz_ffi.TrackRow) -> Unit) {
    val total = remember(source) { source.len() }
    var shown by rememberSaveable { mutableIntStateOf(DISLIKES_PAGE) }
    val visible = minOf(shown, total)
    // A cache, not state: the handle's `window` is an in-memory slice, so the
    // rows are read in the frame that shows them — no skeleton flash.
    val rows = remember(source) { ArrayList<uniffi.nz_ffi.TrackRow>() }
    if (rows.size < visible) rows += source.window(rows.size, visible - rows.size)
    if (total == 0) {
        EmptyState(
            title = "Aucun pour l'instant",
            glyph = NzGlyph.ThumbsDown,
        )
        return
    }
    Column {
        for (row in rows.take(visible)) {
            // Removed optimistically: the row is gone in the same frame, and
            // comes back if the server refuses.
            if (row.key in hidden) continue
            key(row.key) { DislikeRow(row, onRemove = { onRemove(row) }) }
        }
        if (total > shown) {
            val more = minOf(DISLIKES_PAGE, total - shown)
            NzButton(
                text = "Afficher $more de plus",
                onClick = { shown += DISLIKES_PAGE },
                kind = NzButtonKind.Ghost,
                modifier = Modifier.padding(top = NzSpacing.xs),
            )
        }
    }
}

@Composable
private fun DislikesLabel(text: String) {
    Text(
        text = text,
        style = Sillon.type.labelMono,
        color = Sillon.colors.dim,
        modifier = Modifier.padding(top = NzSpacing.s, bottom = NzSpacing.xs),
    )
}

/** The disliked artists, thirty at a time like the titles. */
@Composable
internal fun DislikedArtists(
    artists: List<uniffi.nz_ffi.ArtistTileData>,
    hidden: Collection<String>,
    onRemove: (uniffi.nz_ffi.ArtistTileData) -> Unit,
) {
    val left = artists.filter { it.id !in hidden }
    if (left.isEmpty()) return
    val colors = Sillon.colors
    var shown by rememberSaveable { mutableIntStateOf(DISLIKES_PAGE) }
    Column {
        DislikesLabel("ARTISTES")
        for (artist in left.take(shown)) {
            key(artist.id) {
                Row(
                    modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(vertical = NzSpacing.xs),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Avatar(name = artist.name, sizeDp = 40.dp, url = artist.picture)
                    Text(
                        text = artist.name,
                        style = Sillon.type.rowTitle,
                        color = colors.tx,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    NzButton(
                        text = "Retirer",
                        onClick = { onRemove(artist) },
                        kind = NzButtonKind.Ghost,
                        modifier = Modifier.semantics {
                            contentDescription = "Retirer ${artist.name} de « Je n'aime pas »"
                        },
                    )
                }
            }
        }
        if (left.size > shown) {
            NzButton(
                text = "Afficher ${minOf(DISLIKES_PAGE, left.size - shown)} de plus",
                onClick = { shown += DISLIKES_PAGE },
                kind = NzButtonKind.Ghost,
                modifier = Modifier.padding(top = NzSpacing.xs),
            )
        }
    }
}

/**
 * One title of « Je n'aime pas »: the sleeve, the names, and
 * « Retirer » spelled out. The ⋯ button used to remove the dislike at once —
 * a glyph that everywhere else opens a menu, taken back with no word.
 */
@Composable
private fun DislikeRow(row: uniffi.nz_ffi.TrackRow, onRemove: () -> Unit) {
    val colors = Sillon.colors
    // `DislikedTracks.svelte`: a right click (a long press) is the title's ONE
    // menu — where « Retirer de « Je n'aime pas » », « Lire ensuite » and
    // « Aller à l'artiste » are — reached through the shell's door (this module
    // cannot depend on the menu's); without the shell, the row has no press.
    val menu = fr.neezer.mobile.designsystem.LocalNzTrackDoors.current?.trackMenu
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .then(
                if (menu == null) {
                    Modifier
                } else {
                    Modifier.combinedClickable(
                        role = androidx.compose.ui.semantics.Role.Button,
                        // A row that answers a tap (a tap that does nothing reads as
                        // a dead row): the list plays nothing, so a tap is the menu too.
                        onClick = { menu(row) },
                        onLongClick = { menu(row) },
                        onLongClickLabel = "Plus d'actions pour ${row.title}",
                    )
                },
            )
            .padding(vertical = NzSpacing.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        CoverImage(url = row.cover, sizeDp = 40.dp, seed = row.id)
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(row.title, style = Sillon.type.rowTitle, color = colors.tx, maxLines = 1, overflow = TextOverflow.Ellipsis)
            fr.neezer.mobile.designsystem.NzArtistLine(row = row, style = Sillon.type.rowSub, color = colors.dim)
        }
        NzButton(
            text = "Retirer",
            onClick = onRemove,
            kind = NzButtonKind.Ghost,
            modifier = Modifier.semantics { contentDescription = "Retirer ${row.title} de « Je n'aime pas »" },
        )
    }
}

/**
 * A settings card's phase, as the [NzSwap] target: its cause, its loading line,
 * its body. One rule for every panel this lot touches.
 */
internal const val SETTINGS_PHASE_FAILED = "echec"
internal const val SETTINGS_PHASE_LOADING = "chargement"
internal const val SETTINGS_PHASE_CONTENT = "contenu"

internal fun <T> settingsPhase(section: SettingsModel.Section<T>): String = when {
    section.failure != null && section.data == null -> SETTINGS_PHASE_FAILED
    section.data == null -> SETTINGS_PHASE_LOADING
    else -> SETTINGS_PHASE_CONTENT
}

/** « Assistance » : the two versions, the report, the share. */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
internal fun HelpSection(model: SettingsModel, state: SettingsModel.State) {
    val colors = Sillon.colors
    val versions = state.versions
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    SettingsCard(title = "Versions") {
        Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.xs)) {
            Text("Application : ${versions?.app ?: "inconnue"}", style = Sillon.type.body, color = colors.tx)
            Text(
                text = "Noyau (Rust) : ${fr.neezer.mobile.bridge.NzBridge.version ?: "indisponible"}",
                style = Sillon.type.body,
                color = colors.tx,
            )
            Text(
                text = "Serveur : ${versions?.server?.takeIf { it.isNotBlank() } ?: "inconnue"}",
                style = Sillon.type.body,
                color = colors.tx,
            )
        }
    }
    // The native app updates from ITS OWN server channel (`/api/android/native-apk`):
    // a server that predates it answers "mise à jour indisponible", never the
    // WebView APK (`docs/agents/mobile.md`, "Deux apps Android").
    fr.neezer.mobile.feature.setup.UpdateCard()
    // Le dernier plantage (M14). Rien à afficher = rien à dessiner : une carte
    // vide serait un mensonge sur l'état de l'app.
    var crash by remember { mutableStateOf(fr.neezer.mobile.bridge.CrashRecord.read(context)) }
    crash?.let { trace ->
        SettingsCard(
            title = "Dernier incident",
        ) {
            Text(
                text = trace,
                style = Sillon.type.labelMono,
                color = colors.dim,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(160.dp)
                    .background(colors.s2, RoundedCornerShape(NzRadius.field))
                    .padding(NzSpacing.s)
                    .verticalScroll(rememberScrollState()),
            )
            androidx.compose.foundation.layout.FlowRow(
                horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
                verticalArrangement = Arrangement.spacedBy(NzSpacing.xs),
            ) {
                NzButton(
                    text = "Partager l'incident",
                    onClick = {
                        val send = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_TEXT, trace)
                            putExtra(Intent.EXTRA_SUBJECT, "Neezer — incident")
                        }
                        context.startActivity(Intent.createChooser(send, "Partager l'incident"))
                    },
                    glyph = NzGlyph.Share,
                    kind = NzButtonKind.Secondary,
                )
                NzButton(
                    text = "Effacer",
                    onClick = {
                        fr.neezer.mobile.bridge.CrashRecord.clear(context)
                        crash = null
                    },
                    kind = NzButtonKind.Ghost,
                )
            }
        }
    }
    SettingsCard(
        title = "Diagnostic",
    ) {
        NzButton(
            text = "Partager le rapport",
            onClick = {
                scope.launch {
                    val report = model.buildReport() ?: return@launch
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, report)
                        putExtra(Intent.EXTRA_SUBJECT, "Neezer — diagnostic")
                    }
                    context.startActivity(Intent.createChooser(send, "Partager le diagnostic"))
                }
            },
            glyph = NzGlyph.Share,
            kind = NzButtonKind.Secondary,
        )
        val report = state.report
        if (report != null) {
            Text(
                text = report,
                style = Sillon.type.labelMono,
                color = colors.dim,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(180.dp)
                    .background(colors.s2, RoundedCornerShape(NzRadius.field))
                    .padding(NzSpacing.s)
                    .verticalScroll(rememberScrollState()),
            )
        }
    }
}

// -- small shared controls -----------------------------------------------------

/**
 * A row of chips, one selected — the SPA's `.quality`/`.limits` rows.
 *
 * It WRAPS: at a 200 % font scale six chips are wider than a phone, and a plain
 * `Row` cut the last four off the screen (this lot's first capture of
 * *Téléchargements*).
 */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
internal fun ChoicePills(choices: List<String>, selected: Int, onSelect: (Int) -> Unit) {
    androidx.compose.foundation.layout.FlowRow(
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.xs),
        verticalArrangement = Arrangement.spacedBy(NzSpacing.xs),
    ) {
        choices.forEachIndexed { index, label ->
            NzChip(text = label, onClick = { onSelect(index) }, selected = index == selected)
        }
    }
}

/**
 * A horizontal level control (0…1), drawn with Sillon's own tokens: a 6 dp
 * track, a 22 dp thumb and a 48 dp finger box — the SPA's `input[type=range]`
 * measured, not Material's default slider (rule 5: no default-looking widget).
 */
@Composable
internal fun NzLevelSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    label: String,
    modifier: Modifier = Modifier,
) {
    val colors = Sillon.colors
    val fraction = value.coerceIn(0f, 1f)
    BoxWithConstraints(
        modifier = modifier
            .fillMaxWidth()
            .height(NzMinTouchTarget)
            .semantics {
                contentDescription = label
                progressBarRangeInfo = androidx.compose.ui.semantics.ProgressBarRangeInfo(fraction, 0f..1f)
            }
            .pointerInput(Unit) {
                detectHorizontalDragGestures { change, _ ->
                    val width = size.width.toFloat().coerceAtLeast(1f)
                    onValueChange((change.position.x / width).coerceIn(0f, 1f))
                }
            },
    ) {
        val travel = (maxWidth - THUMB).coerceAtLeast(0.dp)
        Box(
            Modifier
                .align(Alignment.CenterStart)
                .fillMaxWidth()
                .height(6.dp)
                .background(colors.s2, RoundedCornerShape(NzRadius.pill)),
        )
        Box(
            Modifier
                .align(Alignment.CenterStart)
                .width(travel * fraction + THUMB)
                .height(6.dp)
                .background(colors.btn, RoundedCornerShape(NzRadius.pill)),
        )
        Box(
            Modifier
                .align(Alignment.CenterStart)
                .padding(start = travel * fraction)
                .size(THUMB)
                .background(colors.onbtn, CircleShape)
                .border(1.dp, colors.ln, CircleShape),
        )
    }
}

/** The level slider's thumb, and the dot its track ends in. */
private val THUMB = 22.dp

/** `DislikedTracks.svelte#PAGE`: the rows shown at once, and each « de plus ». */
private const val DISLIKES_PAGE = 30
