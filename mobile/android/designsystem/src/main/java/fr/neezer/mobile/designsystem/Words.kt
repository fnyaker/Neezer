package fr.neezer.mobile.designsystem

import java.util.Locale

/** « 8 000 »: grouped the French way (`lib/format.js#formatCount`). */
fun nzNumber(count: Long): String = String.format(Locale.FRENCH, "%,d", count)

fun nzNumber(count: Int): String = nzNumber(count.toLong())

/**
 * « 1 titre », « 8 000 titres » (`lib/format.js#counted`): a count and its noun,
 * 0 and 1 singular as French has it. Never « titre(s) »: the app knows how many
 * there are.
 */
fun nzCount(count: Long, one: String, many: String = one + "s"): String =
    "${nzNumber(count)} ${if (count > 1L || count < -1L) many else one}"

fun nzCount(count: Int, one: String, many: String = one + "s"): String = nzCount(count.toLong(), one, many)

fun nzCount(count: UInt, one: String, many: String = one + "s"): String = nzCount(count.toLong(), one, many)

fun nzCount(count: ULong, one: String, many: String = one + "s"): String = nzCount(count.toLong(), one, many)

/**
 * How long a LIST lasts, in words (`lib/format.js#span`): « 45 s », « 37 min »,
 * « 1 h 05 », « 285 h ». Nobody needs its seconds, nor its minutes past ten
 * hours. A track keeps [nzDuration].
 */
fun nzSpan(seconds: Int): String {
    val s = seconds.coerceAtLeast(0)
    if (s in 1..59) return "$s\u00A0s"
    val min = (s + 30) / 60
    if (min < 60) return "$min\u00A0min"
    if (min >= 600) return "${nzNumber((min + 30) / 60)}\u00A0h"
    val rest = min % 60
    return "${min / 60}\u00A0h" + if (rest > 0) "\u00A0" + rest.toString().padStart(2, '0') else ""
}
