package fr.neezer.mobile.app

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import fr.neezer.mobile.bridge.CrashRecord
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Why Android ended the previous process, when it was not the person's doing.
 *
 * `CrashLog` only sees a Kotlin exception. The owner's « the app crashes while it
 * downloads » (2026-12-16) left NOTHING there: the log shows the process simply
 * stopping mid-download twice (06:13:26 and 06:36:50) and Android starting it
 * again 4 s later — a kill by the system (memory, CPU, freezer) or a native
 * crash, neither of which runs a Kotlin handler. Android keeps the exact reason
 * in `ApplicationExitInfo` (API 30+); this reads it once per start and writes it
 * where the last incident already goes (« Dernier incident », M14), so the next
 * one names its cause instead of being a guess.
 *
 * Only deaths the person would call a crash are kept: a native crash, an ANR, a
 * kill for resources or by the freezer, and any other system kill of a process
 * that was doing something (a download job, the player, a screen). A cached app
 * reclaimed in the background, a force stop, an update and a normal exit are
 * Android's ordinary life, not incidents.
 */
object ExitReasons {
    private const val TAG = "NeezerExit"
    private const val SEEN = "last-exit-seen.txt"

    /** Reads the newest exit Android recorded since the last start. Never throws. */
    fun record(context: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        runCatching { recordR(context) }
            .onFailure { Log.w(TAG, "raison de sortie illisible : ${it.message}") }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun recordR(context: Context) {
        val manager = context.getSystemService(ActivityManager::class.java) ?: return
        val exits = manager.getHistoricalProcessExitReasons(context.packageName, 0, 8)
            .filter { it.processName == context.packageName }
        val newest = exits.maxOfOrNull { it.timestamp } ?: return
        val seenFile = File(context.filesDir, SEEN)
        val seen = runCatching { seenFile.readText().trim().toLong() }.getOrDefault(0L)
        runCatching { seenFile.writeText(newest.toString()) }
        // The first start of a build that reads them: only the newest counts
        // (an older one would be shown as new).
        val fresh = exits.filter { it.timestamp > seen }.maxByOrNull { it.timestamp } ?: return
        val incident = describe(
            reason = fresh.reason,
            status = fresh.status,
            importance = fresh.importance,
            pssKb = fresh.pss,
            rssKb = fresh.rss,
            description = fresh.description,
            timestamp = fresh.timestamp,
            trace = readTrace(fresh),
        ) ?: return
        Log.w(TAG, incident)
        // A Kotlin crash was written, with its stack, by `CrashLog` already.
        if (fresh.reason == ApplicationExitInfo.REASON_CRASH) return
        CrashRecord.write(context, thread = "processus", stack = incident)
    }

    /** An ANR's trace is text; a native crash's is a protobuf tombstone: not shown. */
    @RequiresApi(Build.VERSION_CODES.R)
    private fun readTrace(exit: ApplicationExitInfo): String? {
        if (exit.reason != ApplicationExitInfo.REASON_ANR) return null
        return runCatching {
            exit.traceInputStream?.use { stream ->
                val bytes = ByteArray(MAX_TRACE)
                val read = stream.read(bytes).coerceAtLeast(0)
                String(bytes, 0, read, Charsets.UTF_8)
            }
        }.getOrNull()
    }

    /**
     * The incident's text, or `null` when the exit was ordinary. Pure (no
     * Android type), so a JVM test reads every case.
     */
    fun describe(
        reason: Int,
        status: Int,
        importance: Int,
        pssKb: Long,
        rssKb: Long,
        description: String?,
        timestamp: Long,
        trace: String? = null,
    ): String? {
        if (!isIncident(reason, status, importance)) return null
        val date = SimpleDateFormat("dd/MM/yyyy HH:mm:ss", Locale.FRANCE).format(Date(timestamp))
        return buildString {
            append("Arrêté par Android : ").append(reasonText(reason)).append('\n')
            append("le ").append(date).append('\n')
            append("raison ").append(reason).append(", statut ").append(status).append('\n')
            append("état : ").append(importanceText(importance)).append(" (").append(importance).append(")\n")
            if (pssKb > 0 || rssKb > 0) {
                append("mémoire : ").append(pssKb / 1024).append(" Mo (PSS), ")
                append(rssKb / 1024).append(" Mo (RSS)\n")
            }
            description?.takeIf { it.isNotBlank() }?.let { append(it.trim()).append('\n') }
            trace?.takeIf { it.isNotBlank() }?.let { append('\n').append(it.trim()).append('\n') }
        }
    }

    // The constants by value: `ApplicationExitInfo`'s are API 30+ and some later
    // still (FREEZER 33, PACKAGE_* 34), and a JVM test has none of them.
    private const val EXIT_SELF = 1
    private const val SIGNALED = 2
    private const val LOW_MEMORY = 3
    private const val CRASH = 4
    private const val CRASH_NATIVE = 5
    private const val ANR = 6
    private const val INITIALIZATION_FAILURE = 7
    private const val PERMISSION_CHANGE = 8
    private const val EXCESSIVE_RESOURCE_USAGE = 9
    private const val USER_REQUESTED = 10
    private const val USER_STOPPED = 11
    private const val DEPENDENCY_DIED = 12
    private const val OTHER = 13
    private const val FREEZER = 14
    private const val PACKAGE_STATE_CHANGE = 15
    private const val PACKAGE_UPDATED = 16

    /** `ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED`. */
    private const val IMPORTANCE_CACHED = 400

    private const val MAX_TRACE = 64 * 1024

    fun isIncident(reason: Int, status: Int, importance: Int): Boolean = when (reason) {
        CRASH, CRASH_NATIVE, ANR, INITIALIZATION_FAILURE, EXCESSIVE_RESOURCE_USAGE, FREEZER -> true
        USER_REQUESTED, USER_STOPPED, PACKAGE_UPDATED, PACKAGE_STATE_CHANGE, PERMISSION_CHANGE -> false
        EXIT_SELF -> status != 0
        // Memory, a signal, a dependency or « other »: an incident only when the
        // process was in use, not a cached one Android reclaimed.
        LOW_MEMORY, SIGNALED, DEPENDENCY_DIED, OTHER -> importance < IMPORTANCE_CACHED
        else -> importance < IMPORTANCE_CACHED
    }

    fun reasonText(reason: Int): String = when (reason) {
        EXIT_SELF -> "sortie avec une erreur"
        SIGNALED -> "processus tué par un signal"
        LOW_MEMORY -> "mémoire insuffisante"
        CRASH -> "plantage"
        CRASH_NATIVE -> "plantage du code natif"
        ANR -> "l'application ne répondait plus"
        INITIALIZATION_FAILURE -> "échec au démarrage"
        EXCESSIVE_RESOURCE_USAGE -> "ressources excessives (processeur ou mémoire)"
        DEPENDENCY_DIED -> "un processus dont elle dépend s'est arrêté"
        OTHER -> "arrêt décidé par le système"
        FREEZER -> "gelée par le système"
        else -> "raison $reason"
    }

    fun importanceText(importance: Int): String = when {
        importance <= 100 -> "au premier plan"
        importance <= 125 -> "service au premier plan"
        importance <= 230 -> "perceptible"
        importance <= 300 -> "service"
        importance < IMPORTANCE_CACHED -> "en arrière-plan"
        else -> "en cache"
    }
}
