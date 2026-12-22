package fr.neezer.mobile.feature.podcasts

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import fr.neezer.mobile.bridge.NzNavigator
import uniffi.nz_ffi.AppLink

/**
 * The full-screen player's « À propos » for an EPISODE — the SPA's
 * `PodcastEpisodePanel` under `MobileNowPlaying.svelte`: the same panel the show
 * page opens (chapters, transcript, description, facts), reached from the
 * player through the door the shell installs (`NowPlayingDoors.episodePanel`),
 * because the player's module cannot depend on this one.
 *
 * It reads the episode's show (its copy first, then ONE request) to find the
 * episode's card, then opens on the chapters. A seek on the episode that plays
 * moves the playhead, never restarts the queue.
 */
@Composable
fun PlayerEpisodePanel(
    episodeId: String,
    channelId: String?,
    nav: NzNavigator,
    onDismiss: () -> Unit,
    service: PodcastService? = remember { AppPodcasts.service() },
    player: PodcastsPlayer = remember { AppPodcasts.player() },
    isAdmin: Boolean = remember { AppPodcasts.isAdmin() },
) {
    val scope = rememberCoroutineScope()
    val model = remember(service, player, scope, isAdmin) {
        service?.let { ShowModel(it, player, scope, admin = isAdmin, watchShow = false) }
    }
    val show = channelId?.takeIf { it.isNotBlank() }
    LaunchedEffect(model, show) { if (show != null) model?.load(show) }
    val state = model?.state?.collectAsState()?.value
    val ready = (state?.loaded ?: 0) > 0
    LaunchedEffect(model, episodeId, ready) {
        if (ready) model?.openRequested(episodeId, transcript = false)
    }
    // The transcript panel's own 10 s poll follows this episode
    // (`TranscriptModel.watch`): a second loop here doubled it (row 33).
    val snapshot by rememberPlayerState(player, active = true)
    val playingThis = snapshot?.current?.key == episodeId
    val position by rememberPosition(player = player, active = playingThis)

    val card = state?.let { s -> s.cards.values.firstOrNull { it.id == episodeId } ?: s.sheetCard }
    EpisodePanelSheet(
        episode = if (state?.sheet == episodeId) card else null,
        service = service,
        chapters = state?.chapters?.get(episodeId),
        chaptersBusy = state?.chapterBusy?.contains(episodeId) == true,
        chaptersFailure = state?.chapterFailure?.get(episodeId),
        markers = state?.markers?.get(episodeId) ?: card?.markers.orEmpty(),
        isCurrent = playingThis,
        positionS = position,
        admin = isAdmin,
        onLoadChapters = { model?.loadChapters(episodeId) },
        onRetryChapters = { model?.loadChapters(episodeId, force = true) },
        onSeek = { seconds ->
            if (playingThis) player.seek(seconds) else model?.playAt(episodeId, seconds)
        },
        onResume = { model?.playAt(episodeId, 0.0) },
        onAddMarker = { seconds -> model?.addMarker(episodeId, seconds) },
        onRemoveMarker = { marker -> model?.removeMarker(marker) },
        onStartTranscript = { model?.startOne(episodeId) },
        onStopTranscript = { model?.stopTranscript(episodeId) },
        onRestartTranscript = { language -> model?.restartTranscript(episodeId, language) },
        onDeleteTranscript = { model?.deleteTranscript(episodeId) },
        onOpenShow = { id ->
            onDismiss()
            nav.go(AppLink.Podcast(id))
        },
        onDismiss = onDismiss,
        startRetryLeft = state?.startRetryLeft ?: 0,
        // Until the show answers, a skeleton; then the cause, never a spinner.
        loading = show != null && state != null && state.sheet != episodeId &&
            state.failure == null && state.message == null,
        absent = state?.failure?.let { "L'émission n'a pas pu se charger : $it" } ?: state?.message,
    )
}
