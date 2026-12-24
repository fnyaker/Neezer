package fr.neezer.mobile.feature.settings

import fr.neezer.mobile.designsystem.NzArt
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import fr.neezer.mobile.bridge.NzErrors
import fr.neezer.mobile.bridge.pollBeat
import fr.neezer.mobile.designsystem.CoverImage
import fr.neezer.mobile.designsystem.Icon
import fr.neezer.mobile.designsystem.NzButton
import fr.neezer.mobile.designsystem.NzButtonKind
import fr.neezer.mobile.designsystem.NzGlyph
import fr.neezer.mobile.designsystem.NzIconButton
import fr.neezer.mobile.designsystem.NzRadius
import fr.neezer.mobile.designsystem.NzSearchKeyboard
import fr.neezer.mobile.designsystem.NzSegmented
import fr.neezer.mobile.designsystem.NzSheetWindow
import fr.neezer.mobile.designsystem.NzSpacing
import fr.neezer.mobile.designsystem.Sillon
import fr.neezer.mobile.designsystem.nzKeyboardActions
import fr.neezer.mobile.designsystem.nzItems
import java.text.Normalizer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import uniffi.nz_ffi.AccountData
import uniffi.nz_ffi.AccountItemData

/** `AccountPicker.svelte#TABS`, in its order. */
internal val PICK_TABS = linkedMapOf("artists" to "Artistes", "albums" to "Albums", "playlists" to "Playlists")

/**
 * « Choisir ce qui est importé » (`AccountPicker.svelte`): an account's followed
 * artists, albums and playlists, ticked or unticked one by one. Unticked: never
 * imported again. The server answers its last listing at once and lists again on
 * ONE worker behind (`refreshing`): the sheet reads again every 1.5 s while that
 * holds, 20 times at most, and never once it is closed. A tick shows at once and
 * is put back, with the server's cause, when it is refused; « Tout cocher » is ONE
 * request whatever the number of items.
 */
