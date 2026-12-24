package fr.neezer.mobile.bridge

import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import uniffi.nz_ffi.ActionsListener
import uniffi.nz_ffi.NzCore
import uniffi.nz_ffi.subscribeTrackActions
import java.util.concurrent.ConcurrentHashMap

/**
 * The hearts' ONE truth, as the web's `favorites` store (`stores.js`).
 *
 * Before it, each screen held its own copy of « aimé »: a title liked from the
 * player stayed empty in the list behind it, a row liked in a list stayed
 * empty in the player, and the player's own heart never lit at all (reported
 * 2026-12-03: « le bouton like ne se met pas bien à jour »).
 *
 * Three layers, the first that answers wins:
 *  1. the taps of this process ([touch], in the frame of the tap — and the
 *     core's word after each of its announces, so a refusal's rollback lands);
 *  2. the core's starred set (`nz-core`'s `track_liked`: the device's copy of
 *     `/me/favorite-ids`, refreshed once a session exists);
 *  3. the row's own flag (a JVM test, or no copy yet).
 *
 * [version] moves on every change: a heart reads it through [rememberLiked]
 * and recomposes.
 */
object NzLikes {
    private val _version = MutableStateFlow(0L)

    /** Moves on every heart flipped anywhere (and its rollback), and when the set is first known. */
    val version: StateFlow<Long> = _version.asStateFlow()

    private val touched = ConcurrentHashMap<String, Boolean>()

    /**
     * The core's `Screens` handle, built once per core: every heart drawn reads
     * through it, and `screens()` builds a native object per call (one per row
     * per frame on a 4 000-row queue).
     */
    @Volatile
    private var screens: Pair<NzCore, uniffi.nz_ffi.Screens>? = null

    private fun screensOf(core: NzCore): uniffi.nz_ffi.Screens =
        screens?.takeIf { it.first === core }?.second
            ?: core.screens().also { screens = core to it }

    /** The seam a JVM test sets; the app reads the core's set. */
    @Volatile
    var lookup: (String) -> Boolean? = { key ->
        NzBridge.core?.let { core -> runCatching { screensOf(core).trackLiked(key) }.getOrNull() }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** The hearts' word on [key], else [fallback] (the row's own flag). */
    fun liked(key: String, fallback: Boolean): Boolean {
        if (key.isEmpty()) return fallback
        return touched[key] ?: lookup(key) ?: fallback
    }

    /** A heart was tapped: every heart of this title follows in the same frame. */
    fun touch(key: String, on: Boolean) {
        if (key.isEmpty()) return
        touched[key] = on
        changed()
    }

    /**
     * The core says these titles changed (a write, or its rollback): its word wins.
     * It moved them in « Titres favoris » itself (`library/stars.rs`), at no
     * request; only a title it could not show makes that list read again.
     */
    fun announced(keys: List<String>) {
        for (key in keys) lookup(key)?.let { touched[key] = it }
        changed()
        val now = missed()
        if (now != seenMissed) {
            seenMissed = now
            NzLibrary.changed(NzShelf.Favorites)
        }
    }

    /** How many hearts the core could not put in the favourites; the seam a JVM test sets. */
    @Volatile
    var missed: () -> ULong = {
        NzBridge.core?.let { core -> runCatching { screensOf(core).favoritesMissed() }.getOrNull() } ?: 0uL
    }

    @Volatile
    private var seenMissed = 0uL

    /** The core read the starred ids again (a sync ended): its word wins over every tap. */
    fun reread() = announced(touched.keys.toList())

    /** Signed out: no tap of the last account counts. */
    fun forget() {
        touched.clear()
        NzHearts.forget()
        changed()
        NzLibrary.reset()
    }

    private fun changed() {
        _version.value = _version.value + 1
    }

    /** Subscribes to the core's « these rows changed », once. */
    internal fun install() {
        runCatching {
            subscribeTrackActions(object : ActionsListener {
                override fun onRowsChanged(keys: List<String>, version: ULong) = announced(keys)
            })
        }
    }

    /**
     * A session exists: read the starred ids (ONE light request — four arrays,
     * no titles), so a heart drawn before any list opened is right too.
     */
    internal fun refresh(core: NzCore) {
        scope.launch {
            runCatching { core.screens().favoriteIds() }.onSuccess { changed() }
        }
    }
}

/** [NzLikes.liked], re-read whenever any heart changes. */
@Composable
fun rememberLiked(key: String, fallback: Boolean): Boolean {
    val version by NzLikes.version.collectAsState()
    return remember(key, fallback, version) { NzLikes.liked(key, fallback) }
}
