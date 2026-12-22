package fr.neezer.mobile.feature.playlist

import fr.neezer.mobile.designsystem.nzCount
import uniffi.nz_ffi.ArchiveLot

/**
 * The most ids one `POST /api/download` carries: the server's own cap
 * (`_DOWNLOAD_BATCH_MAX`) and `TrackBrowser.svelte`'s `LOT`. The core holds the
 * same number (`nz_core::playlist::ARCHIVE_LOT`) and refuses a longer lot.
 */
const val ARCHIVE_LOT = 2_000

/** What « Télécharger la liste » ended with: the toast, and whether it failed. */
data class ArchiveOutcome(val text: String, val failed: Boolean)

/**
 * « Télécharger la liste » (`TrackBrowser.svelte#downloadAll`), ported line for
 * line: the ids are sent in lots of [ARCHIVE_LOT], ONE after the other; a full
 * archive queue (`busy`) stops the loop, because it will not take the next lot
 * either, and every id left over is counted as refused; a failure says how many
 * were already queued and WHY (rule 2 — a cause, never a count alone).
 *
 * The same requests as the web, and the same French toasts. Pure: the model
 * hands in the one request and the error's sentence, a JVM test its fakes.
 */
suspend fun archiveInLots(
    ids: List<String>,
    send: suspend (List<String>) -> ArchiveLot,
    cause: (Throwable) -> String,
    lot: Int = ARCHIVE_LOT,
): ArchiveOutcome {
    if (ids.isEmpty()) return ArchiveOutcome("Rien à archiver (fichiers déjà locaux)", failed = false)
    var queued = 0
    var dropped = 0
    try {
        var start = 0
        while (start < ids.size) {
            val end = minOf(start + lot, ids.size)
            val answer = send(ids.subList(start, end))
            queued += answer.queued.toInt()
            dropped += answer.dropped.toInt()
            if (answer.busy) {
                dropped += ids.size - end
                break
            }
            start = end
        }
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (e: Exception) {
        val done = if (queued > 0) " ($queued déjà en file)" else ""
        val why = cause(e).ifBlank { "le serveur ne répond pas" }
        return ArchiveOutcome("Téléchargement impossible$done : $why", failed = true)
    }
    return if (dropped > 0) {
        ArchiveOutcome(
            "Archivage : ${titles(queued)} en file, ${titles(dropped)} refusé${if (dropped > 1) "s" else ""} (file d'archivage pleine)",
            failed = true,
        )
    } else {
        ArchiveOutcome("Téléchargement de ${titles(queued)} lancé", failed = false)
    }
}

private fun titles(count: Int): String = nzCount(count, "titre")
