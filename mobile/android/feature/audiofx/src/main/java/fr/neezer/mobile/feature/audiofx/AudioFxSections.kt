package fr.neezer.mobile.feature.audiofx

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.background
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleStartEffect
import fr.neezer.mobile.designsystem.Icon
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
import fr.neezer.mobile.designsystem.NzSlider
import fr.neezer.mobile.designsystem.NzSpacing
import fr.neezer.mobile.designsystem.NzSwap
import fr.neezer.mobile.designsystem.NzSwitch
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.designsystem.nzSliderSnap
import uniffi.nz_ffi.FxState
import uniffi.nz_ffi.FxWarning

/** The ten sliders' centres, low to high (`nscore::dsp::EQ_FREQS`). */
private val BAND_HZ = listOf(31, 62, 125, 250, 500, 1_000, 2_000, 4_000, 8_000, 16_000)

/**
 * The audio-effects block Réglages shows (lot MB12): the output and its verdict,
 * mono and balance, the bass lift and the normalization, the ten-band equalizer
 * with its meter and its presets, and the transitions.
 *
 * One composable, called from `:feature:settings`, so the effects have a single
 * definition instead of a copy in each settings section. The behaviour is
 * `webapp/src/components/AudioEffects.svelte`'s, ported: the same cards in the
 * same order, the same French sentences, the same rules — and the meter runs only
 * while this composable is composed.
 *
 * With no core (a host without the native library), the card still draws and says
 * so: it never spins and never lies about a value it does not have.
 */
@Composable
fun AudioFxSections(modifier: Modifier = Modifier) {
    val backend = remember { bridgeAudioFx() }
    if (backend == null) {
        NzCard(modifier.fillMaxWidth()) {
            Text(
                text = "Les effets audio ne sont pas disponibles : le moteur audio de " +
                    "l'application n'a pas pu démarrer.",
                style = Sillon.type.body,
                color = Sillon.colors.dim,
            )
        }
        return
    }
    val model = remember(backend) { AudioFxModel(backend) }
    LaunchedEffect(model) { model.start() }
    MeterWhileSeen(model)
    // The route watcher had no caller: the engine's route stayed `default` for the
    // life of the process, so no headset ever showed and a verdict taken on a
    // speaker still applied to it. It is the card's for now (the media service
    // owning it is the note's « still owed »).
    val appContext = LocalContext.current.applicationContext
    DisposableEffect(backend) {
        val watcher = AudioRouteWatcher(appContext) { route ->
            runCatching { backend.setRoute(route) }
            model.reloadState()
        }
        watcher.start()
        onDispose { watcher.stop() }
    }
    AudioFxPanel(model, modifier)
}

/**
 * The meter is the CARD's: it runs while the card is SEEN and is stopped and
 * joined when the card leaves or the screen goes off — 25 frames a second for
 * nobody otherwise.
 */
@Composable
internal fun MeterWhileSeen(model: AudioFxModel) {
    LifecycleStartEffect(model) {
        model.openMeter()
        onStopOrDispose { model.closeMeter() }
    }
}

/** The cards themselves, over a model — what the screenshot test renders. */
@Composable
internal fun AudioFxPanel(model: AudioFxModel, modifier: Modifier = Modifier) {
    val state = model.state
    // The page already scrolls (`:feature:settings`' pane): this block only
    // stacks its cards, or a nested scrollable would be measured with an
    // infinite height and crash.
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(NzSpacing.m),
    ) {
        // The panel's phase replaces in place (M7): the first read's line, then
        // the five cards.
        //
        // The inner `Column` is not decoration: `AnimatedContent` lays its
        // children in a BOX, so five cards given to it directly are all painted
        // at the same bounds (measured on `06-lecture-et-son`, run 45939410793:
        // five siblings at `[85,860][995,1903]`, `precheck overlap=1 targets=1`
        // — the equaliser's switch read 48 × 22 dp). Every other `NzSwap` call
        // site stacks its rows in a `Column`; this one forgot it in X6.
        NzSwap(
            targetState = if (state == null) AUDIOFX_LOADING else AUDIOFX_CONTENT,
            label = "effets-audio",
        ) { phase ->
            if (phase == AUDIOFX_LOADING) {
                // The first read is `kv` only: it lands in the frame it was asked
                // for, and a card that cannot read says why instead of spinning.
                Text(
                    text = model.failure ?: "Lecture des réglages…",
                    style = Sillon.type.body,
                    color = Sillon.colors.dim,
                )
            } else if (state != null) {
                Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.m)) {
                    OutputCard(model, state)
                    PanCard(model, state)
                    AudioCard(model, state)
                    EqualizerCard(model, state)
                    TransitionsCard(model, state)
                }
            }
        }
    }
}

