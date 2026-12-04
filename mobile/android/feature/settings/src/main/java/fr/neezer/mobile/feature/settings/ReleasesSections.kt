package fr.neezer.mobile.feature.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import fr.neezer.mobile.designsystem.Icon
import fr.neezer.mobile.designsystem.NzButton
import fr.neezer.mobile.designsystem.NzButtonKind
import fr.neezer.mobile.designsystem.NzGlyph
import fr.neezer.mobile.designsystem.NzMinTouchTarget
import fr.neezer.mobile.designsystem.NzRadius
import fr.neezer.mobile.designsystem.NzSpacing
import fr.neezer.mobile.designsystem.NzSwitch
import fr.neezer.mobile.designsystem.Sillon
import uniffi.nz_ffi.ReleaseSettingsChange
import uniffi.nz_ffi.ReleaseSettingsData

/**
 * The administrator's two releases cards, as `Settings.svelte` draws them under
 * « Titres que vous n'aimez pas »: « Nouveautés » (the server's check — how
 * often, whom it watches, how far back — and « Vérifier maintenant ») and
 * « Sources de découverte » (the open services and the Last.fm key).
 *
 * Every control sends ONE key (`saveReleases`), and what the card then shows
 * is the server's clamped answer, never the typed value (rule 6).
 */
@Composable
internal fun ReleasesCards(model: SettingsModel, rel: ReleaseSettingsData, saving: Boolean, lag: String? = null) {
    val colors = Sillon.colors
    SettingsCard(title = "Nouveautés") {
        NzSwitch(
            checked = rel.on,
            onCheckedChange = { model.saveReleases(ReleaseSettingsChange(on = it)) },
            enabled = !saving,
            label = "Vérifier les nouveautés automatiquement",
        )
        if (rel.on) {
            Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.xs)) {
                ReleasesNumber("Vérifier toutes les", rel.every, "h", !saving) {
                    model.saveReleases(ReleaseSettingsChange(every = it))
                }
                ReleasesNumber("Plus écoutés suivis par personne", rel.listened, null, !saving) {
                    model.saveReleases(ReleaseSettingsChange(listened = it))
                }
                ReleasesNumber("Artistes proches par favori", rel.close, null, !saving) {
                    model.saveReleases(ReleaseSettingsChange(close = it))
                }
                ReleasesNumber("Sorties des derniers", rel.window, "jours", !saving) {
                    model.saveReleases(ReleaseSettingsChange(window = it))
                }
            }
        }
        NzButton(
            text = if (rel.running) "Vérification…" else "Vérifier maintenant",
            onClick = model::checkReleases,
            kind = NzButtonKind.Secondary,
            glyph = NzGlyph.Refresh,
            enabled = !rel.running,
        )
        Text(releasesStats(rel), style = Sillon.type.bodySmall, color = colors.dim)
        releasesLastRun(rel.lastRun)?.let {
            Text("Dernière vérification $it", style = Sillon.type.bodySmall, color = colors.dim)
        }
        if (rel.lastError.isNotBlank()) ReleasesWarning(rel.lastError)
        lag?.let { ReleasesWarning(it) }
    }

    SettingsCard(title = "Sources de découverte") {
        NzSwitch(
            checked = rel.ext,
            onCheckedChange = { model.saveReleases(ReleaseSettingsChange(ext = it)) },
            enabled = !saving,
            label = "Artistes proches selon ListenBrainz et MusicBrainz",
        )
        LastfmKeyField(model, stored = rel.lastfm, saving = saving)
        releasesFound(rel.foundListenbrainz, rel.foundLastfm)?.let {
            Text(it, style = Sillon.type.bodySmall, color = colors.dim)
        }
        if (rel.extError.isNotBlank()) ReleasesWarning(rel.extError)
    }
}

/**
 * One `.rel-field`: the label, then a short field and its unit. The value is
 * sent on « OK » or when the field loses focus (the web's `on:change`), and only
 * when it changed; anything that is not a whole number puts the server's back.
 */
