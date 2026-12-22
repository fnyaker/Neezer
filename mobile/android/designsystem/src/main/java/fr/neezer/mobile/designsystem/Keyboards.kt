package fr.neezer.mobile.designsystem

import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType

/** A field that filters while the person types: the keyboard's key is the magnifier. */
val NzSearchKeyboard = KeyboardOptions(imeAction = ImeAction.Search)

/** The name of something one makes (a playlist, a folder): a capital first, then « Terminé ». */
val NzNameKeyboard = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Done)

/** A code pasted or typed exactly (a client id): no capital, no correction. */
val NzCodeKeyboard = KeyboardOptions(
    capitalization = KeyboardCapitalization.None,
    autoCorrectEnabled = false,
    imeAction = ImeAction.Done,
)

/** An account's secret (an ARL): the password keyboard neither learns nor suggests it. */
val NzSecretKeyboard = NzCodeKeyboard.copy(keyboardType = KeyboardType.Password)

/**
 * What the keyboard's own key does. The magnifier puts the keyboard away, the
 * results being already there: Compose gives it no default, so the key did
 * nothing. « Terminé » runs [onDone], the sheet's own button, as Enter submits
 * the web's forms; without one it only puts the keyboard away.
 */
@Composable
fun nzKeyboardActions(onDone: (() -> Unit)? = null): KeyboardActions {
    val focus = LocalFocusManager.current
    return KeyboardActions(
        onSearch = { focus.clearFocus() },
        onDone = { if (onDone != null) onDone() else focus.clearFocus() },
    )
}

/**
 * The magnifier of a field that ASKS (a server, or a paused search): [onSearch] at
 * once, as Enter on the web, then the keyboard goes away over the results. A field
 * that only filters what is already on screen keeps [nzKeyboardActions].
 */
@Composable
fun nzSearchActions(onSearch: () -> Unit): KeyboardActions {
    val focus = LocalFocusManager.current
    return KeyboardActions(
        onSearch = {
            onSearch()
            focus.clearFocus()
        },
    )
}
