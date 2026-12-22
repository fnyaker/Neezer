package fr.neezer.mobile.feature.admin

import fr.neezer.mobile.bridge.pollBeat
import kotlinx.coroutines.CancellationException

/**
 * How long a job's poll waits before its next read: the job's own cadence while
 * the reads answer, then twice as long after each read that failed in a row,
 * up to [JOB_POLL_MAX_MS]. 1.5 s gives 1.5, 3, 6, 12, 24, 30, 30… — a phone in a
 * tunnel sends one request every 30 s at worst, never a storm, and the first
 * answer that comes back puts the cadence back at once.
 */
fun jobPollDelay(cadenceMs: Long, misses: Int): Long {
    if (misses <= 0) return cadenceMs
    // `shl` past 2^20 is already far beyond the ceiling; the cap keeps it exact.
    val grown = cadenceMs shl misses.coerceAtMost(20)
    return grown.coerceIn(cadenceMs, maxOf(cadenceMs, JOB_POLL_MAX_MS))
}

/** The ceiling of [jobPollDelay]: one read every 30 s while the link is down. */
const val JOB_POLL_MAX_MS: Long = 30_000

/**
 * The one loop every long job of these screens is watched with (rule 2).
 *
 * - [read] is asked every [cadenceMs] while the job runs; [onAnswer] draws the
 *   answer and says whether the job is STILL running. The loop ends only when
 *   it says no — a terminal state from the server, never a guess.
 * - A read that fails is not the end of the job: the server's worker did not
 *   stop because a phone lost its link. [onMiss] receives the CAUSE (so the card
 *   says why its numbers stopped moving) and the loop tries again after
 *   [jobPollDelay] — a bounded backoff, not a storm.
 * - In the background it asks nothing, and reads at once on return ([pollBeat]).
 * - A cancelled screen is not a failure: [CancellationException] is rethrown,
 *   never folded into a miss (a `runCatching` here would have turned « the
 *   screen closed » into « the job ended »).
 */
suspend fun <T> pollJob(
    cadenceMs: Long,
    read: suspend () -> T,
    onAnswer: (T) -> Boolean,
    onMiss: (Exception) -> Unit,
) {
    var misses = 0
    while (true) {
        pollBeat(jobPollDelay(cadenceMs, misses))
        val answer = try {
            read()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            misses += 1
            onMiss(e)
            continue
        }
        misses = 0
        if (!onAnswer(answer)) return
    }
}
