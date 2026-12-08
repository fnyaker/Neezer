package org.nsupysonic.app

import java.net.URLDecoder

/**
 * The file name a `Content-Disposition` header carries, for the downloads the app
 * hands to DownloadManager or the share sheet. The server sends
 * `attachment; filename="x.zip"; filename*=UTF-8''x.zip`, which
 * `URLUtil.guessFileName` reads wrongly before Android 14 (its pattern wants
 * `filename=` to END the header, so the name fell back to the URL's last segment).
 * No Android type: a JVM test holds it.
 */
object DispositionName {
    private val extended = Regex("filename\\*\\s*=\\s*[^']*'[^']*'([^;]+)", RegexOption.IGNORE_CASE)
    private val plain = Regex("(?<![*\\w])filename\\s*=\\s*(\"([^\"]*)\"|[^;]+)", RegexOption.IGNORE_CASE)

    /** A plain file name, or null when the header names none. */
    fun parse(header: String?): String? {
        if (header.isNullOrBlank()) return null
        val raw = extended.find(header)?.groupValues?.get(1)?.trim()?.let {
            try {
                URLDecoder.decode(it.replace("+", "%2B"), "UTF-8")
            } catch (_: Exception) {
                null
            }
        } ?: plain.find(header)?.let { it.groupValues[2].ifEmpty { it.groupValues[1] }.trim() }
        val clean = raw?.substringAfterLast('/')?.substringAfterLast('\\')
            ?.replace(Regex("[^A-Za-z0-9._ -]"), "_")?.trimStart('.')?.take(120)
        return clean?.ifEmpty { null }
    }
}
