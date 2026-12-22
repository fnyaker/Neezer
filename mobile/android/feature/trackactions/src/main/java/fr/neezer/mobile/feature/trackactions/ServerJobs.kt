package fr.neezer.mobile.feature.trackactions

import fr.neezer.mobile.bridge.pollBeat
import kotlinx.coroutines.CancellationException
import uniffi.nz_ffi.MutationReport
import uniffi.nz_ffi.NzException

/** How a followed job ended: the server's last word, or a watch that could not read it. */
sealed interface JobEnd {
    data class Ended(val report: MutationReport) : JobEnd

    /** [cause] is `null` when the job was simply still running at the last read. */
    data class Unread(val cause: Throwable?) : JobEnd
}

/**
 * `lib/replace.js#followJobToEnd` over `lib/jobpoll.js`, request for request: the
 * first read one [beatMs] AFTER the write, then one per beat while the job runs,
 * [maxReads] answers at most. A failed read waits `beat × 2^failures`
 * ([JOB_MAX_WAIT_MS] at most) and [maxMisses] in a row end the watch; a
 * `401`/`403`/`404` ends it at once (the server forgot the job, or the session).
 */
suspend fun followJobToEnd(
    beatMs: Long,
    /** A bulk deletion has no bound, as the web's: it ends when its job does. */
    maxReads: Int = JOB_READS,
    maxMisses: Int = JOB_MISSES,
    read: suspend () -> MutationReport,
): JobEnd {
    var misses = 0
    var answers = 0
    var cause: Throwable? = null
    while (true) {
        pollBeat(if (misses == 0) beatMs else minOf(JOB_MAX_WAIT_MS, beatMs * (1L shl minOf(misses, 20))))
        val report = try {
            read()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // One dropped read (a tunnel) is not the end of the watch.
            cause = e
            misses += 1
            if (misses >= maxMisses || forgotten(e)) return JobEnd.Unread(e)
            continue
        }
        misses = 0
        if (!report.running) return JobEnd.Ended(report)
        answers += 1
        if (answers >= maxReads) return JobEnd.Unread(cause)
    }
}

private fun forgotten(cause: Exception): Boolean =
    cause is NzException.Session ||
        (cause is NzException.Server && cause.status.toInt() in setOf(401, 403, 404))

/** Where the web goes silent, the phone says the end was not read, and why. */
fun JobEnd.Unread.sentence(causeText: (Throwable) -> String): String =
    "Le résultat n'a pas pu être lu" + (cause?.let { " : ${causeText(it)}" } ?: "")

/** « Mis à jour dans 2 playlists et favoris », or `null` when the job touched neither. */
fun MutationReport.touched(): String? {
    val bits = buildList {
        if (playlists > 0u) add("$playlists playlist${if (playlists > 1u) "s" else ""}")
        if (favorites > 0u) add("favoris")
    }
    return if (bits.isEmpty()) null else "Mis à jour dans " + bits.joinToString(" et ")
}

/** `watchJob`'s `max: 40`. */
private const val JOB_READS = 40

/** `pollJob`'s `maxFailures: 6`. */
private const val JOB_MISSES = 6

/** `followJobToEnd`'s `maxDelay`: 15 s. */
private const val JOB_MAX_WAIT_MS = 15_000L
