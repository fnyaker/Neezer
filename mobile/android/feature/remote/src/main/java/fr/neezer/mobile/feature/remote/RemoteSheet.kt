package fr.neezer.mobile.feature.remote

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import fr.neezer.mobile.designsystem.Icon
import fr.neezer.mobile.designsystem.NzButton
import fr.neezer.mobile.designsystem.NzButtonKind
import fr.neezer.mobile.designsystem.NzGlyph
import fr.neezer.mobile.designsystem.NzIconButton
import fr.neezer.mobile.designsystem.NzMinTouchTarget
import fr.neezer.mobile.designsystem.NzNameKeyboard
import fr.neezer.mobile.designsystem.NzRadius
import fr.neezer.mobile.designsystem.NzSheet
import fr.neezer.mobile.designsystem.NzSpacing
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.designsystem.nzKeyboardActions
import uniffi.nz_ffi.RemoteDuration
import uniffi.nz_ffi.RemoteLevel

/**
 * Contrôle à distance, the owner's sheet (lot MB19): make a link that lets
 * somebody drive THIS player, hand it over, see who is on which link, cut any of
 * them — and, while this phone drives another player, the banner and the way out.
 *
 * `webapp/src/components/RemoteSheet.svelte` and `RemoteHostChip.svelte`, ported:
 * the same four levels with the same words (the core's, from `nz-remote`), the
 * same durations, the same two-step « Tout couper », the same live line per link.
 The SPA's phone layout (under 640 px) is the one drawn: levels in one column,
 * the durations as a segmented control, full-width « Créer le lien », the end row
 * stacked. One difference, deliberate: **no QR code** — the phone shares the link
 * through the system sheet (the SPA's other half of the same button), and a QR is
 * a library this lot may not add. A level is its name and glyph (the SPA dropped
 * the blurbs in #471); TalkBack still reads the blurb with the name.
 */
@Composable
fun RemoteSheet(
    visible: Boolean,
    model: RemoteModel,
    onDismiss: () -> Unit,
    onShare: (String) -> Unit,
    onCopy: (String) -> Unit,
    modifier: Modifier = Modifier,
    selfName: String = "Android",
) {
    val state by model.state.collectAsState()
    NzSheet(visible = visible, onDismiss = onDismiss, modifier = modifier) {
        // The SPA's sheet is `min(600px, 100%)`: on a tablet the pane keeps its
        // reading column instead of stretching a 600 dp row across the screen.
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.TopCenter) {
        Column(
            modifier = Modifier
                .widthIn(max = 600.dp)
                .fillMaxWidth()
                .heightIn(max = 560.dp)
                .verticalScroll(rememberScrollState()),
            // `.sheet { gap: 20px }`.
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            SheetHeader(live = state.status?.controllers?.size ?: 0, onClose = onDismiss)
            if (state.status?.driven == true) {
                HostChip(status = state.status!!, onCut = { model.cutAll() })
            }
            val invite = state.invite
            if (invite != null) {
                InviteCard(
                    row = invite,
                    onShare = { onShare(model.inviteText(invite)) },
                    onCopy = { onCopy(invite.url) },
                    onDone = { model.dismissInvite() },
                )
            } else {
                NewLinkSection(model = model, state = state)
            }
            LinksSection(model = model, state = state)
            EndRow(
                selfName = selfName,
                cuttable = state.links.isNotEmpty(),
                armed = state.armedCut,
                onCutAll = { model.cutAll() },
            )
        }
        }
    }
}

/**
 * `footer.endrow` under 640 px: `column-reverse`, stretched — « Tout couper » on
 * top at full width, « Ce lecteur : … » centred under it. Armed, the button says
 * what the second tap does, in the danger ink (`.danger.armed`).
 */