class AccountPickerModel(
    private val account: AccountData,
    private val service: SettingsService,
    parent: CoroutineScope,
    private val io: CoroutineDispatcher,
    private val toast: (String) -> Unit,
    /** A tick and its request outlive the sheet: closing it must not take them back. */
    private val writes: CoroutineScope = parent,
) {
    /** One kind's listing and its states (rule 3). */
    data class Listing(
        val items: List<AccountItemData>? = null,
        val error: String? = null,
        val notice: String? = null,
        val refreshing: Boolean = false,
    )

    data class State(
        val kinds: List<String>,
        val kind: String,
        val lists: Map<String, Listing> = emptyMap(),
        val loading: Boolean = false,
        val query: String = "",
        /** The refs whose change is in flight. */
        val pending: Set<String> = emptySet(),
    ) {
        val listing: Listing get() = lists[kind] ?: Listing()
        val all: List<AccountItemData> get() = listing.items.orEmpty()
        val shown: List<AccountItemData>
            get() {
                val needle = fold(query.trim())
                return if (needle.isEmpty()) all else all.filter { fold(it.title).contains(needle) }
            }
        val onCount: Int get() = all.count { it.on }
    }

    private val job = SupervisorJob(parent.coroutineContext[Job])
    private val scope = CoroutineScope(parent.coroutineContext + job)
    private val polling = mutableSetOf<String>()

    var state by mutableStateOf(
        account.pickable.filter { it in PICK_TABS }.ifEmpty { listOf("artists") }.let { State(kinds = it, kind = it.first()) },
    )
        private set

    /** Where the person's eye goes: the account's name, and whose it is. */
    val from: String = if (account.server) {
        "${account.name} · compte du serveur"
    } else {
        account.name + (account.label?.let { " · $it" } ?: "")
    }

    fun start() = fetch(state.kind)

    fun pick(kind: String) {
        if (kind !in state.kinds) return
        state = state.copy(kind = kind, query = "")
        val listing = state.lists[kind]
        if (listing?.items == null && listing?.error == null) fetch(kind)
    }

    fun filter(query: String) {
        state = state.copy(query = query)
    }

    /** « Réessayer »: a new listing, not the one held. */
    fun retry() = fetch(state.kind, fresh = true)

    fun toggle(item: AccountItemData) = change(listOf(item), !item.on)

    /** « Tout cocher » is no change of mind about an artist one dislikes: only its own row, ticked, follows it. */
    fun setAll(on: Boolean) = change(if (on) state.shown.filterNot { it.disliked } else state.shown, on)

    /** The sheet went away: no read after it. */
    fun close() = job.cancel()

    private fun fetch(kind: String, fresh: Boolean = false, tries: Int = 0) {
        state = state.copy(loading = true, lists = state.lists + (kind to (state.lists[kind] ?: Listing()).copy(error = null)))
        scope.launch {
            val answer = try {
                Result.success(withContext(io) { service.accountItems(account.id, kind, fresh) })
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }
            answer.onSuccess { got ->
                val notice = got.notice.orEmpty()
                state = state.copy(
                    loading = false,
                    lists = state.lists + (
                        kind to Listing(
                            items = got.items,
                            error = if (notice.isNotEmpty() && got.items.isEmpty()) notice else null,
                            notice = notice.ifEmpty { null },
                            refreshing = got.refreshing,
                        )
                        ),
                )
                if (got.refreshing && tries < MAX_POLLS && polling.add(kind)) {
                    scope.launch {
                        pollBeat(POLL_MS)
                        polling.remove(kind)
                        fetch(kind, false, tries + 1)
                    }
                }
            }.onFailure { e ->
                val cause = NzErrors.text(e).ifBlank { "Impossible de lire ce compte." }
                state = state.copy(
                    loading = false,
                    lists = state.lists + (kind to (state.lists[kind] ?: Listing()).copy(error = cause)),
                )
            }
        }
    }

    private fun change(items: List<AccountItemData>, on: Boolean) {
        val kind = state.kind
        val moving = items.filter { it.on != on && it.reference !in state.pending }
        if (moving.isEmpty()) return
        val refs = moving.map { it.reference }.toSet()
        val before = moving.associateBy { it.reference }
        edit(kind) { item ->
            if (item.reference in refs) item.copy(on = on, inLibrary = on && item.inLibrary, disliked = !on && item.disliked) else item
        }
        state = state.copy(pending = state.pending + refs)
        writes.launch {
            try {
                val imported = withContext(io) { service.setAccountItems(account.id, kind, refs.toList(), on) }
                if (on && imported) edit(kind) { if (it.reference in refs) it.copy(inLibrary = true) else it }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                edit(kind) { before[it.reference] ?: it }
                toast(NzErrors.text(e).ifBlank { "Échec" })
            } finally {
                state = state.copy(pending = state.pending - refs)
            }
        }
    }

    private fun edit(kind: String, transform: (AccountItemData) -> AccountItemData) {
        val listing = state.lists[kind] ?: return
        val items = listing.items ?: return
        state = state.copy(lists = state.lists + (kind to listing.copy(items = items.map(transform))))
    }

    companion object {
        /** `AccountPicker.svelte`: 1.5 s between reads, 20 reads at most. */
        const val POLL_MS = 1_500L
        const val MAX_POLLS = 20

        /** Accents and case do not matter to « Filtrer » (`fold`). */
        fun fold(text: String): String =
            Normalizer.normalize(text, Normalizer.Form.NFD).replace(Regex("\\p{Mn}+"), "").lowercase()
    }
}

/** The sheet. Opened from a scrolled page, so in a window of its own. */
@Composable
internal fun AccountPickerSheet(model: AccountPickerModel, onDismiss: () -> Unit) {
    val colors = Sillon.colors
    val state = model.state
    DisposableEffect(model) {
        model.start()
        onDispose { model.close() }
    }
    NzSheetWindow(visible = true, onDismiss = onDismiss) {
        Row(verticalAlignment = Alignment.Top, horizontalArrangement = Arrangement.spacedBy(NzSpacing.m)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(NzSpacing.xxs)) {
                Text("Choisir ce qui est importé", style = Sillon.type.titleSmall, color = colors.tx)
                Text(
                    model.from,
                    style = Sillon.type.bodySmall,
                    color = colors.dim,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            NzIconButton(glyph = NzGlyph.Close, contentDescription = "Fermer", onClick = onDismiss)
        }
        if (state.kinds.size > 1) {
            NzSegmented(
                options = state.kinds.map { PICK_TABS.getValue(it) },
                selectedIndex = state.kinds.indexOf(state.kind),
                onSelect = { model.pick(state.kinds[it]) },
                modifier = Modifier.fillMaxWidth(),
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(NzSpacing.m)) {
            FilterField(value = state.query, onValueChange = model::filter, modifier = Modifier.weight(1f))
            if (state.all.isNotEmpty()) {
                Text("${state.onCount} / ${state.all.size}", style = Sillon.type.labelMono, color = colors.dim)
            }
        }
        val listing = state.listing
        val hint: String? = when {
            listing.error != null -> listing.error
            listing.items == null -> if (state.loading) "Lecture du compte…" else ""
            listing.refreshing && state.all.isEmpty() -> "Lecture du compte…"
            state.all.isEmpty() -> "Rien dans ce compte."
            state.shown.isEmpty() -> "Aucun résultat."
            else -> null
        }
        if (hint != null) {
            Column(
                modifier = Modifier.fillMaxWidth().heightIn(min = 160.dp).padding(vertical = NzSpacing.l),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(NzSpacing.m),
            ) {
                Text(hint, style = Sillon.type.bodySmall, color = colors.dim)
                if (listing.error != null) {
                    NzButton(text = "Réessayer", onClick = model::retry, kind = NzButtonKind.Secondary)
                }
            }
        } else {
            listing.notice?.let { Text(it, style = Sillon.type.bodySmall, color = colors.dim) }
            LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false)) {
                nzItems(state.shown, key = { it.reference }) { item ->
                    PickRow(
                        item = item,
                        kind = state.kind,
                        enabled = item.reference !in state.pending,
                        onToggle = { model.toggle(item) },
                    )
                }
            }
        }
        if (state.shown.size > 1) {
            Row(horizontalArrangement = Arrangement.spacedBy(NzSpacing.s)) {
                NzButton(text = "Tout cocher", onClick = { model.setAll(true) }, kind = NzButtonKind.Secondary)
                NzButton(text = "Tout décocher", onClick = { model.setAll(false) }, kind = NzButtonKind.Ghost)
            }
        }
    }
}