/** The panel's phases, as the [NzSwap] target. */
internal const val AUDIOFX_LOADING = "chargement"
internal const val AUDIOFX_CONTENT = "contenu"

// -- the cards -----------------------------------------------------------------

@Composable
private fun OutputCard(model: AudioFxModel, state: FxState) {
    FxCard(FxCopy.OUTPUT_TITLE) {
        FxChoiceRow(
            options = FxCopy.OUTPUT_MODES.map { it.first },
            selected = FxCopy.OUTPUT_MODES.indexOfFirst { it.second == state.output }.coerceAtLeast(0),
            onSelect = { index -> model.setOutput(FxCopy.OUTPUT_MODES[index].second) },
            label = "Sortie audio",
        )
        Spacer(Modifier.height(NzSpacing.s))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                glyph = if (state.routeText.startsWith("Bluetooth")) NzGlyph.Bluetooth else NzGlyph.Speaker,
                size = 16.dp,
                tint = Sillon.colors.dim,
            )
            Column(Modifier.weight(1f)) {
                Text(state.pathText, style = Sillon.type.label, color = Sillon.colors.tx)
                if (state.whyText.isNotEmpty()) {
                    Text(
                        text = state.whyText,
                        style = Sillon.type.bodySmall,
                        color = Sillon.colors.dim,
                    )
                }
            }
        }
        val retryAt = state.retryAtMs
        if (retryAt != null) {
            Spacer(Modifier.height(NzSpacing.s))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = FxCopy.RETRY_NEXT_TRACK,
                    style = Sillon.type.bodySmall,
                    color = Sillon.colors.dim,
                    modifier = Modifier.weight(1f),
                )
                NzButton(FxCopy.retry(), { model.retryNow() }, kind = NzButtonKind.Secondary)
            }
        }
    }
}

@Composable
private fun PanCard(model: AudioFxModel, state: FxState) {
    FxCard(FxCopy.PAN_TITLE) {
        FxSwitchRow(FxCopy.MONO, state.mono, model::setMono)
        Spacer(Modifier.height(NzSpacing.s))
        // The slider carries no value of its own: the summary line below already
        // says « Stéréo · 30 % à gauche », and at a 200 % font scale the repeated
        // one was truncated to « 30 % à … » anyway (the capture showed it).
        FxSlider(
            value = (state.balance + 1f) / 2f,
            onChange = { fraction -> model.setBalance(fraction * 2f - 1f) },
            label = "Balance gauche-droite",
            valueText = "",
            valueWidth = 0.dp,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(FxCopy.LEFT, style = Sillon.type.bodySmall, color = Sillon.colors.dim)
            Spacer(Modifier.weight(1f))
            Text(FxCopy.RIGHT, style = Sillon.type.bodySmall, color = Sillon.colors.dim)
        }
        Spacer(Modifier.height(NzSpacing.s))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
        ) {
            Text(
                text = "${if (state.mono) "Mono" else "Stéréo"} · ${state.panText}",
                style = Sillon.type.label,
                color = Sillon.colors.tx,
                modifier = Modifier.weight(1f),
            )
            NzChip(
                text = FxCopy.CENTRE,
                onClick = { model.resetBalance() },
                selected = state.balance == 0f,
            )
        }
    }
}