@Composable
private fun EndRow(selfName: String, cuttable: Boolean, armed: Boolean, onCutAll: () -> Unit) {
    val colors = Sillon.colors
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (cuttable) {
            NzButton(
                text = if (armed) "Confirmer : tout le monde est déconnecté" else "Tout couper",
                kind = if (armed) NzButtonKind.Danger else NzButtonKind.Secondary,
                glyph = NzGlyph.LogOut,
                onClick = onCutAll,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(NzGlyph.Monitor, size = 14.dp, tint = colors.dim)
            Text(
                text = "Ce lecteur : $selfName",
                style = Sillon.type.bodySmall.copy(fontSize = 12.8.sp, lineHeight = 17.sp),
                color = colors.dim,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** `.sheet h3`: 0.78rem, 700, 0.06em, uppercase, dim, 12 px under it. */
@Composable
private fun SectionHeading(text: String) {
    Text(
        text = text.uppercase(),
        style = Sillon.type.bodySmall.copy(
            fontSize = 12.5.sp,
            lineHeight = 16.sp,
            fontWeight = FontWeight.W700,
            letterSpacing = 0.06.em,
        ),
        color = Sillon.colors.dim,
        modifier = Modifier.padding(bottom = 12.dp).semantics { heading() },
    )
}

/** `.rl`: the small row label of « Durée » and « Pour », 0.85rem 600. */
@Composable
private fun RowLabel(text: String) {
    Text(
        text = text,
        style = Sillon.type.bodySmall.copy(fontSize = 13.6.sp, lineHeight = 18.sp, fontWeight = FontWeight.W600),
        color = Sillon.colors.dim,
    )
}

@Composable
private fun SheetHeader(live: Int, onClose: () -> Unit) {
    val colors = Sillon.colors
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            modifier = Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            val badge = RoundedCornerShape(14.dp)
            Box(
                modifier = Modifier
                    .size(44.dp)
                    .background(if (live > 0) colors.ac else colors.s1, badge)
                    .then(if (live > 0) Modifier else Modifier.border(1.dp, colors.ln, badge)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(NzGlyph.Remote, size = 20.dp, tint = if (live > 0) colors.onac else colors.tx)
            }
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    "Contrôle à distance",
                    style = Sillon.type.title.copy(
                        fontSize = 18.4.sp,
                        lineHeight = 21.2.sp,
                        fontWeight = FontWeight.W800,
                        letterSpacing = (-0.01).em,
                    ),
                    color = colors.tx,
                    modifier = Modifier.semantics { heading() },
                )
                if (live > 0) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                        Box(Modifier.size(8.dp).background(colors.ac, CircleShape))
                        Text(
                            text = if (live == 1) "1 appareil pilote ce lecteur" else "$live appareils pilotent ce lecteur",
                            style = Sillon.type.bodySmall.copy(fontSize = 13.8.sp),
                            color = colors.dim,
                        )
                    }
                }
            }
        }
        NzIconButton(glyph = NzGlyph.Close, contentDescription = "Fermer", onClick = onClose, tint = colors.dim)
    }
}

/**
 * « Contrôlé par Léa · Couper » — the owner's chip, always within reach: one tap
 * takes the player back. `RemoteHostChip.svelte`, without the fixed overlay (on
 * the phone the sheet lives in a dialog and the player bar is MB11's).
 */
@Composable
fun HostChip(
    status: RemoteStatusFi,
    onCut: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = Sillon.colors
    // One of the account's own devices: nothing was lent, so nothing is cut.
    val own = status.controllers.isNotEmpty() && status.controllers.all { it.own }
    val act = if (own) "Reprendre" else "Couper"
    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(colors.s2, RoundedCornerShape(NzRadius.pill))
            .padding(horizontal = NzSpacing.m, vertical = NzSpacing.s)
            .semantics { contentDescription = "Contrôlé par ${status.who}, $act" },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
    ) {
        Icon(NzGlyph.Remote, size = 16.dp, tint = colors.ac)
        Column(Modifier.weight(1f)) {
            Text(
                text = if (status.who.isBlank()) "Contrôlé par 1 appareil" else status.who,
                style = Sillon.type.label,
                color = colors.tx,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val level = status.hostLevel
            if (!level.isNullOrBlank()) {
                Text(level, style = Sillon.type.bodySmall, color = colors.dim)
            }
        }
        NzButton(
            text = act,
            kind = NzButtonKind.Ghost,
            glyph = if (own) NzGlyph.Check else NzGlyph.Close,
            onClick = onCut,
        )
    }
}

