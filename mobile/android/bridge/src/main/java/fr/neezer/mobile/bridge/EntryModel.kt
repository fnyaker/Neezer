package fr.neezer.mobile.bridge

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel

/**
 * A page's model, kept as long as its place in the back stack: « Retour » finds
 * the page as it was left, with no request and no skeleton. Kept in a `remember`,
 * it died with the composition, and the page came back at its top.
 *
 * Only the last [NzEntryModels.KEPT] pages keep theirs: a chain of fifty artists
 * would hold fifty of them. An older page rebuilds its model and reads its copy on
 * the device; its tab and its place are saved by the screen (`rememberSaveable`).
 *
 * @param core what the model was built on: another one builds another model.
 */
@Composable
fun <T : Any> rememberEntryModel(core: Any?, build: (scope: CoroutineScope) -> T?): T? {
    val owner = LocalViewModelStoreOwner.current
    if (owner == null) {
        val scope = rememberCoroutineScope()
        return remember(core, scope) { build(scope) }
    }
    val holder = viewModel(viewModelStoreOwner = owner, key = "nz-entry-model") { NzEntryModel() }
    return remember(holder, core) { holder.model(core, build) }
}

/** One back stack entry's model and its scope. */
class NzEntryModel : ViewModel() {
    private var core: Any? = null
    private var model: Any? = null
    private var scope: CoroutineScope? = null

    /** A model is in memory. */
    val held: Boolean get() = model != null

    @Suppress("UNCHECKED_CAST")
    fun <T : Any> model(core: Any?, build: (scope: CoroutineScope) -> T?): T? {
        if (model == null || this.core !== core) {
            drop()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
            this.scope = scope
            this.core = core
            model = build(scope)
        }
        if (held) NzEntryModels.touch(this)
        return model as T?
    }

    internal fun drop() {
        scope?.cancel()
        scope = null
        model = null
        core = null
    }

    override fun onCleared() {
        NzEntryModels.forget(this)
        drop()
    }
}

/** The pages whose model is kept, the last shown at the end. Main thread only. */
internal object NzEntryModels {
    /** Two are on screen during a transition; the rest is how far « Retour » is instant. */
    const val KEPT = 8

    private val recent = LinkedHashSet<NzEntryModel>()

    fun touch(holder: NzEntryModel) {
        recent -= holder
        recent += holder
        while (recent.size > KEPT) recent.first().let {
            recent -= it
            it.drop()
        }
    }

    fun forget(holder: NzEntryModel) {
        recent -= holder
    }
}