@Composable
private fun AudioCard(model: AudioFxModel, state: FxState) {
    FxCard(FxCopy.AUDIO_TITLE) {
        Text(FxCopy.VOLUME, style = Sillon.type.label, color = Sillon.colors.tx)
        Spacer(Modifier.height(NzSpacing.xs))
        val shown = if (model.muted) 0f else model.level
        Row(verticalAlignment = Alignment.CenterVertically) {
            NzIconButton(
                glyph = if (shown <= 0f) NzGlyph.Mute else NzGlyph.Volume,
                contentDescription = FxCopy.MUTE,
                onClick = model::toggleMute,
                selected = model.muted,
            )
            Box(Modifier.weight(1f)) {
                FxSlider(
                    value = shown,
                    onChange = model::setVolume,
                    label = FxCopy.VOLUME_OUTPUT,
                    valueText = FxFormat.percent(shown),
                )
            }
        }
        Spacer(Modifier.height(NzSpacing.m))
        Text(FxCopy.NORMALIZATION, style = Sillon.type.label, color = Sillon.colors.tx)
        Spacer(Modifier.height(NzSpacing.xs))
        FxChoiceRow(
            options = FxCopy.NORM_LEVELS.map { it.first },
            selected = FxCopy.NORM_LEVELS.indexOfFirst { it.second == state.normalization }
                .coerceAtLeast(0),
            onSelect = { index -> model.setNormalization(FxCopy.NORM_LEVELS[index].second) },
            label = FxCopy.NORMALIZATION,
        )
        Spacer(Modifier.height(NzSpacing.m))
        Text(FxCopy.BASS, style = Sillon.type.label, color = Sillon.colors.tx)
        Spacer(Modifier.height(NzSpacing.xs))
        FxSlider(
            value = state.bass,
            onChange = model::setBass,
            label = FxCopy.BASS,
            valueText = FxFormat.percent(state.bass),
        )
    }
}

@Composable
private fun EqualizerCard(model: AudioFxModel, state: FxState) {
    FxCard(FxCopy.EQ_TITLE) {
        FxSwitchRow(FxCopy.EQ_SWITCH, state.eqEnabled, model::setEqEnabled)
        Spacer(Modifier.height(NzSpacing.m))

        PresetsBlock(model, state)
        Spacer(Modifier.height(NzSpacing.m))
        MeterBlock(model, state)
        Spacer(Modifier.height(NzSpacing.m))
        FadersBlock(model, state)
        // The saturation warning lives in its own RESERVED slot under the
        // bands: it used to be inserted above them, and every time it came or
        // went the ten bands (and the Transitions card) jumped under the finger
        // that was moving them (reported 2026-12-17). Nothing above or below it
        // moves any more — `AudioFxStabilityTest` measures the tops.
        Spacer(Modifier.height(NzSpacing.s))
        FxWarningSlot(
            warning = model.meter?.warning,
            canReduce = !model.busy,
            onReduce = { cut -> model.reduceVolume(cut) },
        )
    }
}

@Composable
private fun PresetsBlock(model: AudioFxModel, state: FxState) {
    val builtins = state.presets.filter { it.builtin }
    val mine = state.presets.filter { !it.builtin }
    val selectedId = model.selectedId()
    FxGroupHeader(FxCopy.BUILTINS, builtins.size.toString(), onAdd = null)
    FxBandsWrap {
        builtins.forEach { preset ->
            NzChip(
                text = preset.name,
                onClick = { model.usePreset(preset) },
                selected = state.activePreset == preset.id,
            )
        }
    }
    Spacer(Modifier.height(NzSpacing.s))
    FxGroupHeader(FxCopy.MINE, mine.size.toString()) { model.openNaming() }
    if (mine.isEmpty()) {
        Text(FxCopy.NO_PRESETS, style = Sillon.type.bodySmall, color = Sillon.colors.dim)
    } else {
        FxBandsWrap {
            mine.forEach { preset ->
                NzChip(
                    text = preset.name,
                    onClick = { model.usePreset(preset) },
                    selected = selectedId == preset.id,
                )
            }
        }
    }
    Spacer(Modifier.height(NzSpacing.xs))
    val draftName = model.draftName
    val selection = state.presets.firstOrNull { it.id == selectedId }
    if (draftName != null) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FxTextField(
                value = draftName,
                onValueChange = model::editName,
                placeholder = FxCopy.PRESET_PLACEHOLDER,
                label = FxCopy.PRESET_NAME,
                modifier = Modifier.weight(1f),
                // `AudioEffects.svelte#onNameKey`: Entrée enregistre, comme le bouton.
                onDone = { model.confirmSave() },
            )
            NzButton(FxCopy.SAVE, { model.confirmSave() }, kind = NzButtonKind.Primary, enabled = draftName.isNotBlank())
            NzButton(FxCopy.CANCEL, { model.cancelNaming() }, kind = NzButtonKind.Ghost)
        }
    } else {
        // `.pstate`: what the curve is, in the web's words — a built-in, one of
        // mine (« modifié » in bold once the curve or the level moved), or
        // nothing named at all. Above the buttons, on its own line: beside them
        // it was squeezed into a two-character column (the first capture).
        Text(
            text = buildAnnotatedString {
                when {
                    selection == null -> append(FxCopy.CUSTOM_SETTING)
                    selection.builtin -> append("« ${selection.name} » · intégré")
                    selection.modified -> {
                        append("« ${selection.name} » · ")
                        withStyle(SpanStyle(fontWeight = FontWeight.Bold, color = Sillon.colors.tx)) {
                            append(FxCopy.MODIFIED)
                        }
                    }
                    else -> append("« ${selection.name} »")
                }
            },
            style = Sillon.type.bodySmall,
            color = Sillon.colors.dim,
            modifier = Modifier.fillMaxWidth(),
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (selection?.builtin == true || selection == null) {
                NzButton(FxCopy.SAVE_AS, { model.openNaming() }, kind = NzButtonKind.Secondary)
            } else {
                // Disabled until there is something to write (the SPA's
                // `disabled={!dirty}`): pressing it on an unchanged preset did a
                // write that changed nothing and said nothing.
                NzButton(
                    FxCopy.UPDATE,
                    { model.updateSelected() },
                    kind = NzButtonKind.Secondary,
                    enabled = selection.modified,
                )
                NzButton(FxCopy.DELETE, { model.deleteSelected() }, kind = NzButtonKind.Ghost)
            }
        }
    }
}