/**
 * `.invite` on a phone: one centred column (the SPA's QR sits on top; the phone
 * hands the link through the system sheet instead), the level in the accent, the
 * expiry, the link on ONE line with its copy glyph (the copy carries the whole
 * URL), then « Partager » and « Terminé » sharing the width.
 */
@Composable
private fun InviteCard(
    row: RemoteLinkRow,
    onShare: () -> Unit,
    onCopy: () -> Unit,
    onDone: () -> Unit,
) {
    val colors = Sillon.colors
    val card = RoundedCornerShape(16.dp)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.s1, card)
            .border(1.dp, colors.ln, card)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(9.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
            Icon(levelGlyph(row.level), size = 15.dp, tint = colors.acText)
            Text(
                row.title,
                style = Sillon.type.label.copy(fontSize = 14.7.sp, fontWeight = FontWeight.W700),
                color = colors.acText,
                textAlign = TextAlign.Center,
            )
        }
        Text(
            "${row.expiry}.",
            style = Sillon.type.bodySmall.copy(fontSize = 12.8.sp, lineHeight = 17.sp),
            color = colors.dim,
        )
        val field = RoundedCornerShape(10.dp)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = NzMinTouchTarget)
                .clip(field)
                .background(colors.bg, field)
                .border(1.dp, colors.ln, field)
                .clickable(role = Role.Button, onClickLabel = "Copier le lien", onClick = onCopy)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = row.url.removePrefix("https://").removePrefix("http://"),
                style = Sillon.type.mono.copy(fontSize = 12.5.sp),
                color = colors.tx,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Icon(NzGlyph.Copy, size = 16.dp, tint = colors.tx)
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            NzButton(text = "Partager", glyph = NzGlyph.Share, onClick = onShare, modifier = Modifier.weight(1f))
            NzButton(
                text = "Terminé",
                kind = NzButtonKind.Secondary,
                glyph = NzGlyph.Check,
                onClick = onDone,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun NewLinkSection(model: RemoteModel, state: RemoteModel.State) {
    Column {
        SectionHeading("Nouveau lien")
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            // `.levels`: two columns, one under 640 px.
            val wide = maxWidth >= 600.dp
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                state.levels.chunked(if (wide) 2 else 1).forEach { group ->
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        group.forEach { level ->
                            LevelCard(
                                level = level,
                                selected = state.level == level.id,
                                modifier = Modifier.weight(1f),
                            ) { model.setLevel(level.id) }
                        }
                        if (wide && group.size == 1) Spacer(Modifier.weight(1f))
                    }
                }
            }
        }
        // `.row` under 640 px: the label over its control, 8 px apart, 14 px under the levels.
        Column(Modifier.padding(top = 14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            RowLabel("Durée")
            DurationSegments(
                durations = state.durations,
                selected = state.duration,
                onSelect = model::setDuration,
            )
        }
        Column(Modifier.padding(top = 14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            RowLabel("Pour")
            NzLabelField(
                value = state.label,
                onValueChange = model::setLabel,
                placeholder = "Prénom (facultatif)",
                onDone = { if (!state.creating) model.create() },
            )
        }
        NzButton(
            text = if (state.creating) "Création…" else "Créer le lien",
            glyph = NzGlyph.Link,
            enabled = !state.creating,
            onClick = model::create,
            modifier = Modifier.padding(top = 16.dp).fillMaxWidth(),
        )
    }
}

/**
 * `.seg`: the durations as one segmented control — four equal cells in a 3 px
 * well, the chosen one lifted onto the hover surface — not four loose chips.
 */
