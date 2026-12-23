package fr.neezer.mobile.feature.trackactions

import fr.neezer.mobile.bridge.NzBridge
import fr.neezer.mobile.bridge.NzHearts
import fr.neezer.mobile.bridge.NzWrites
import fr.neezer.mobile.bridge.heart
import fr.neezer.mobile.bridge.said
import fr.neezer.mobile.designsystem.NzToasts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import uniffi.nz_ffi.HeartState

/** Says how a pending heart ended, whatever page is open (`pendinghearts.js`). */
object HeartToasts {
    private const val FAILURE_MS = 8_000L

    /** Once per process. */
    fun install() {
        NzWrites.process.launch { NzHearts.ended.collect(::say) }
    }

    private fun say(end: NzHearts.Ended) {
        val text = heartEndText(end)
        if (end.error == null) {
            NzToasts.show(text)
        } else {
            NzToasts.show(text, "Réessayer", FAILURE_MS) { retry(end) }
        }
    }

    private fun retry(end: NzHearts.Ended) {
        val screens = NzBridge.core?.screens() ?: return
        NzWrites.launch {
            val heart = NzHearts.retry(Dispatchers.IO, end) {
                screens.heart("playlist", end.id, true, end.title)
            } ?: return@launch
            if (heart.state == HeartState.REFUSED) {
                NzToasts.show(heart.said(), "Réessayer", FAILURE_MS) { retry(end) }
            } else {
                NzToasts.show(heart.said())
            }
        }
    }
}

/** The web's words. */
internal fun heartEndText(end: NzHearts.Ended): String {
    val name = if (end.title.isBlank()) "La playlist" else "« ${end.title} »"
    val error = end.error ?: return "$name est dans tes favoris"
    val cause = error.trim().trimEnd('.')
    return "$name n'a pas pu être ajoutée à tes favoris" + (if (cause.isEmpty()) "." else " : $cause.")
}