@Composable
private fun ReleasesNumber(
    label: String,
    value: UInt,
    suffix: String?,
    enabled: Boolean,
    onCommit: (UInt) -> Unit,
) {
    val colors = Sillon.colors
    val focus = LocalFocusManager.current
    var text by remember(value) { mutableStateOf(value.toString()) }
    fun commit() {
        val typed = text.trim().toUIntOrNull()
        if (typed == null) text = value.toString() else if (typed != value) onCommit(typed)
    }
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = NzMinTouchTarget),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
    ) {
        Text(label, style = Sillon.type.body, color = colors.tx, modifier = Modifier.weight(1f))
        val shape = RoundedCornerShape(NzRadius.pill)
        // One width for every pill, so the four fields line up as a column
        // (measured: 6 h, 30 and 14 jours were three widths at 360 dp).
        Row(
            modifier = Modifier
                .width(RELEASES_FIELD_WIDTH)
                .heightIn(min = NzMinTouchTarget)
                .background(colors.s1, shape)
                .border(1.dp, colors.ln, shape)
                .padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            BasicTextField(
                value = text,
                onValueChange = { typed -> text = typed.filter(Char::isDigit).take(3) },
                enabled = enabled,
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
                // « OK » only drops the focus: losing it is what sends, so the
                // value goes ONCE (both used to send it — caught by the test).
                keyboardActions = KeyboardActions(onDone = { focus.clearFocus() }),
                textStyle = Sillon.type.body.copy(color = colors.tx, textAlign = TextAlign.End),
                cursorBrush = SolidColor(colors.acText),
                modifier = Modifier
                    .weight(1f)
                    .onFocusChanged { if (!it.isFocused) commit() }
                    .semantics { contentDescription = if (suffix != null) "$label ($suffix)" else label },
            )
            if (suffix != null) Text(suffix, style = Sillon.type.bodySmall, color = colors.dim)
        }
    }
}

/**
 * The Last.fm key (`.arl-row`): hidden as it is typed, « Enregistrer » once
 * something is there. The stored key never comes back from the server — the
 * placeholder says whether one is kept.
 */
@Composable
private fun LastfmKeyField(model: SettingsModel, stored: Boolean, saving: Boolean) {
    val colors = Sillon.colors
    var draft by remember { mutableStateOf("") }
    val placeholder = if (stored) "Clé API Last.fm enregistrée" else "Clé API Last.fm (facultative)"
    fun save() {
        if (model.saveLastfmKey(draft)) draft = ""
    }
    // The field takes the card's width (the placeholder « Clé API Last.fm
    // (facultative) » was cut beside the button at 360 dp); its buttons follow.
    Column(verticalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
        val shape = RoundedCornerShape(NzRadius.pill)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = NzMinTouchTarget)
                .background(colors.s1, shape)
                .border(1.dp, colors.ln, shape)
                .padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BasicTextField(
                value = draft,
                onValueChange = { draft = it.take(64) },
                singleLine = true,
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Password,
                    imeAction = ImeAction.Done,
                    autoCorrectEnabled = false,
                ),
                keyboardActions = KeyboardActions(onDone = { if (draft.isNotBlank()) save() }),
                textStyle = Sillon.type.body.copy(color = colors.tx),
                cursorBrush = SolidColor(colors.acText),
                decorationBox = { inner ->
                    if (draft.isEmpty()) Text(placeholder, style = Sillon.type.body, color = colors.dim, maxLines = 1)
                    inner()
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics { contentDescription = "Clé API Last.fm" },
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
            NzButton(
                text = "Enregistrer",
                onClick = ::save,
                kind = NzButtonKind.Secondary,
                enabled = !saving && draft.isNotBlank(),
            )
            if (stored) {
                NzButton(
                    text = "Oublier la clé",
                    onClick = { model.saveReleases(ReleaseSettingsChange(lastfmKey = "")) },
                    kind = NzButtonKind.Danger,
                    glyph = NzGlyph.Trash,
                    enabled = !saving,
                )
            }
        }
    }
}

/** `.hint.warn`: the cause, with its glyph, in the theme's warning ink. */
@Composable
private fun ReleasesWarning(text: String) {
    val ink = if (Sillon.colors.isDark) RELEASES_WARN else RELEASES_WARN_ON_LIGHT
    Row(horizontalArrangement = Arrangement.spacedBy(7.dp), verticalAlignment = Alignment.Top) {
        Icon(NzGlyph.Alert, size = 15.dp, tint = ink, modifier = Modifier.padding(top = 2.dp))
        Text(text, style = Sillon.type.bodySmall, color = ink)
    }
}

/** Wide enough for « 168 jours » at 1.3× font. */
private val RELEASES_FIELD_WIDTH = 116.dp

/** The sources page's warning inks (`SourcesSections.kt`), 4.5:1 on each theme. */
private val RELEASES_WARN = Color(0xFFFF8A65)
private val RELEASES_WARN_ON_LIGHT = Color(0xFFC2410C)