@Composable
private fun MeterBlock(model: AudioFxModel, state: FxState) {
    val frame = model.meter
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(NzGlyph.Activity, size = 14.dp, tint = Sillon.colors.dim)
        Text(FxCopy.METER_TITLE, style = Sillon.type.label, color = Sillon.colors.tx)
    }
    // The three readings get their own line: beside the title they were squeezed
    // into a 40 dp column and wrapped letter by letter (the first capture).
    val note = FxCopy.meterNote(
        hasFrame = frame != null,
        available = frame?.available ?: false,
        measured = frame?.measured ?: false,
        reason = frame?.reason.orEmpty(),
        eqEnabled = state.eqEnabled,
    )
    // The line keeps the height of its longest sentence whatever it says: the
    // readings replacing « Mesure en cours… » when the sound starts must not
    // push the bands below it down by a line.
    Box(Modifier.fillMaxWidth()) {
        Text(
            text = FxCopy.METER_LONGEST,
            style = Sillon.type.bodySmall,
            modifier = Modifier.alpha(0f).clearAndSetSemantics {},
        )
        when {
            note != null || frame == null -> Text(
                text = note.orEmpty(),
                style = Sillon.type.bodySmall,
                color = Sillon.colors.dim,
            )

            else -> androidx.compose.foundation.layout.FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(NzSpacing.m),
            ) {
                FxReading(FxCopy.METER_PEAK, FxFormat.db(frame.peakDb))
                FxReading(FxCopy.METER_HEADROOM, FxFormat.db(frame.headroomDb))
                FxReading(FxCopy.METER_LIMITER, FxFormat.db(frame.reductionDb))
            }
        }
    }
}

/**
 * The ten bands, one HORIZONTAL row each, low to high: the frequency on the left,
 * a full-width rail with 0 dB marked at its centre and the band's measured level
 * inside it, the gain on the right in tabular figures (reported 2026-12-17: the
 * vertical faders, two rows of five on a phone, were too short to set a decibel
 * and sat next to the page's back gesture). A row is the 48 dp finger target;
 * the two side columns scale with the font so the rail never changes length
 * while a value changes.
 */
