package fr.neezer.mobile.bridge

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import uniffi.nz_ffi.ResumedListener
import uniffi.nz_ffi.Screens

/** A playlist played from a card, the search or the car went on where it was left. */
object NzResumed {
    data class Resumed(val id: String, val title: String)

    // Told from a Rust thread, so never suspended.
    private val starts = MutableSharedFlow<Resumed>(replay = 0, extraBufferCapacity = 8)

    val started: SharedFlow<Resumed> = starts.asSharedFlow()

    fun install(screens: Screens) = screens.subscribeResumed(object : ResumedListener {
        override fun onResumed(id: String, title: String) {
            starts.tryEmit(Resumed(id, title))
        }
    })
}
