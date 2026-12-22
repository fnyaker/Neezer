package fr.neezer.mobile.feature.trackactions

import android.content.Context

/**
 * The choice a sheet was last used with (the format of an export, of a shared
 * clip), on this device: `lib/lastchoice.js`, the same names. Only what the
 * person tapped is kept; a reader checks it is still offered. Nothing that lends
 * or publishes something belongs here (a link's rights, its duration).
 */
interface LastChoices {
    fun read(name: String): String? = null
    fun keep(name: String, value: String) = Unit

    companion object {
        const val EXPORT_AUDIO = "export.audio"
        const val EXPORT_LIST = "export.list"
        const val EXPORT_SERVICE = "export.service"
        const val EXPORT_TRANSCRIPT = "export.transcript"
        const val SHARE_CLIP = "share.clip"
        const val SHARE_FULL = "share.full"
    }
}

/** Nothing remembered: the tests' default. */
object NoLastChoices : LastChoices

/** SharedPreferences « last-choices »: one short string per sheet. */
class SharedLastChoices(context: Context) : LastChoices {
    private val prefs = context.getSharedPreferences("last-choices", Context.MODE_PRIVATE)

    override fun read(name: String): String? = prefs.getString(name, null)

    override fun keep(name: String, value: String) = prefs.edit().putString(name, value).apply()
}