@Composable
private fun FadersBlock(model: AudioFxModel, state: FxState) {
    val levels = model.meter?.bands.orEmpty()
    val em = with(LocalDensity.current) { 14.sp.toDp() }
    val side = em * 2.6f
    val figures = Sillon.type.label.copy(fontFeatureSettings = "tnum")
    Column(Modifier.fillMaxWidth()) {
        BAND_HZ.forEachIndexed { index, hz ->
            val db = state.bands.getOrElse(index) { 0f }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = NzMinTouchTarget),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
            ) {
                Text(
                    text = FxFormat.frequency(hz),
                    style = figures,
                    color = Sillon.colors.dim,
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier.width(side).clearAndSetSemantics {},
                )
                NzSlider(
                    value = (db - BAND_DB_MIN) / BAND_DB_SPAN,
                    onValueChange = { fraction ->
                        val next = bandDb(fraction)
                        if (next != db) model.setBand(index, next)
                    },
                    modifier = Modifier.weight(1f),
                    label = "${FxFormat.frequency(hz)} Hz",
                    enabled = state.eqEnabled,
                    positions = BAND_POSITIONS,
                    origin = 0.5f,
                    level = levels.getOrElse(index) { 0f },
                    stateText = "${FxFormat.gain(db)} dB",
                )
                Text(
                    text = FxFormat.gain(db),
                    style = figures,
                    color = if (state.eqEnabled) Sillon.colors.tx else Sillon.colors.dim,
                    textAlign = TextAlign.End,
                    maxLines = 1,
                    softWrap = false,
                    modifier = Modifier.width(side).clearAndSetSemantics {},
                )
            }
        }
        // Always laid out, shown only while the equalizer is off: a line that
        // came and went with the switch moved everything under it.
        Text(
            text = FxCopy.EQ_OFF,
            style = Sillon.type.bodySmall,
            color = Sillon.colors.dim,
            modifier = if (state.eqEnabled) Modifier.alpha(0f).clearAndSetSemantics {} else Modifier,
        )
    }
}

/** A band's gain, −16…+16 dB in whole decibels (the SPA's `step="1"`). */
internal const val BAND_DB_MIN = -16f
internal const val BAND_DB_SPAN = 32f
internal const val BAND_POSITIONS = 33

internal fun bandDb(fraction: Float): Float =
    (nzSliderSnap(fraction, BAND_POSITIONS) * BAND_DB_SPAN + BAND_DB_MIN).coerceIn(BAND_DB_MIN, -BAND_DB_MIN)

@Composable
private fun TransitionsCard(model: AudioFxModel, state: FxState) {
    FxCard(FxCopy.TRANSITIONS_TITLE) {
        FxSwitchRow(
            FxCopy.CROSSFADE,
            state.crossfadeEnabled,
            { on -> model.setCrossfade(on, state.crossfadeS) },
        )
        FxSlider(
            value = state.crossfadeS / 12f,
            onChange = { fraction -> model.setCrossfade(state.crossfadeEnabled, fraction * 12f) },
            label = FxCopy.CROSSFADE_DURATION,
            valueText = FxFormat.fade(state.crossfadeS),
            valueWidth = 104.dp,
            enabled = state.crossfadeEnabled,
        )
        Spacer(Modifier.height(NzSpacing.m))
        FxSwitchRow(
            FxCopy.SKIP_FADE,
            state.crossfadeOnSkip,
            { on -> model.setSkipFade(on, state.crossfadeSkipS) },
            enabled = state.crossfadeEnabled,
        )
        FxSlider(
            value = state.crossfadeSkipS / 5f,
            onChange = { fraction -> model.setSkipFade(state.crossfadeOnSkip, fraction * 5f) },
            label = FxCopy.SKIP_DURATION,
            valueText = FxFormat.skipFade(state.crossfadeSkipS),
            valueWidth = 104.dp,
            enabled = state.crossfadeEnabled && state.crossfadeOnSkip,
        )
        Spacer(Modifier.height(NzSpacing.m))
        FxSwitchRow(FxCopy.TRIM, state.trim, model::setTrim)
        val span = FxCopy.TRIM_DB_MAX - FxCopy.TRIM_DB_MIN
        FxSlider(
            value = (state.trimDb - FxCopy.TRIM_DB_MIN) / span,
            onChange = { fraction -> model.setTrimDb(FxCopy.TRIM_DB_MIN + fraction * span) },
            label = FxCopy.TRIM_THRESHOLD,
            valueText = FxCopy.trimThreshold(state.trimDb),
            valueWidth = 104.dp,
            enabled = state.trim,
        )
    }
}

// -- the pieces ----------------------------------------------------------------

/** The card's shape: a title, then the controls. */
@Composable
private fun FxCard(title: String, content: @Composable () -> Unit) {
    NzCard(Modifier.fillMaxWidth()) {
        Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.xs)) {
            Text(title, style = Sillon.type.title, color = Sillon.colors.tx)
            Spacer(Modifier.height(NzSpacing.xs))
            content()
        }
    }
}