@Composable
private fun DurationSegments(
    durations: List<RemoteDuration>,
    selected: String,
    onSelect: (String) -> Unit,
) {
    val colors = Sillon.colors
    val well = RoundedCornerShape(12.dp)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.bg, well)
            .border(1.dp, colors.ln, well)
            .padding(3.dp)
            .selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        durations.forEach { duration ->
            val on = duration.id == selected
            val cell = RoundedCornerShape(9.dp)
            Box(
                modifier = Modifier
                    .weight(1f)
                    .heightIn(min = 42.dp)
                    .clip(cell)
                    .background(if (on) colors.s2 else Color.Transparent, cell)
                    .selectable(selected = on, role = Role.RadioButton) { onSelect(duration.id) },
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    duration.label,
                    style = Sillon.type.label.copy(fontSize = 12.5.sp, fontWeight = FontWeight.W600),
                    color = if (on) colors.tx else colors.dim,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
    }
}

/**
 * `.level`: a card on the card surface with its glyph in a 34 dp tile. Chosen,
 * it keeps its surface — an accent border, a faint accent wash and the filled
 * tick at its end — instead of turning into a solid accent slab.
 */
@Composable
private fun LevelCard(
    level: RemoteLevel,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val colors = Sillon.colors
    val shape = RoundedCornerShape(14.dp)
    Box(
        modifier = modifier
            .clip(shape)
            .background(colors.s1, shape)
            .then(if (selected) Modifier.background(colors.ac.copy(alpha = 0.08f), shape) else Modifier)
            .border(if (selected) 1.5.dp else 1.dp, if (selected) colors.ac else colors.ln, shape)
            .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
            .semantics { contentDescription = "${level.label} : ${level.blurb}" },
    ) {
        Row(
            modifier = Modifier.padding(start = 12.dp, end = 30.dp, top = 14.dp, bottom = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                Modifier.size(34.dp).background(colors.bg, RoundedCornerShape(10.dp)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(levelGlyph(level.id), size = 18.dp, tint = if (selected) colors.acText else colors.dim)
            }
            Text(
                level.label,
                style = Sillon.type.label.copy(fontSize = 14.9.sp, fontWeight = FontWeight.W700),
                color = colors.tx,
            )
        }
        Box(
            modifier = Modifier
                .align(Alignment.CenterEnd)
                .padding(end = 14.dp)
                .size(18.dp)
                .background(if (selected) colors.ac else Color.Transparent, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            if (selected) Icon(NzGlyph.Check, size = 14.dp, tint = colors.onac)
        }
    }
}

/** `mode.js#LEVEL_INFO[l].icon`, the three glyphs the SPA uses. */
fun levelGlyph(level: String): NzGlyph = when (level) {
    "read" -> NzGlyph.Eye
    "full" -> NzGlyph.Sliders
    "admin" -> NzGlyph.Shield
    else -> NzGlyph.Queue
}

@Composable
private fun LinksSection(model: RemoteModel, state: RemoteModel.State) {
    val colors = Sillon.colors
    val empty = Sillon.type.bodySmall.copy(fontSize = 14.1.sp, lineHeight = 20.4.sp)
    Column {
        SectionHeading("Liens actifs")
        val failure = state.failure
        when {
            failure != null -> LoadFailed(cause = failure.cause, onRetry = failure.retry)
            !state.linksLoaded && state.links.isEmpty() -> Text("Lecture des liens…", style = empty, color = colors.dim)
            state.links.isEmpty() -> Text("Aucun lien sur ce lecteur.", style = empty, color = colors.dim)
            else -> Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                if (state.linksStale) {
                    Text("Hors ligne · version mémorisée", style = empty, color = colors.dim)
                }
                state.links.forEach { row ->
                    LinkRowItem(row = row, onCut = { model.cut(row.id) }, onShare = { model.showInvite(row) })
                }
            }
        }
    }
}

/**
 * One `li`: the level's glyph in a 36 dp tile (the accent while somebody is on
 * it), the name over « niveau · expiry · connecté », then the two bordered 40 dp
 * squares — the invite again, and « Couper ».
 */
@Composable
private fun LinkRowItem(row: RemoteLinkRow, onCut: () -> Unit, onShare: () -> Unit) {
    val colors = Sillon.colors
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = NzMinTouchTarget)
            .padding(horizontal = 4.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        val tile = RoundedCornerShape(11.dp)
        Box(
            modifier = Modifier
                .size(36.dp)
                .background(if (row.live) colors.ac else colors.s1, tile)
                .then(if (row.live) Modifier else Modifier.border(1.dp, colors.ln, tile)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(levelGlyph(row.level), size = 16.dp, tint = if (row.live) colors.onac else colors.dim)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = row.label.ifBlank { row.levelLabel },
                style = Sillon.type.rowTitle,
                color = colors.tx,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val second = buildAnnotatedString {
                if (row.label.isNotBlank()) append(row.levelLabel + " · ")
                append(row.expiry)
                if (row.controllers > 0) {
                    append(" · ")
                    withStyle(SpanStyle(color = colors.acText, fontWeight = FontWeight.W700)) {
                        append(if (row.controllers == 1) "connecté" else "${row.controllers} connectés")
                    }
                }
            }
            Text(
                second,
                style = Sillon.type.bodySmall.copy(fontSize = 12.5.sp, lineHeight = 16.sp),
                color = colors.dim,
                // Two lines, not the SPA's one: at 360 dp one line cut « connecté »,
                // the one word on this row that says somebody is on the link.
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        MiniSquare(NzGlyph.Share, "Afficher le lien", onShare)
        MiniSquare(NzGlyph.Close, "Couper ce lien", onCut)
    }
}

/**
 * `.mini`: a bordered 40 dp square with 12 dp corners — drawn at the SPA's size,
 * touched on the 48 dp target around it.
 */
@Composable
private fun MiniSquare(glyph: NzGlyph, label: String, onClick: () -> Unit) {
    val colors = Sillon.colors
    val shape = RoundedCornerShape(12.dp)
    Box(
        modifier = Modifier
            .size(NzMinTouchTarget)
            .clickable(role = Role.Button, onClickLabel = label, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.size(40.dp).border(1.dp, colors.ln, shape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(glyph, size = 16.dp, tint = colors.dim)
        }
    }
}

/** `input[type=text]`: the page's ground, a hairline, 12 dp corners. */
@Composable
internal fun NzLabelField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    onDone: () -> Unit,
    description: String = "Pour, le nom du lien (facultatif)",
) {
    val colors = Sillon.colors
    val shape = RoundedCornerShape(12.dp)
    var focused by remember { mutableStateOf(false) }
    val text = Sillon.type.body.copy(fontSize = 14.4.sp)
    BasicTextField(
        value = value,
        onValueChange = { onValueChange(it.take(40)) },
        singleLine = true,
        textStyle = text.copy(color = colors.tx),
        cursorBrush = SolidColor(colors.ac),
        keyboardOptions = NzNameKeyboard,
        keyboardActions = nzKeyboardActions(onDone),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = NzMinTouchTarget)
            .background(colors.bg, shape)
            .border(1.dp, if (focused) colors.ac else colors.ln, shape)
            .onFocusChanged { focused = it.isFocused }
            // A field whose only label is a placeholder is a field TalkBack reads
            // as "modifiable" and nothing more.
            .semantics { contentDescription = description },
        decorationBox = { inner ->
            Box(
                modifier = Modifier.padding(horizontal = 12.dp).heightIn(min = NzMinTouchTarget),
                contentAlignment = Alignment.CenterStart,
            ) {
                if (value.isEmpty()) {
                    Text(placeholder, style = text, color = colors.dim, maxLines = 1)
                }
                inner()
            }
        },
    )
}

/**
 * `LoadFailed.svelte`, ported: the cause and « Réessayer », never a spinner past
 * the first failure (rule 3).
 */
@Composable
fun LoadFailed(cause: String, onRetry: () -> Unit, modifier: Modifier = Modifier) {
    val colors = Sillon.colors
    Column(
        modifier = modifier.fillMaxWidth().padding(vertical = NzSpacing.s),
        verticalArrangement = Arrangement.spacedBy(NzSpacing.xs),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(NzSpacing.xs)) {
            Icon(NzGlyph.Alert, size = 16.dp, tint = colors.dim)
            Text(cause, style = Sillon.type.bodySmall, color = colors.dim)
        }
        NzButton(text = "Réessayer", kind = NzButtonKind.Secondary, glyph = NzGlyph.Refresh, onClick = onRetry)
    }
}
