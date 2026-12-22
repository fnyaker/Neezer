// :playback — the audio-focus request the service holds (docs/agents/mobile.md,
// "MB3c": one `AudioFocusRequest`, `AUDIOFOCUS_GAIN`; loss → pause; transient →
// pause then resume on gain; can-duck → `set_ducked(true)`).
package fr.neezer.mobile.playback

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.util.Log

/**
 * ONE focus request for the whole app (android.md's "one audio focus request for
 * every player": the old app's crossfade played two), and the decision table
 * lives in [FocusPolicy] so it is a JVM test.
 *
 * The platform's own [AudioFocusRequest] and not `AudioFocusRequestCompat`: the
 * app's `minSdk` is 26 and the compat shim exists for 16+, so it would add a
 * dependency to say exactly the same thing.
 */
class FocusController(
    context: Context,
    private val wasPlaying: () -> Boolean,
    private val apply: (FocusAction) -> Unit,
) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val handler = Handler(Looper.getMainLooper())

    private var request: AudioFocusRequest? = null
    private val state = FocusState()

    /** The sound is down because of the focus, and nothing else since. */
    val pausedForFocus: Boolean get() = state.pausedForFocus

    val held: Boolean get() = request != null

    private val listener = AudioManager.OnAudioFocusChangeListener { change ->
        val event =
            when (change) {
                AudioManager.AUDIOFOCUS_GAIN -> FocusEvent.GAIN
                AudioManager.AUDIOFOCUS_LOSS -> FocusEvent.LOSS
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> FocusEvent.LOSS_TRANSIENT
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> FocusEvent.LOSS_TRANSIENT_CAN_DUCK
                else -> null
            } ?: return@OnAudioFocusChangeListener
        val action = state.on(event, wasPlaying())
        if (event == FocusEvent.LOSS) abandon()
        apply(action)
    }

    /** Each player state: the focus is held while it plays, and through our own pause. */
    fun follow(playing: Boolean) {
        if (state.follow(playing)) abandon()
        if (playing) request() else if (!pausedForFocus) abandon()
    }

    /** Refusals in a row while playing; the retry stops at [RETRIES]. */
    private var refusals = 0

    /**
     * A refused request is asked again while the music plays: Android 15 refuses
     * focus to an app that is neither on top nor in a foreground service, and
     * Media3 takes the foreground only once its notification is up, which can
     * be a moment AFTER the first snapshot says PLAYING. Asked once, a refusal
     * meant the whole session played without focus: a call or another app's
     * music would not pause it (suspected cause of the intermittent v1.6.26
     * `NzMediaServiceTest` focus failure; the test now prints the focus stack).
     */
    private val retry = Runnable {
        if (request == null && wasPlaying()) request()
    }

    /** `false` when the platform refused — the caller plays anyway, and it is asked again. */
    fun request(): Boolean {
        if (request != null) return true
        val attributes =
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
        val built =
            AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attributes)
                // We do the ducking in the engine (`set_ducked`), where the ramp
                // is already measured: the platform's own duck would fight it.
                .setWillPauseWhenDucked(false)
                .setOnAudioFocusChangeListener(listener, handler)
                .build()
        val answer = audio?.requestAudioFocus(built)
        if (answer == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            request = built
            refusals = 0
            handler.removeCallbacks(retry)
            return true
        }
        refusals += 1
        Log.i(TAG, "audio focus refused ($answer, $refusals in a row): playing without it")
        handler.removeCallbacks(retry)
        if (refusals < RETRIES) handler.postDelayed(retry, RETRY_MS)
        return false
    }

    /** Give it back, and forget what the focus did on the way. */
    fun abandon() {
        handler.removeCallbacks(retry)
        refusals = 0
        val ducked = state.ducked
        state.reset()
        if (ducked) apply(FocusAction(play = null, ducked = false, resumeOnGain = false))
        val current = request ?: return
        request = null
        runCatching { audio?.abandonAudioFocusRequest(current) }
    }

    private companion object {
        const val TAG = "NzFocus"

        /** 20 × 500 ms: past the few hundred ms the foreground takes, bounded. */
        const val RETRIES = 20
        const val RETRY_MS = 500L
    }
}