@Composable
private fun FxGroupHeader(title: String, count: String, onAdd: (() -> Unit)?) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
    ) {
        Text(title, style = Sillon.type.label, color = Sillon.colors.tx)
        Text(count, style = Sillon.type.bodySmall, color = Sillon.colors.dim)
        Spacer(Modifier.weight(1f))
        if (onAdd != null) {
            NzChip(FxCopy.NEW_PRESET, onAdd, selected = false, glyph = NzGlyph.Plus)
        }
    }
}

/** Chips wrap, they never squeeze: six preset names are wider than a phone. */
@Composable
private fun FxBandsWrap(content: @Composable () -> Unit) {
    androidx.compose.foundation.layout.FlowRow(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.xs),
        verticalArrangement = Arrangement.spacedBy(NzSpacing.xs),
    ) {
        content()
    }
}

@Composable
private fun FxSwitchRow(
    title: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit,
    enabled: Boolean = true,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
    ) {
        Text(
            text = title,
            style = Sillon.type.label,
            color = Sillon.colors.tx,
            modifier = Modifier.weight(1f),
        )
        // The switch's own name for TalkBack, in SEMANTICS and not as a label
        // beside it: `NzSwitch` draws a label inline, and MB16 measured that a
        // label inside a row with a weighted child squeezes the row to a
        // one-letter column.
        NzSwitch(
            checked = checked,
            onCheckedChange = onChange,
            enabled = enabled,
            modifier = Modifier.semantics { contentDescription = title },
        )
    }
}

@Composable
private fun FxChoiceRow(
    options: List<String>,
    selected: Int,
    onSelect: (Int) -> Unit,
    label: String,
) {
    androidx.compose.foundation.layout.FlowRow(
        modifier = Modifier
            .fillMaxWidth()
            .semantics { contentDescription = label },
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.xs),
        verticalArrangement = Arrangement.spacedBy(NzSpacing.xs),
    ) {
        options.forEachIndexed { index, option ->
            NzChip(option, { onSelect(index) }, selected = index == selected)
        }
    }
}

/**
 * A labelled horizontal slider: the design system's [NzSlider] (the SPA's
 * `input[type=range]` drawing, never a Material default) and its readout.
 */
@Composable
private fun FxSlider(
    value: Float,
    onChange: (Float) -> Unit,
    label: String,
    valueText: String,
    enabled: Boolean = true,
    /**
     * The readout's column. `.val` is 46 px, right-aligned, for « 57 % »; the
     * fades' words (« enchaîné direct ») need their own, fixed so the rail does
     * not change length under the thumb as the text changes. `0.dp`: no column
     * (the balance has its labels under the rail).
     */
    valueWidth: Dp = 52.dp,
) {
    val colors = Sillon.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .sizeIn(minHeight = 48.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
    ) {
        NzSlider(
            value = value,
            onValueChange = onChange,
            modifier = Modifier.weight(1f),
            label = label,
            enabled = enabled,
        )
        if (valueWidth > 0.dp) {
            Text(
                text = valueText,
                style = Sillon.type.label,
                color = if (enabled) colors.tx else colors.dim,
                textAlign = TextAlign.End,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.width(valueWidth),
            )
        }
    }
}

/** One number with its name, in the meter's header. */
@Composable
private fun FxReading(name: String, value: String) {
    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(name, style = Sillon.type.bodySmall, color = Sillon.colors.dim)
        Text(value, style = Sillon.type.bodySmall, color = Sillon.colors.tx)
    }
}

/**
 * The saturation warning's slot: always laid out, as tall as the LONGEST warning
 * the card can show (« Risque de saturation », « … de plus depuis votre
 * réglage », a two-digit cut), so its coming, its going and a change of tone or
 * of numbers never move a control above or below it — the bands under the
 * finger least of all. The warning itself fades in and out over it (`fast`,
 * nothing at eco, capped under reduced motion: M13/M14). Empty, the slot is
 * blank space at the foot of the card, never a box.
 */