/** One item: the sleeve (round for an artist), its name and detail, the box. */
@Composable
private fun PickRow(item: AccountItemData, kind: String, enabled: Boolean, onToggle: () -> Unit) {
    val colors = Sillon.colors
    val round = kind == "artists"
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 60.dp)
            .clip(RoundedCornerShape(NzRadius.field))
            .toggleable(value = item.on, enabled = enabled, role = Role.Switch, onValueChange = { onToggle() })
            .padding(horizontal = NzSpacing.xs, vertical = NzSpacing.xs),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.m),
    ) {
        Box(Modifier.alpha(if (item.on) 1f else 0.45f)) {
            CoverImage(
                url = item.cover,
                sizeDp = 44.dp,
                shape = if (round) CircleShape else RoundedCornerShape(NzRadius.cover),
                seed = item.reference,
                art = when (kind) {
                    "artists" -> NzArt.Artist
                    "albums" -> NzArt.Album
                    else -> NzArt.Playlist
                },
            )
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                item.title,
                style = Sillon.type.body,
                color = if (item.on) colors.tx else colors.dim,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val detail = if (item.disliked) "Tu n'aimes pas" else item.detail
            if (item.inLibrary || detail != null) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(NzSpacing.xxs)) {
                    if (item.inLibrary) {
                        Icon(NzGlyph.Check, size = 12.dp, tint = colors.acText)
                        Text("Dans ta bibliothèque", style = Sillon.type.bodySmall, color = colors.acText, maxLines = 1)
                    }
                    if (detail != null) {
                        Text(
                            if (item.inLibrary) "· $detail" else detail,
                            style = Sillon.type.bodySmall,
                            color = colors.dim,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
        Box(
            Modifier
                .size(22.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(if (item.on) colors.ac else Color.Transparent)
                .border(1.5.dp, if (item.on) colors.ac else colors.ln, RoundedCornerShape(6.dp)),
            contentAlignment = Alignment.Center,
        ) {
            if (item.on) Icon(NzGlyph.Check, size = 14.dp, tint = colors.onac)
        }
    }
}

/** « Filtrer »: the pill of the library's own field, without its clear button. */
@Composable
private fun FilterField(value: String, onValueChange: (String) -> Unit, modifier: Modifier = Modifier) {
    val colors = Sillon.colors
    Row(
        modifier = modifier
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(NzRadius.pill))
            .background(colors.s1)
            .border(1.dp, colors.ln, RoundedCornerShape(NzRadius.pill))
            .padding(horizontal = NzSpacing.m),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(NzSpacing.s),
    ) {
        Icon(glyph = NzGlyph.Search, size = 16.dp, tint = colors.dim)
        Box(Modifier.weight(1f)) {
            if (value.isEmpty()) Text("Filtrer", style = Sillon.type.bodySmall, color = colors.dim, maxLines = 1)
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                singleLine = true,
                textStyle = Sillon.type.body.copy(color = colors.tx),
                cursorBrush = SolidColor(colors.acText),
                keyboardOptions = NzSearchKeyboard,
                keyboardActions = nzKeyboardActions(),
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics { contentDescription = "Filtrer la liste" },
            )
        }
    }
}