@Composable
private fun FxWarningSlot(
    warning: FxWarning?,
    canReduce: Boolean,
    onReduce: (Double) -> Unit,
) {
    val motion = Sillon.motion
    // The last warning shown, so the fade-out still draws its words.
    val held = remember { arrayOfNulls<FxWarning>(1) }
    if (warning != null) held[0] = warning
    Box(Modifier.fillMaxWidth()) {
        FxWarningBanner(
            tone = FxWarningLongest.TONE,
            reduction = FxWarningLongest.DB,
            fromChange = true,
            cut = FxWarningLongest.DB,
            canReduce = false,
            onReduce = {},
            modifier = Modifier.alpha(0f).clearAndSetSemantics {},
        )
        AnimatedVisibility(
            visible = warning != null,
            enter = fadeIn(motion.fast()),
            exit = fadeOut(motion.tween(NzDur.Fast, NzEase.Exit)),
        ) {
            val shown = warning ?: held[0]
            if (shown != null) {
                FxWarningBanner(
                    tone = shown.tone,
                    reduction = FxFormat.db(shown.reductionDb),
                    fromChange = shown.fromChange,
                    cut = FxFormat.db(shown.cutDb),
                    canReduce = canReduce && warning != null,
                    onReduce = { onReduce(shown.cutDb) },
                )
            }
        }
    }
}

/** The widest warning the slot is sized for (a cut of two digits, the longer tone). */
internal object FxWarningLongest {
    const val TONE = "warn"
    const val DB = "\u221288,8 dB"
}

/**
 * The warning: what the equalizer is doing, and the one button that answers it.
 * The tone colours it — amber for a warning, the theme's alert red for a clip —
 * never a colour the theme does not own.
 */
@Composable
private fun FxWarningBanner(
    tone: String,
    reduction: String,
    fromChange: Boolean,
    cut: String,
    canReduce: Boolean,
    onReduce: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = Sillon.colors
    val clip = tone == "clip"
    // A bare block, not a card inside the card: the equalizer card already is one.
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(androidx.compose.foundation.shape.RoundedCornerShape(NzRadius.field))
            .background(colors.s2)
            .padding(NzSpacing.s),
        verticalArrangement = Arrangement.spacedBy(NzSpacing.xs),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
            verticalAlignment = Alignment.Top,
        ) {
            Icon(NzGlyph.Alert, size = 18.dp, tint = if (clip) colors.ac else colors.acMark)
            Column(Modifier.weight(1f)) {
                // The tone is what TalkBack announces (the SPA's `warnAnnounce`
                // changes on the tone only): a live region on the numbers would
                // speak 25 times a second.
                Text(
                    text = if (clip) FxCopy.clip() else FxCopy.warn(),
                    style = Sillon.type.label,
                    color = colors.tx,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
                Text(
                    text = FxCopy.limiterPulls(
                        reduction,
                        if (fromChange) FxCopy.moreSinceChange() else "",
                    ),
                    style = Sillon.type.bodySmall.copy(fontFeatureSettings = "tnum"),
                    color = colors.dim,
                )
            }
        }
        // The button gets its own line: beside the sentence it halved the text's
        // width and wrapped « le limiteur réduit de 6,4 dB » into three lines.
        NzButton(
            text = FxCopy.reduceVolume(cut),
            onClick = onReduce,
            kind = NzButtonKind.Secondary,
            enabled = canReduce,
        )
    }
}

/** A text field the design system does not have yet: 48 dp, Sillon's own pair. */
@Composable
private fun FxTextField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    label: String,
    modifier: Modifier = Modifier,
    onDone: (() -> Unit)? = null,
) {
    val colors = Sillon.colors
    // The field takes the focus as it opens (`AudioEffects.svelte`'s
    // `nameInput?.focus()`): « Enregistrer comme… » then typing, no extra tap.
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    androidx.compose.material3.TextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier
            .height(56.dp)
            .focusRequester(focus)
            .semantics { contentDescription = label },
        singleLine = true,
        keyboardOptions = KeyboardOptions(
            capitalization = KeyboardCapitalization.Sentences,
            imeAction = ImeAction.Done,
        ),
        keyboardActions = KeyboardActions(onDone = { onDone?.invoke() }),
        placeholder = { Text(placeholder, style = Sillon.type.bodySmall) },
        textStyle = Sillon.type.body,
        colors = androidx.compose.material3.TextFieldDefaults.colors(
            focusedContainerColor = colors.s2,
            unfocusedContainerColor = colors.s2,
            focusedTextColor = colors.tx,
            unfocusedTextColor = colors.tx,
            cursorColor = colors.acMark,
            focusedIndicatorColor = colors.acMark,
            unfocusedIndicatorColor = colors.ln,
        ),
    )
}
